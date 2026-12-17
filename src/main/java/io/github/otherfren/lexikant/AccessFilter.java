// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.McpJsonMapper;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.SequenceInputStream;
import java.io.Writer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import org.eclipse.jetty.ee11.servlet.ServletContextRequest;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.http.HttpStatus;

// Sole writer of the access log: sees every request, refused ones included, and writes one line when it ends.
// Only the Jetty completion callback accounts for statistics, including failed writes.
// Checks the API key first, before the body is read and before Origin, Host, path or method are judged.
final class AccessFilter implements Filter {

    static final String KEY = "lexikant.access";
    static final int MAX_ARGS = 20;
    private static final int TEE = 8192;
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX");

    static final class Entry {
        volatile String operation, page;
        volatile boolean search, failed;
        Map<String, Object> arguments;
        private volatile long result = -1;
        private volatile String unit;

        void result(long size, String unit) {
            this.result = size;
            this.unit = unit;
        }
    }

    private final AccessLog log;
    private final Statistics statistics;
    private final McpJsonMapper json;
    private final ApiKey key;

    AccessFilter(AccessLog log, McpJsonMapper json, ApiKey key, Statistics statistics) {
        this.statistics = statistics;
        this.log = log;
        this.json = json;
        this.key = key;
    }

    static McpTransportContext context(HttpServletRequest req) {
        Object e = req.getAttribute(KEY);
        return e == null ? McpTransportContext.EMPTY : McpTransportContext.create(Map.of(KEY, e));
    }

    static Entry entry(McpTransportContext ctx) {
        return ctx != null && ctx.get(KEY) instanceof Entry e ? e : null;
    }

    @Override
    public void doFilter(ServletRequest sreq, ServletResponse sres, FilterChain chain)
            throws IOException, ServletException {
        HttpServletRequest req = (HttpServletRequest) sreq;
        ZonedDateTime start = ZonedDateTime.now(ZoneId.systemDefault());
        long t0 = System.nanoTime();
        Entry entry = new Entry();
        req.setAttribute(KEY, entry);
        boolean rest = RestServlet.BASE.equals(req.getServletPath());
        var request = ServletContextRequest.getServletContextRequest(req);
        var response = request.getServletContextResponse();
        Request.addCompletionListener(request, failure -> {
            int status = response.getStatus();
            boolean error = failure != null || status >= 400 || entry.failed;
            statistics.record(new Statistics.Event(rest, entry.operation, entry.page, entry.search,
                    entry.result == 0, error, status == 401, (System.nanoTime() - t0) / 1_000_000,
                    Response.getContentBytesWritten(response)));
        });
        Capture res = new Capture((HttpServletResponse) sres);
        Map<?, ?> message = null;
        Throwable thrown = null;
        boolean unauthorized = false;
        try {
            Enumeration<String> auth = req.getHeaders("Authorization");
            if (!key.permits(auth == null ? List.of() : Collections.list(auth))) {
                unauthorized = true;
                if (rest) {
                    res.setHeader("WWW-Authenticate", "Bearer");
                    res.setHeader("Connection", "close");
                    RestServlet.error(res, 401, "unauthorized");
                } else {
                    refuse(res);
                }
                return;
            }
            HttpServletRequest forward = req;
            // A declared oversize is refused by the transport unread; only what it would read is buffered.
            if (!rest && "POST".equals(req.getMethod()) && req.getContentLengthLong() <= HttpService.MAX_REQUEST) {
                byte[] head = req.getInputStream().readNBytes(HttpService.MAX_REQUEST + 1);
                forward = new Replay(req, head);
                if (head.length <= HttpService.MAX_REQUEST) {
                    message = parse(head);
                }
            }
            chain.doFilter(forward, res);
        } catch (IOException | ServletException | RuntimeException e) {
            thrown = e;
            throw e;
        } finally {
            try {
                String error = unauthorized ? "unauthorized" : thrown == null ? res.error() : Engine.oneLine(thrown);
                entry.failed |= thrown != null || error != null;
                log.write(line(req, res, start, (System.nanoTime() - t0) / 1_000_000, message, entry, thrown, error));
            } catch (RuntimeException e) {
                log.write(new AccessLog.Line().add("ts", TS.format(start)).add("error", Engine.oneLine(e)).toString());
            }
        }
    }

