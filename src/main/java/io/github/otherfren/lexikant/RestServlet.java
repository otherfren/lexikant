// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import io.modelcontextprotocol.server.transport.DefaultServerTransportSecurityValidator;
import io.modelcontextprotocol.server.transport.ServerTransportSecurityException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.LoggerFactory;
import tools.jackson.core.type.TypeReference;

import static io.github.otherfren.lexikant.StateFile.JSON;

final class RestServlet extends HttpServlet {
    static final String BASE = "/api/v1";
    static final Map<String, String> ROUTES = Map.of(
            "search", "wiki_search", "page", "wiki_get", "pages", "wiki_list", "links", "wiki_links",
            "neighbors", "wiki_neighbors", "resolve", "wiki_resolve", "props", "wiki_props", "health", "wiki_health");
    private final Map<String, Tools.Def> definitions = new HashMap<>();
    private final DefaultServerTransportSecurityValidator validator;

    RestServlet(Tools tools, DefaultServerTransportSecurityValidator validator) {
        tools.defs().forEach(d -> definitions.put(d.name(), d));
        this.validator = validator;
    }

    static void error(HttpServletResponse res, int code, String message) throws IOException {
        res.setStatus(code);
        send(res, Map.of("code", code, "message", message));
    }

    private static void send(HttpServletResponse res, Object data) throws IOException {
        byte[] body = JSON.writeValueAsBytes(data);
        if (body.length > HttpService.MAX_REPLY)
            throw new Tools.Failure("response exceeds 64 MiB, reduce limit or narrow filters");
        res.setContentType("application/json");
        res.setContentLength(body.length);
        res.getOutputStream().write(body);
    }

    @Override
    protected void service(HttpServletRequest req, HttpServletResponse res) throws IOException {
        res.setHeader("Cache-Control", "no-store");
        var entry = (AccessFilter.Entry) req.getAttribute(AccessFilter.KEY);
        try {
            Map<String, List<String>> headers = new HashMap<>();
            for (String name : List.of("Host", "Origin")) {
                if (req.getHeader(name) != null) headers.put(name, Collections.list(req.getHeaders(name)));
            }
            validator.validateHeaders(headers);
            String route = req.getPathInfo() == null ? "" : req.getPathInfo().substring(1);
            String tool = ROUTES.get(route);
            if (tool == null) {
                error(res, 404, "unknown endpoint");
                return;
            }
            entry.operation = route;
            boolean post = route.equals("search");
            String method = post ? "POST" : "GET";
            if (!req.getMethod().equals(method)) {
                res.setHeader("Allow", method);
                error(res, 405, "expected " + method);
                return;
            }
            // Consume a bounded prefix even with Content-Length. Closing while the client is still
            // sending the last bytes of a slightly oversized request can reset the 413 response.
            byte[] body = req.getInputStream().readNBytes(HttpService.MAX_REQUEST + 1);
            if (body.length > HttpService.MAX_REQUEST) {
                res.setHeader("Connection", "close");
                error(res, 413, "request exceeds 1 MiB");
                return;
            }
            Tools.Def def = definitions.get(tool);
            Map<String, Object> args = arguments(req, body, post);
            if (args == null || !((Map<?, ?>) def.schema().get("properties")).keySet().containsAll(args.keySet())) {
                throw new Tools.Failure("expected an object with known parameters");
            }
            entry.arguments = args;
            var reply = def.handler().apply(args);
            if (Boolean.TRUE.equals(reply.get("index_building")) && !route.equals("health")) {
                error(res, 503, "index building");
                return;
            }
            HttpService.resultSize(tool, reply, entry);
            send(res, reply);
        } catch (ServerTransportSecurityException e) {
            error(res, 403, "host or origin refused");
        } catch (Tools.Failure e) {
            String msg = e.getMessage();
            int status = msg.startsWith("unknown path:") ? 404 : msg.startsWith("index building:") ? 503 : 400;
            error(res, status, msg);
        } catch (RuntimeException e) {
            LoggerFactory.getLogger(RestServlet.class).error("event=rest_failed route=" + entry.operation, e);
            error(res, 500, "internal error");
        }
    }

    private static Map<String, Object> arguments(HttpServletRequest req, byte[] body, boolean post) {
        if (post) {
            if (req.getQueryString() != null) throw new Tools.Failure("send search parameters as JSON");
            try {
                return JSON.readValue(body, new TypeReference<Map<String, Object>>() {});
            } catch (tools.jackson.core.JacksonException e) {
                throw new Tools.Failure("invalid JSON object");
            }
        }
        if (body.length != 0) throw new Tools.Failure("GET takes query parameters only");
        Map<String, Object> args = new HashMap<>();
        req.getParameterMap().forEach((name, values) -> {
            if (values.length != 1) throw new Tools.Failure("repeated parameter");
            args.put(name, values[0]);
        });
        return args;
    }
}
