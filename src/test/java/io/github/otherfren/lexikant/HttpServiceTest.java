// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import static org.assertj.core.api.Assertions.assertThat;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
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

    @BeforeEach
    void setUp() throws Exception {
        Path wiki = tmp.resolve("wiki");
        FixtureWiki.writeTo(wiki);
        engine = Engine.open(wiki, OntologyTest.fixture(), tmp.resolve("data"), null);
        engine.rebuild();
        http = HttpService.start("127.0.0.1", 0, new Tools(engine));
    }

    @AfterEach
    void tearDown() {
        http.close();
        engine.close();
    }

    private McpSyncClient client() {
        URI uri = http.uri();
        return McpClient.sync(HttpClientStreamableHttpTransport
                .builder(uri.getScheme() + "://" + uri.getAuthority()).endpoint(uri.getPath()).build()).build();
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
        HttpRequest.Builder b = HttpRequest.newBuilder(http.uri())
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{}}"));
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
            HttpResponse<String> r = c.send(HttpRequest.newBuilder(other).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertThat(r.statusCode()).isEqualTo(404);
            assertThat(r.headers().firstValue("Server")).isEmpty();
        }
    }

    @Test
    void aTakenPortFailsToStart() {
        int port = http.uri().getPort();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> HttpService.start("127.0.0.1", port, new Tools(engine)))
                .isInstanceOf(java.io.IOException.class);
    }
}