    private String line(HttpServletRequest req, Capture res, ZonedDateTime start, long ms, Map<?, ?> message,
                        Entry entry, Throwable thrown, String error) {
        AccessLog.Line l = new AccessLog.Line().add("ts", TS.format(start)).add("ip", req.getRemoteAddr())
                .add("xff", req.getHeader("X-Forwarded-For")).add("ua", req.getHeader("User-Agent"));
        if (!("POST".equals(req.getMethod()) && HttpService.ENDPOINT.equals(req.getRequestURI()))) {
            l.add("http", req.getMethod()).add("path", req.getRequestURI());
        }
        if (RestServlet.BASE.equals(req.getServletPath())) {
            l.add("transport", "rest").add("route", entry.operation);
            if (entry.arguments != null) entry.arguments.forEach((k, v) -> l.add("arg." + k, render(v)));
        } else {
            l.add("transport", "mcp");
        }
        if (message != null) {
            String rpc = text(message.get("method"));
            l.add("rpc", rpc);
            Map<?, ?> params = message.get("params") instanceof Map<?, ?> p ? p : Map.of();
            if ("initialize".equals(rpc)) {
                Map<?, ?> client = params.get("clientInfo") instanceof Map<?, ?> c ? c : Map.of();
                l.add("client", text(client.get("name"))).add("client_version", text(client.get("version")))
                        .add("protocol", text(params.get("protocolVersion")));
            } else if ("tools/call".equals(rpc)) {
                l.add("tool", text(params.get("name")));
                if (params.get("arguments") instanceof Map<?, ?> args) {
                    int n = 0;
                    for (Map.Entry<?, ?> a : args.entrySet()) {
                        if (n++ == MAX_ARGS) {
                            l.add("args_omitted", args.size() - MAX_ARGS);
                            break;
                        }
                        l.add("arg." + a.getKey(), render(a.getValue()));
                    }
                }
            }
        }
        if (entry.unit != null) {
            l.add("result", entry.result).add("unit", entry.unit);
        }
        l.add("status", thrown == null ? res.getStatus() : 500).add("ms", ms);
        return l.add("error", error).toString();
    }

    // Closing the connection spares reading the unread body.
    private static void refuse(HttpServletResponse res) throws IOException {
        byte[] body = "unauthorized\n".getBytes(StandardCharsets.US_ASCII);
        res.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        res.setHeader("WWW-Authenticate", "Bearer");
        res.setHeader("Connection", "close");
        res.setContentType("text/plain;charset=utf-8");
        res.setContentLength(body.length);
        res.getOutputStream().write(body);
    }

    private Map<?, ?> parse(byte[] body) {
        try {
            return json.readValue(body, Map.class);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static String text(Object v) {
        return v == null ? null : v.toString();
    }

    private String render(Object v) {
        if (v instanceof Map<?, ?> || v instanceof List<?>) {
            try {
                return json.writeValueAsString(v);
            } catch (IOException e) {
                return v.toString();
            }
        }
        return String.valueOf(v);
    }

    // Replays the buffered head; past the limit the rest follows, so the transport refuses it as before.
    private static final class Replay extends HttpServletRequestWrapper {
        private final ServletInputStream in;

        Replay(HttpServletRequest req, byte[] head) throws IOException {
            super(req);
            InputStream body = new ByteArrayInputStream(head);
            if (head.length > HttpService.MAX_REQUEST) {
                body = new SequenceInputStream(body, req.getInputStream());
            }
            InputStream source = body;
            in = new ServletInputStream() {
                private boolean finished;

                @Override
                public int read() throws IOException {
                    int b = source.read();
                    finished = b < 0;
                    return b;
                }

                @Override
                public int read(byte[] buf, int off, int len) throws IOException {
                    int n = source.read(buf, off, len);
                    finished = n < 0;
                    return n;
                }

                @Override
                public boolean isFinished() {
                    return finished;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener listener) {
                    throw new UnsupportedOperationException("async reads");
                }
            };
        }

        @Override
        public ServletInputStream getInputStream() {
            return in;
        }

        @Override
        public BufferedReader getReader() {
            String enc = getCharacterEncoding();
            return new BufferedReader(new InputStreamReader(in, enc == null ? StandardCharsets.UTF_8 : Charset.forName(enc)));
        }
    }

    // Keeps the sendError reason and the head of the body, where a JSON-RPC or tool error sits.
    private final class Capture extends HttpServletResponseWrapper {
        private final StringBuilder head = new StringBuilder();
        private boolean overflow;
        private String reason;
        private PrintWriter writer;

        Capture(HttpServletResponse res) {
            super(res);
        }

        @Override
        public void sendError(int sc, String msg) throws IOException {
            reason = msg;
            super.sendError(sc, msg);
        }

        @Override
        public void sendError(int sc) throws IOException {
            reason = HttpStatus.getMessage(sc);
            super.sendError(sc);
        }

        @Override
        public PrintWriter getWriter() throws IOException {
            if (writer == null) {
                Writer out = super.getWriter();
                writer = new PrintWriter(new Writer() {
                    @Override
                    public void write(char[] buf, int off, int len) throws IOException {
                        out.write(buf, off, len);
                        int room = TEE - head.length();
                        head.append(buf, off, Math.min(room, len));
                        overflow |= len > room;
                    }

                    @Override
                    public void flush() throws IOException {
                        out.flush();
                    }

                    @Override
                    public void close() throws IOException {
                        out.close();
                    }
                });
            }
            return writer;
        }

        String error() {
            if (reason != null) {
                return reason;
            }
            if (overflow || head.isEmpty()) {
                return null;
            }
            Map<?, ?> body = parse(head.toString().getBytes(StandardCharsets.UTF_8));
            if (body == null) {
                return null;
            }
            if (body.get("error") instanceof Map<?, ?> e) {
                return text(e.get("message"));
            }
            if (body.get("result") instanceof Map<?, ?> r && Boolean.TRUE.equals(r.get("isError"))
                    && r.get("content") instanceof List<?> c && !c.isEmpty() && c.get(0) instanceof Map<?, ?> t) {
                return text(t.get("text"));
            }
            return null;
        }
    }
}
