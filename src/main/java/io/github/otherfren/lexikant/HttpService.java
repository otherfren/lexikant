package io.github.otherfren.lexikant;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpStatelessSyncServer;
import io.modelcontextprotocol.server.transport.DefaultServerTransportSecurityValidator;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.ServerCapabilities;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import io.modelcontextprotocol.spec.McpSchema.ToolAnnotations;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.List;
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

    private static final Logger LOG = LoggerFactory.getLogger(HttpService.class);
    private static final ToolAnnotations READ_ONLY = new ToolAnnotations(null, true, false, true, false, null);

    private final Server server;
    private final McpStatelessSyncServer mcp;
    private final URI uri;

    private HttpService(Server server, McpStatelessSyncServer mcp, URI uri) {
        this.server = server;
        this.mcp = mcp;
        this.uri = uri;
    }

    public static HttpService start(String bind, int port, Tools tools) throws IOException {
        McpJsonMapper json = McpJsonDefaults.getMapper();
        HttpServletStatelessServerTransport transport = HttpServletStatelessServerTransport.builder()
                .jsonMapper(json)
                .messageEndpoint(ENDPOINT)
                .securityValidator(validator(bind))
                .build();
        McpServer.StatelessSyncSpecification spec = McpServer.sync(transport)
                .serverInfo("lexikant", version())
                .instructions(Tools.INSTRUCTIONS)
                .capabilities(ServerCapabilities.builder().tools(false).build());
        for (Tools.Def d : tools.defs()) {
            Tool tool = Tool.builder().name(d.name()).description(d.description()).inputSchema(d.schema())
                    .annotations(READ_ONLY).build();
            spec.toolCall(tool, (ctx, req) -> call(json, d, req.arguments()));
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
        server.setHandler(context);
        try {
            server.start();
        } catch (Exception e) {
            stopQuietly(server);
            mcp.close();
            throw e instanceof IOException io ? io : new IOException(e.getMessage(), e);
        }
        String host = bind.contains(":") ? "[" + bind + "]" : bind;
        return new HttpService(server, mcp, URI.create("http://" + host + ":" + connector.getLocalPort() + ENDPOINT));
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

    private static CallToolResult call(McpJsonMapper json, Tools.Def d, java.util.Map<String, Object> args) {
        try {
            String text = json.writeValueAsString(d.handler().apply(args == null ? java.util.Map.of() : args));
            return CallToolResult.builder().addTextContent(text).isError(false).build();
        } catch (Tools.Failure f) {
            return CallToolResult.builder().addTextContent(f.getMessage()).isError(true).build();
        } catch (IOException | RuntimeException e) {
            LOG.error("event=tool_failed tool={} error=\"{}\"", d.name(), Engine.oneLine(e));
            return CallToolResult.builder().addTextContent("internal error").isError(true).build();
        }
    }

    private static String version() {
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
    }

    private static void stopQuietly(Server server) {
        try {
            server.stop();
        } catch (Exception e) {
            LOG.warn("event=http_stop_failed error=\"{}\"", Engine.oneLine(e));
        }
    }
}
