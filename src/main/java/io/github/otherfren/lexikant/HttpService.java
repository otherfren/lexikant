// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpStatelessSyncServer;
import io.modelcontextprotocol.server.transport.DefaultServerTransportSecurityValidator;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.ServerCapabilities;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import io.modelcontextprotocol.spec.McpSchema.ToolAnnotations;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import jakarta.servlet.DispatcherType;
import org.eclipse.jetty.ee11.servlet.FilterHolder;
import org.eclipse.jetty.ee11.servlet.ServletContextHandler;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.util.thread.QueuedThreadPool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class HttpService implements AutoCloseable {

    public static final String ENDPOINT = "/mcp";
    static final int MAX_REQUEST = 1 << 20;
    static final int MAX_REPLY = 64 << 20;

    private static final Logger LOG = LoggerFactory.getLogger(HttpService.class);
    private static final ToolAnnotations READ_ONLY = new ToolAnnotations(null, true, false, true, false, null);

    private final Server server;
    private final McpStatelessSyncServer mcp;
    private final URI uri;
    private final Statistics statistics;

    private HttpService(Server server, McpStatelessSyncServer mcp, URI uri, Statistics statistics) {
        this.statistics = statistics;
        this.server = server;
        this.mcp = mcp;
        this.uri = uri;
    }

    public static HttpService start(String bind, int port, Tools tools, AccessLog log, ApiKey key) throws IOException {
        Objects.requireNonNull(log, "log");
        Objects.requireNonNull(key, "key");
        McpJsonMapper json = McpJsonDefaults.getMapper();
        HttpServletStatelessServerTransport transport = HttpServletStatelessServerTransport.builder()
                .jsonMapper(new TracelessErrors(json))
                .messageEndpoint(ENDPOINT)
                .securityValidator(validator(bind))
                .maxRequestSize(MAX_REQUEST)
                .contextExtractor(AccessFilter::context)
                .build();
        McpServer.StatelessSyncSpecification spec = McpServer.sync(transport)
                .serverInfo("lexikant", version())
                .instructions(Tools.INSTRUCTIONS)
                .capabilities(ServerCapabilities.builder().tools(false).build());
        for (Tools.Def d : tools.defs()) {
            Tool tool = Tool.builder().name(d.name()).description(d.description()).inputSchema(d.schema())
                    .annotations(READ_ONLY).build();
            spec.toolCall(tool, (ctx, req) -> call(json, d, req.arguments(), AccessFilter.entry(ctx)));
        }
        McpStatelessSyncServer mcp = spec.build();

        Server server = new Server(new QueuedThreadPool(32, 4));
        HttpConfiguration config = new HttpConfiguration();
        config.setSendServerVersion(false);
        config.setSendXPoweredBy(false);
        ServerConnector connector = new ServerConnector(server, new HttpConnectionFactory(config));
        connector.setHost(bind);
        connector.setPort(port);
        server.addConnector(connector);
        ServletContextHandler context = new ServletContextHandler();
        context.addServlet(transport, ENDPOINT);
        context.addServlet(new RestServlet(tools, validator(bind)), RestServlet.BASE + "/*");
        Statistics statistics = new Statistics(log.dir(), java.time.Clock.systemDefaultZone(), AccessLog.LIMIT);
        statistics.start();
        context.addFilter(new FilterHolder(new AccessFilter(log, json, key, statistics)), "/*", EnumSet.of(DispatcherType.REQUEST));
        server.setHandler(context);
        try {
            server.start();
        } catch (Exception e) {
            stopQuietly(server);
            mcp.close();
            statistics.close();
            throw e instanceof IOException io ? io : new IOException(e.getMessage(), e);
        }
        String host = bind.contains(":") ? "[" + bind + "]" : bind;
        return new HttpService(server, mcp, URI.create("http://" + host + ":" + connector.getLocalPort() + ENDPOINT), statistics);
    }

    // No Origin is allowed: MCP clients send none, a browser page always does. On loopback the Host
    // check also defeats DNS rebinding; on other addresses the names clients use are unknown.
    private static DefaultServerTransportSecurityValidator validator(String bind) throws UnknownHostException {
        DefaultServerTransportSecurityValidator.Builder b = DefaultServerTransportSecurityValidator.builder();
        if (InetAddress.getByName(bind).isLoopbackAddress()) {
            b.allowedHosts(List.of("localhost:*", "127.0.0.1:*", "[::1]:*"));
        }
        return b.build();
    }

    // The transport writes a refused request's McpError as a whole object, stack trace included.
    private record TracelessErrors(McpJsonMapper json) implements McpJsonMapper {
        private Object visible(Object value) {
            if (!(value instanceof McpError e)) {
                return value;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("jsonrpc", "2.0");
            m.put("id", null);
            m.put("error", e.getJsonRpcError());
            return m;
        }

        @Override
        public String writeValueAsString(Object value) throws IOException {
            return json.writeValueAsString(visible(value));
        }

        @Override
        public byte[] writeValueAsBytes(Object value) throws IOException {
            return json.writeValueAsBytes(visible(value));
        }

        @Override
        public <T> T readValue(String content, Class<T> type) throws IOException {
            return json.readValue(content, type);
        }

        @Override
        public <T> T readValue(byte[] content, Class<T> type) throws IOException {
            return json.readValue(content, type);
        }

        @Override
        public <T> T readValue(String content, TypeRef<T> type) throws IOException {
            return json.readValue(content, type);
        }

        @Override
        public <T> T readValue(byte[] content, TypeRef<T> type) throws IOException {
            return json.readValue(content, type);
        }

        @Override
        public <T> T convertValue(Object value, Class<T> type) {
            return json.convertValue(value, type);
        }

        @Override
        public <T> T convertValue(Object value, TypeRef<T> type) {
            return json.convertValue(value, type);
        }
    }

    private static CallToolResult call(McpJsonMapper json, Tools.Def d, Map<String, Object> args,
                                       AccessFilter.Entry entry) {
        if (entry != null) entry.operation = d.name();
        try {
            Map<String, Object> reply = d.handler().apply(args == null ? Map.of() : args);
            if (entry != null) {
                resultSize(d.name(), reply, entry);
            }
            String text = json.writeValueAsString(reply);
            if (text.length() > MAX_REPLY / 3 && text.getBytes(StandardCharsets.UTF_8).length > MAX_REPLY)
                throw new Tools.Failure("response exceeds 64 MiB, reduce limit or narrow filters");
            return CallToolResult.builder().addTextContent(text).isError(false).build();
        } catch (Tools.Failure f) {
            if (entry != null) entry.failed = true;
            return CallToolResult.builder().addTextContent(f.getMessage()).isError(true).build();
        } catch (IOException | RuntimeException e) {
            if (entry != null) entry.failed = true;
            LOG.error("event=tool_failed tool={} error=\"{}\"", d.name(), Engine.oneLine(e));
            return CallToolResult.builder().addTextContent("internal error").isError(true).build();
        }
    }

    static void resultSize(String tool, Map<String, Object> reply, AccessFilter.Entry entry) {
        if (tool.equals("wiki_get")) entry.page = (String) reply.get("path");
        entry.search = tool.equals("wiki_search") && !Boolean.TRUE.equals(reply.get("index_building"));
        switch (tool) {
            case "wiki_get" -> entry.result(((String) reply.get("content")).getBytes(StandardCharsets.UTF_8).length, "bytes");
            case "wiki_search" -> entry.result(size(reply, "hits"), "hits");
            case "wiki_list", "wiki_neighbors" -> entry.result(size(reply, "docs"), "docs");
            case "wiki_links" -> entry.result(size(reply, "edges"), "edges");
            case "wiki_resolve" -> entry.result(size(reply, "candidates"), "candidates");
            case "wiki_props" -> entry.result(size(reply, "keys") + size(reply, "predicates"), "items");
            case "wiki_health" -> {
                long items = size(reply, "dangling") + size(reply, "orphans");
                for (Object g : (List<?>) reply.get("findings")) {
                    items += ((List<?>) ((Map<?, ?>) g).get("items")).size();
                }
                entry.result(items, "items");
            }
            default -> { }
        }
    }

    private static int size(Map<String, Object> reply, String key) {
        return ((List<?>) reply.get(key)).size();
    }

    static String version() {
        String v = HttpService.class.getPackage().getImplementationVersion();
        return v == null ? "dev" : v;
    }

    public URI uri() {
        return uri;
    }

    public void join() throws InterruptedException {
        server.join();
    }

    @Override
    public void close() {
        stopQuietly(server);
        mcp.close();
        statistics.close();
    }

    private static void stopQuietly(Server server) {
        try {
            server.stop();
        } catch (Exception e) {
            LOG.warn("event=http_stop_failed error=\"{}\"", Engine.oneLine(e));
        }
    }
}
