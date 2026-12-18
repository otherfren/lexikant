// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import static org.assertj.core.api.Assertions.assertThat;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.Implementation;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HttpServiceTest {

    @TempDir
    Path tmp;

    private Engine engine;
    private HttpService http;
    private AccessLog log;
    private final String key = ApiKey.generate();
    private final ApiKey apiKey = ApiKey.of(key);

    @BeforeEach
    void setUp() throws Exception {
        Path wiki = tmp.resolve("wiki");
        FixtureWiki.writeTo(wiki);
        engine = Engine.open(wiki, OntologyTest.fixture(), tmp.resolve("data"), null);
        engine.rebuild();
        log = new AccessLog(tmp.resolve("log"), AccessLog.LIMIT, AccessLog.COUNT, problem -> {});
        http = HttpService.start("127.0.0.1", 0, new Tools(engine), log, apiKey);
    }

    @AfterEach
    void tearDown() {
        http.close();
        engine.close();
        log.close();
    }

    private List<Map<String, String>> accessLines() throws IOException {
        return Files.readAllLines(tmp.resolve("log").resolve(AccessLog.NEWEST)).stream()
                .map(AccessLogTest::parse).toList();
    }

    // a refusal's line is written after its response went out
    private List<Map<String, String>> accessLines(int atLeast) throws IOException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        List<Map<String, String>> lines = accessLines();
        while (lines.size() < atLeast && System.nanoTime() < deadline) {
            Thread.onSpinWait();
            lines = accessLines();
        }
        return lines;
    }

    private Map<String, String> lastAccessLine() throws IOException {
        List<Map<String, String>> lines = accessLines();
        return lines.get(lines.size() - 1);
    }

    private McpSyncClient client() {
        URI uri = http.uri();
        return McpClient.sync(HttpClientStreamableHttpTransport
                .builder(uri.getScheme() + "://" + uri.getAuthority()).endpoint(uri.getPath())
                .httpRequestCustomizer((b, method, u, body, ctx) -> b.header("Authorization", "Bearer " + key)).build())
                .clientInfo(new Implementation("probe client", "9.9")).build();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> json(CallToolResult r) throws IOException {
        return McpJsonDefaults.getMapper().readValue(((TextContent) r.content().get(0)).text(), Map.class);
    }

    @Test
    void aStandardClientInitialisesListsAndCalls() throws IOException {
        try (McpSyncClient c = client()) {
            c.initialize();
            assertThat(c.getServerInfo().name()).isEqualTo("lexikant");
            assertThat(c.getServerInstructions()).contains("wiki_search");

            List<Tool> tools = c.listTools().tools();
            assertThat(tools).extracting(Tool::name).hasSize(8).contains("wiki_search", "wiki_get", "wiki_health");
            assertThat(tools).allSatisfy(t -> assertThat(t.annotations().readOnlyHint()).isTrue());

            CallToolResult search = c.callTool(CallToolRequest.builder("wiki_search").arguments(Map.of("query", "Datenbank")).build());
            assertThat(search.isError()).isFalse();
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> hits = (List<Map<String, Object>>) json(search).get("hits");
            assertThat(hits).first().satisfies(h -> assertThat(h).containsEntry("path", "begriffe/norm.md"));

            CallToolResult get = c.callTool(CallToolRequest.builder("wiki_get").arguments(Map.of("path", "begriffe/norm.md")).build());
            assertThat(get.isError()).isFalse();
            assertThat(json(get)).containsEntry("content", FixtureWiki.PAGES.get("begriffe/norm.md"));

            CallToolResult missing = c.callTool(CallToolRequest.builder("wiki_get").arguments(Map.of("path", "fehlt.md")).build());
            assertThat(missing.isError()).isTrue();
            assertThat(((TextContent) missing.content().get(0)).text()).isEqualTo("unknown path: fehlt.md");

            CallToolResult health = c.callTool(CallToolRequest.builder("wiki_health").arguments(Map.of()).build());
            assertThat(json(health)).containsKey("status").containsEntry("dangling_total", 0);
        }
    }

    private HttpResponse<String> post(Map<String, String> headers) throws Exception {
        return post(headers, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{}}");
    }

    private HttpResponse<String> post(Map<String, String> headers, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(http.uri())
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (!headers.containsKey("Authorization")) {
            b.header("Authorization", "Bearer " + key);
        }
        headers.forEach(b::header);
        try (HttpClient c = HttpClient.newHttpClient()) {
            return c.send(b.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test
    void browserOriginsAreRefused() throws Exception {
        assertThat(post(Map.of()).statusCode()).isEqualTo(200);
        assertThat(post(Map.of("Origin", "http://evil.example")).statusCode()).isEqualTo(403);
    }

    private HttpResponse<String> postRaw(String body) throws Exception {
        HttpRequest r = HttpRequest.newBuilder(http.uri())
                .header("Authorization", "Bearer " + key)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        try (HttpClient c = HttpClient.newHttpClient()) {
            return c.send(r, HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test
    void aMalformedRequestGetsAnErrorWithoutStackTrace() throws Exception {
        HttpResponse<String> r = postRaw("{bad");
        assertThat(r.statusCode()).isEqualTo(400);
        assertThat(r.body()).contains("\"code\":-32600").doesNotContain("stackTrace").doesNotContain("java");
    }

    @Test
    void aRequestOverOneMebibyteIsRefused() throws Exception {
        String name = "x".repeat(HttpService.MAX_REQUEST);
        HttpResponse<String> r = postRaw("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":"
                + "{\"name\":\"wiki_resolve\",\"arguments\":{\"name\":\"" + name + "\"}}}");
        assertThat(r.statusCode()).isEqualTo(413);
    }

    @Test
    void otherPathsAreNotServed() throws Exception {
        URI other = http.uri().resolve("/");
        try (HttpClient c = HttpClient.newHttpClient()) {
            HttpResponse<String> r = c.send(authorized(other).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(r.statusCode()).isEqualTo(404);
            assertThat(r.headers().firstValue("Server")).isEmpty();
        }
    }

    @Test
    void aTakenPortFailsToStart() {
        int port = http.uri().getPort();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> HttpService.start("127.0.0.1", port, new Tools(engine), log, apiKey))
                .isInstanceOf(java.io.IOException.class);
    }

    private static String toolCall(String tool, String arguments) {
        return "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool
                + "\",\"arguments\":" + arguments + "}}";
    }

    @Test
    void everyCallLeavesOneAccessLine() throws IOException {
        String query = "Datenbank\n\"Norm\" ts=2000-01-01";
        try (McpSyncClient c = client()) {
            c.initialize();
            c.listTools();
            c.callTool(CallToolRequest.builder("wiki_search").arguments(Map.of("query", query, "limit", 5)).build());
            c.callTool(CallToolRequest.builder("wiki_get").arguments(Map.of("path", "begriffe/norm.md")).build());
            c.callTool(CallToolRequest.builder("wiki_get").arguments(Map.of("path", "fehlt.md")).build());
        }
        List<Map<String, String>> all = accessLines();
        // the client probes for a server stream, which the stateless transport refuses
        assertThat(all).filteredOn(l -> "GET".equals(l.get("http"))).singleElement()
                .satisfies(l -> assertThat(l).containsEntry("status", "405").containsEntry("path", "/mcp"));
        List<Map<String, String>> lines = all.stream().filter(l -> !"GET".equals(l.get("http"))).toList();
        assertThat(lines).extracting(l -> l.get("rpc"))
                .containsExactly("initialize", "notifications/initialized", "tools/list", "tools/call", "tools/call", "tools/call");
        assertThat(lines).allSatisfy(l -> {
            assertThat(OffsetDateTime.parse(l.get("ts"))).isNotNull();
            assertThat(l).containsEntry("ip", "127.0.0.1").containsKey("ua").doesNotContainKey("xff");
            assertThat(Long.parseLong(l.get("ms"))).isNotNegative();
        });

        assertThat(lines.get(0)).containsEntry("client", "probe client").containsEntry("client_version", "9.9")
                .containsEntry("status", "200").containsKey("protocol");
        assertThat(lines.get(2)).containsEntry("status", "200");

        Map<String, String> search = lines.get(3);
        assertThat(search).containsEntry("tool", "wiki_search").containsEntry("arg.query", query)
                .containsEntry("arg.limit", "5").containsEntry("unit", "hits").containsEntry("status", "200")
                .doesNotContainKey("error");
        assertThat(Integer.parseInt(search.get("result"))).isPositive();

        int bytes = FixtureWiki.PAGES.get("begriffe/norm.md").getBytes(StandardCharsets.UTF_8).length;
        assertThat(lines.get(4)).containsEntry("tool", "wiki_get").containsEntry("arg.path", "begriffe/norm.md")
                .containsEntry("result", String.valueOf(bytes)).containsEntry("unit", "bytes");

        assertThat(lines.get(5)).containsEntry("tool", "wiki_get").containsEntry("error", "unknown path: fehlt.md")
                .doesNotContainKey("result");
    }

    @Test
    void resultSizesCountWhatEachToolReturns() throws Exception {
        post(Map.of(), toolCall("wiki_list", "{}"));
        assertThat(lastAccessLine()).containsEntry("unit", "docs").containsEntry("result", String.valueOf(FixtureWiki.PAGES.size()));
        post(Map.of(), toolCall("wiki_links", "{\"path\":\"begriffe/norm.md\"}"));
        assertThat(lastAccessLine()).containsEntry("unit", "edges");
        post(Map.of(), toolCall("wiki_resolve", "{\"name\":\"norm\"}"));
        assertThat(lastAccessLine()).containsEntry("unit", "candidates").containsEntry("result", "1");
        post(Map.of(), toolCall("wiki_health", "{}"));
        assertThat(lastAccessLine()).containsEntry("unit", "items");
    }

    @Test
    void aLongArgumentIsTruncatedInTheLog() throws Exception {
        post(Map.of(), toolCall("wiki_resolve", "{\"name\":\"" + "x".repeat(5000) + "\",\"predicate\":[1,2]}"));
        Map<String, String> l = lastAccessLine();
        assertThat(l.get("arg.name")).hasSize(AccessLog.MAX_VALUE + 3);
        assertThat(l).containsEntry("truncated", "arg.name").containsEntry("arg.predicate", "[1,2]")
                .hasEntrySatisfying("error", e -> assertThat(e).contains("/predicate"));
    }

    @Test
    void argumentsBeyondTheCapAreCounted() throws Exception {
        StringBuilder args = new StringBuilder("{\"name\":\"norm\"");
        for (int i = 0; i < 30; i++) {
            args.append(",\"k").append(i).append("\":").append(i);
        }
        post(Map.of(), toolCall("wiki_resolve", args.append('}').toString()));
        Map<String, String> l = lastAccessLine();
        assertThat(l.keySet().stream().filter(k -> k.startsWith("arg."))).hasSize(AccessFilter.MAX_ARGS);
        assertThat(l).containsEntry("args_omitted", "11");
    }

    @Test
    void anUnknownToolIsLoggedWithItsError() throws Exception {
        post(Map.of(), toolCall("wiki_nope", "{\"q\":\"x\"}"));
        assertThat(lastAccessLine()).containsEntry("tool", "wiki_nope").containsEntry("arg.q", "x").containsKey("error");
    }

    @Test
    void refusedRequestsAreLoggedWithStatusAndReason() throws Exception {
        post(Map.of("Origin", "http://evil.example", "X-Forwarded-For", "203.0.113.9", "User-Agent", "probe/1"));
        assertThat(lastAccessLine()).containsEntry("status", "403").containsEntry("error", "Invalid Origin header")
                .containsEntry("ip", "127.0.0.1").containsEntry("xff", "203.0.113.9").containsEntry("ua", "probe/1")
                .containsEntry("rpc", "tools/list");

        postRaw("{bad");
        assertThat(lastAccessLine()).containsEntry("status", "400").containsEntry("error", "Invalid message format")
                .doesNotContainKey("rpc");

        post(Map.of(), "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"nope/nope\",\"params\":{}}");
        assertThat(lastAccessLine()).containsEntry("rpc", "nope/nope").containsEntry("status", "200").containsKey("error");

        try (HttpClient c = HttpClient.newHttpClient()) {
            c.send(authorized(http.uri().resolve("/x")).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(lastAccessLine()).containsEntry("status", "404").containsEntry("http", "GET")
                    .containsEntry("path", "/x").containsKey("error");
            c.send(authorized(http.uri()).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(lastAccessLine()).containsEntry("status", "405").containsEntry("http", "GET");
        }
    }

    @Test
    void anOversizedBodyIsLoggedAndStillRefused() throws Exception {
        String name = "x".repeat(HttpService.MAX_REQUEST);
        HttpResponse<String> r = postRaw(toolCall("wiki_resolve", "{\"name\":\"" + name + "\"}"));
        assertThat(r.statusCode()).isEqualTo(413);
        assertThat(lastAccessLine()).containsEntry("status", "413").containsKey("error").doesNotContainKey("tool");
    }

    @Test
    void aChunkedOversizedBodyIsRefusedWithoutBeingBufferedWhole() throws Exception {
        byte[] chunk = "x".repeat(64 * 1024).getBytes(StandardCharsets.UTF_8);
        java.util.Iterator<byte[]> body = java.util.stream.Stream.concat(
                java.util.stream.Stream.of(toolCall("wiki_resolve", "{\"name\":\"").getBytes(StandardCharsets.UTF_8)),
                java.util.stream.Stream.generate(() -> chunk).limit(32)).iterator();
        HttpRequest req = authorized(http.uri())
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.fromPublisher(HttpRequest.BodyPublishers.ofByteArrays(() -> body)))
                .build();
        try (HttpClient c = HttpClient.newHttpClient()) {
            assertThat(c.send(req, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(413);
        }
        assertThat(lastAccessLine()).containsEntry("status", "413");
    }

    @Test
    void aWellFormedCallStillWorksBehindTheLogFilter() throws Exception {
        HttpResponse<String> r = post(Map.of(), toolCall("wiki_get", "{\"path\":\"begriffe/norm.md\"}"));
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("begriffe/norm.md").contains("\"isError\":false");
    }

    @Test
    void aBrokenAccessLogDoesNotFailTheCall() throws Exception {
        List<String> problems = new java.util.concurrent.CopyOnWriteArrayList<>();
        http.close();
        log.close();
        Path dir = tmp.resolve("small");
        log = new AccessLog(dir, 300, 2, problems::add);
        http = HttpService.start("127.0.0.1", 0, new Tools(engine), log, apiKey);
        post(Map.of(), toolCall("wiki_props", "{}"));
        try (java.util.stream.Stream<Path> s = Files.list(dir)) {
            for (Path p : s.toList()) {
                Files.delete(p);
            }
        }
        Files.delete(dir);
        for (int i = 0; i < 5; i++) {
            HttpResponse<String> r = post(Map.of(), toolCall("wiki_get", "{\"path\":\"begriffe/norm.md\"}"));
            assertThat(r.statusCode()).isEqualTo(200);
            assertThat(r.body()).contains("\"isError\":false");
        }
        assertThat(problems).hasSize(1);
    }

    private HttpRequest.Builder authorized(URI uri) {
        return HttpRequest.newBuilder(uri).header("Authorization", "Bearer " + key);
    }

    private static void assertUnauthorized(HttpResponse<String> r) {
        assertThat(r.statusCode()).isEqualTo(401);
        assertThat(r.headers().allValues("WWW-Authenticate")).containsExactly("Bearer");
        assertThat(r.body().strip()).isEqualTo("unauthorized");
    }

    @Test
    void everyRequestWithoutTheExactBearerKeyGets401() throws Exception {
        int before = accessLines().size();
        List<Map<String, String>> cases = List.of(
                Map.of("Authorization", ""),
                Map.of("Authorization", "Basic " + key),
                Map.of("Authorization", key),
                Map.of("Authorization", "Bearer " + ApiKey.generate()),
                Map.of("Authorization", "Bearer " + ApiKeyTest.swapCase(key)),
                Map.of("Authorization", "Bearer " + key + "x"),
                Map.of("Authorization", "Bearer " + key + " x"),
                Map.of("Authorization", "Bearer " + key + ",Bearer " + key));
        for (Map<String, String> h : cases) {
            assertUnauthorized(post(h));
        }
        HttpRequest noHeader = HttpRequest.newBuilder(http.uri()).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(toolCall("wiki_props", "{}"))).build();
        HttpRequest inQuery = HttpRequest.newBuilder(URI.create(http.uri() + "?access_token=" + key + "&key=" + key))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(toolCall("wiki_props", "{}"))).build();
        try (HttpClient c = HttpClient.newHttpClient()) {
            assertUnauthorized(c.send(noHeader, HttpResponse.BodyHandlers.ofString()));
            assertUnauthorized(c.send(inQuery, HttpResponse.BodyHandlers.ofString()));
        }
        List<Map<String, String>> all = accessLines(before + cases.size() + 2);
        assertThat(all.subList(before, all.size())).hasSize(cases.size() + 2).allSatisfy(l -> assertThat(l)
                .containsEntry("status", "401").containsEntry("error", "unauthorized").doesNotContainKey("rpc")
                .doesNotContainKey("tool"));
    }

    @Test
    void theSchemeIsCaseInsensitive() throws Exception {
        assertThat(post(Map.of("Authorization", "bearer " + key)).statusCode()).isEqualTo(200);
        assertThat(post(Map.of("Authorization", "BEARER " + key)).statusCode()).isEqualTo(200);
    }

    @Test
    void aClientWithoutTheKeyCannotInitialise() {
        URI uri = http.uri();
        try (McpSyncClient c = McpClient.sync(HttpClientStreamableHttpTransport
                .builder(uri.getScheme() + "://" + uri.getAuthority()).endpoint(uri.getPath()).build()).build()) {
            org.assertj.core.api.Assertions.assertThatThrownBy(c::initialize).hasRootCauseInstanceOf(
                    io.modelcontextprotocol.client.transport.McpHttpClientTransportAuthorizationException.class);
        }
    }

    @Test
    void authenticationComesBeforeOriginHostPathAndMethod() throws Exception {
        assertUnauthorized(post(Map.of("Authorization", "Bearer wrong", "Origin", "http://evil.example")));
        try (HttpClient c = HttpClient.newHttpClient()) {
            for (String method : List.of("GET", "HEAD", "OPTIONS", "DELETE", "PUT", "TRACE")) {
                for (String path : List.of("/mcp", "/", "/x", "/mcp/x")) {
                    HttpResponse<String> r = c.send(HttpRequest.newBuilder(http.uri().resolve(path))
                            .method(method, HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
                    assertThat(r.statusCode()).as(method + " " + path).isEqualTo(401);
                }
            }
        }
        assertThat(raw("POST /mcp HTTP/1.1\r\nHost: evil.example\r\nContent-Length: 2\r\n\r\n{}"))
                .startsWith("HTTP/1.1 401 ").contains("WWW-Authenticate: Bearer");
        assertThat(raw("POST /mcp HTTP/1.1\r\nHost: evil.example\r\nAuthorization: Bearer " + key
                + "\r\nContent-Type: application/json\r\nAccept: application/json, text/event-stream\r\nContent-Length: 2\r\n\r\n{}"))
                .startsWith("HTTP/1.1 421 ");
        assertThat(raw("GET //mcp HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")).startsWith("HTTP/1.1 400 ");
        assertThat(raw("GET /%6dcp HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")).startsWith("HTTP/1.1 401 ");
        assertThat(raw("GET /mcp HTTP/1.0\r\n\r\n")).startsWith("HTTP/1.1 401 ");
    }

    @Test
    void aRefusedRequestIsAnsweredWithoutReadingItsBody() throws Exception {
        int length = HttpService.MAX_REQUEST - 10;
        try (java.net.Socket s = new java.net.Socket("127.0.0.1", http.uri().getPort())) {
            s.setSoTimeout(5000);
            s.getOutputStream().write(("POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\n"
                    + "Content-Length: " + length + "\r\n\r\n{\"jsonrpc\"").getBytes(StandardCharsets.US_ASCII));
            s.getOutputStream().flush();
            String response = new String(s.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
            assertThat(response).startsWith("HTTP/1.1 401 ").contains("WWW-Authenticate: Bearer");
        }
        assertThat(accessLines(1).get(0)).containsEntry("status", "401").containsEntry("error", "unauthorized");
    }

    @Test
    void aRefusalNeitherWaitsForNorInvitesAnyBody() throws Exception {
        String head = "POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\n";
        for (String rest : List.of("Content-Length: 1073741824\r\n\r\n",
                "Transfer-Encoding: chunked\r\n\r\n10\r\n{\"jsonrpc\":\"2.0\"\r\n",
                "Expect: 100-continue\r\nContent-Length: 1000\r\n\r\n",
                "Authorization: Bearer wrong\r\nContent-Length: 1073741824\r\n\r\n")) {
            try (java.net.Socket s = new java.net.Socket("127.0.0.1", http.uri().getPort())) {
                s.setSoTimeout(5000);
                s.getOutputStream().write((head + rest).getBytes(StandardCharsets.US_ASCII));
                s.getOutputStream().flush();
                String response = new String(s.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
                assertThat(response).as(rest).startsWith("HTTP/1.1 401 ").doesNotContain("100 Continue");
            }
        }
    }

    @Test
    void twoAuthorizationHeadersAreRefusedEvenWhenBothAreRight() throws Exception {
        assertThat(raw("POST /mcp HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer " + key + "\r\nAuthorization: Bearer "
                + key + "\r\nContent-Type: application/json\r\nAccept: application/json, text/event-stream\r\n"
                + "Content-Length: 2\r\n\r\n{}")).startsWith("HTTP/1.1 401 ");
    }

    // the whole response; the server closes the connection
    private String raw(String request) throws IOException {
        try (java.net.Socket s = new java.net.Socket("127.0.0.1", http.uri().getPort())) {
            s.setSoTimeout(5000);
            s.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
            s.getOutputStream().flush();
            s.shutdownOutput();
            return new String(s.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }

    private HttpResponse<String> rest(String path, String body, Map<String, String> headers) throws Exception {
        var request = HttpRequest.newBuilder(http.uri().resolve("/api/v1/" + path));
        if (body != null) request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        if (!headers.containsKey("Authorization")) request.header("Authorization", "Bearer " + key);
        headers.forEach(request::header);
        try (var client = HttpClient.newHttpClient()) {
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    @Test
    void restMatchesAllEightMcpTools() throws Exception {
        record Query(String path, Map<String, Object> args) {}
        String path = "begriffe/norm.md";
        try (var mcp = client()) {
            mcp.initialize();
            for (var q : List.of(
                    new Query("search", Map.of("query", "Norm", "limit", 3)),
                    new Query("search", Map.of("tags", List.of("recht"), "props", Map.of("status", "draft"), "limit", 1, "cursor", 1)),
                    new Query("page?path=begriffe%2Fnorm.md", Map.of("path", path)),
                    new Query("pages?prefix=begriffe", Map.of("prefix", "begriffe")),
                    new Query("links?path=begriffe%2Fnorm.md&direction=in", Map.of("path", path, "direction", "in")),
                    new Query("neighbors?path=begriffe%2Fnorm.md&depth=2", Map.of("path", path, "depth", 2)),
                    new Query("resolve?name=Pr%C3%BCfung", Map.of("name", "Prüfung")),
                    new Query("props", Map.of()), new Query("health", Map.of()))) {
                String tool = RestServlet.ROUTES.get(q.path.split("[?]")[0]);
                var expected = json(mcp.callTool(CallToolRequest.builder(tool).arguments(q.args).build()));
                var r = rest(q.path, q.path.equals("search") ? StateFile.JSON.writeValueAsString(q.args) : null, Map.of());
                assertThat(r.statusCode()).as(q.path + " " + r.body()).isEqualTo(200);
                assertThat(StateFile.JSON.readValue(r.body(), Map.class)).as(q.path).isEqualTo(expected);
            }
        }
    }

    @Test
    void snapshotContinuationCrossesTransportsAndExpiresOnEdit() throws Exception {
        http.close();
        engine.close();
        Path wiki = tmp.resolve("wiki");
        for (String file : List.of("one.md", "two.md")) Files.writeString(wiki.resolve(file), "specialkeyword");
        engine = Engine.openSnapshots(wiki, OntologyTest.fixture(), tmp.resolve("snapshots"), "en");
        assertThat(engine.rebuild()).isTrue();
        http = HttpService.start("127.0.0.1", 0, new Tools(engine), log, apiKey);
        var args = new java.util.HashMap<String, Object>(Map.of(
                "query", "specialkeyword", "limit", 1, "continuation", "start"));
        var result = rest("search", StateFile.JSON.writeValueAsString(args), Map.of());
        assertThat(result.statusCode()).isEqualTo(200);
        var first = StateFile.JSON.readValue(result.body(), Map.class);
        assertThat(first.get("next_continuation")).isInstanceOf(String.class);
        args.put("continuation", first.get("next_continuation"));
        try (var mcp = client()) {
            mcp.initialize();
            var next = json(mcp.callTool(CallToolRequest.builder("wiki_search").arguments(args).build()));
            assertThat((List<?>) next.get("hits")).hasSize(1).isNotEqualTo(first.get("hits"));
        }
        Files.delete(wiki.resolve("two.md"));
        assertThat(engine.change(java.util.Set.of("two.md"))).isTrue();
        var stale = rest("search", StateFile.JSON.writeValueAsString(args), Map.of());
        assertThat(stale.statusCode()).isEqualTo(400);
        assertThat(stale.body()).contains("stale");
    }

    @Test
    void restErrorsAreJson() throws Exception {
        assertThat(raw("GET /api/v1/health HTTP/1.1\r\nHost: evil.example\r\nAuthorization: Bearer " + key + "\r\n\r\n"))
                .startsWith("HTTP/1.1 403 ");
        var refused = rest("health", null, Map.of("Authorization", "Bearer invalid"));
        assertThat(refused.statusCode()).isEqualTo(401);
        assertThat(refused.body()).contains("unauthorized", "401");
        assertThat(rest("health", null, Map.of("Origin", "https://example.org")).statusCode()).isEqualTo(403);
        assertThat(rest("page?path=missing.md", null, Map.of()).statusCode()).isEqualTo(404);
        assertThat(rest("search", null, Map.of()).statusCode()).isEqualTo(405);
        assertThat(rest("search", "{bad", Map.of()).statusCode()).isEqualTo(400);
        assertThat(rest("links?path=a&path=b", null, Map.of()).statusCode()).isEqualTo(400);
        assertThat(rest("search", "x".repeat(HttpService.MAX_REQUEST + 1), Map.of()).statusCode()).isEqualTo(413);
    }

    @Test
    void statisticsCombineSuccessfulViewsOnly() throws Exception {
        for (String p : List.of("begriffe/norm.md", "missing.md")) {
            post(Map.of(), toolCall("wiki_get", StateFile.JSON.writeValueAsString(Map.of("path", p))));
            rest("page?path=" + p, null, Map.of());
        }
        rest("search", "{\"query\":\"zzunknown\"}", Map.of());
        rest("health", null, Map.of("Authorization", "Bearer invalid"));
        http.close();
        String data = Files.readString(tmp.resolve("log/statistics.state"));
        assertThat(data).doesNotContain("missing.md", "zzunknown", key, "invalid", "127.0.0.1");
        var b = StateFile.JSON.readValue(data, Statistics.State.class).active().get("hour");
        assertThat(b.views).isEqualTo(2);
        assertThat(b.pages).containsExactly(Map.entry("begriffe/norm.md", 2L));
        assertThat(b.requests).isEqualTo(6);
        assertThat(b.errors).isEqualTo(3);
        assertThat(b.unauthorized).isOne();
        assertThat(b.bytes).isPositive();
        assertThat(b.empty).isOne();
        assertThat(b.routes).containsEntry("page", 2L);
        assertThat(b.tools).containsEntry("wiki_get", 2L);
    }

    @Test
    void bothTransportsReadThePublishedGeneration() throws Exception {
        var waiting = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        engine.beforeSwap = graph -> {
            waiting.countDown();
            try {
                assertThat(release.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        };
        Files.writeString(engine.wikiDir().resolve("new.md"), "# New");
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var rebuild = pool.submit(engine::rebuild);
            assertThat(waiting.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var restRead = pool.submit(() -> rest("page?path=new.md", null, Map.of()));
            var mcpRead = pool.submit(() -> post(Map.of(), toolCall("wiki_get", "{\"path\":\"new.md\"}")));
            release.countDown();
            assertThat(rebuild.get()).isTrue();
            assertThat(restRead.get().body()).contains("# New");
            assertThat(mcpRead.get().body()).contains("# New");
        }
    }

    @Test
    void restIsAvailableDuringInitialBuild() throws Exception {
        try (var fresh = Engine.open(engine.wikiDir(), OntologyTest.fixture(), tmp.resolve("second"), null);
             var secondLog = AccessLog.open(tmp.resolve("second-log"));
             var server = HttpService.start("127.0.0.1", 0, new Tools(fresh), secondLog, apiKey);
             var client = HttpClient.newHttpClient()) {
            for (String route : List.of("health", "page?path=a.md", "search", "pages")) {
                var request = authorized(server.uri().resolve("/api/v1/" + route));
                if (route.equals("search")) request.POST(HttpRequest.BodyPublishers.ofString("{}"));
                var reply = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
                assertThat(reply.statusCode()).isEqualTo(route.equals("health") ? 200 : 503);
            }
        }
    }
}
