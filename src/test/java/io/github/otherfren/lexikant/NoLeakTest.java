// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

// The real process, so that every byte it prints or writes is seen.
class NoLeakTest {

    private static final String ONTOLOGY = Path.of("src/test/resources/ontology.yaml").toAbsolutePath().toString();
    private static final String CALL =
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"wiki_props\",\"arguments\":{}}}";

    @TempDir
    Path tmp;

    @Test
    void neitherARightNorAWrongKeyIsPrintedOrLogged() throws Exception {
        Path wiki = tmp.resolve("wiki");
        FixtureWiki.writeTo(wiki);
        Path keyFile = tmp.resolve("key/k");
        Path logDir = tmp.resolve("log");
        Path dataDir = tmp.resolve("data");
        Path out = tmp.resolve("stdout");
        Path err = tmp.resolve("stderr");
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx256m",
                "-cp", System.getProperty("java.class.path"), Main.class.getName(), wiki.toString(),
                "--ontology", ONTOLOGY, "--port", "0", "--data", dataDir.toString(), "--log", logDir.toString(),
                "--key-file", keyFile.toString())
                .redirectOutput(out.toFile()).redirectError(err.toFile()).start();
        List<String> sent = new ArrayList<>();
        try {
            URI uri = URI.create(ready(p, out).split(" ")[1]);
            String key = Files.readString(keyFile).strip();
            String wrong = ApiKey.generate();
            sent.addAll(List.of(key, wrong, ApiKeyTest.swapCase(key)));
            try (HttpClient c = HttpClient.newHttpClient()) {
                assertThat(post(c, uri, "Bearer " + key).statusCode()).isEqualTo(200);
                for (String credential : List.of(key, wrong)) {
                    var request = HttpRequest.newBuilder(uri.resolve("/api/v1/health"))
                            .header("Authorization", "Bearer " + credential).build();
                    assertThat(c.send(request, HttpResponse.BodyHandlers.ofString()).statusCode())
                            .isEqualTo(credential.equals(key) ? 200 : 401);
                }
                assertThat(post(c, uri, "Bearer " + wrong).statusCode()).isEqualTo(401);
                assertThat(post(c, uri, "Bearer " + ApiKeyTest.swapCase(key)).statusCode()).isEqualTo(401);
                assertThat(post(c, uri, "Bearer " + key + "x").statusCode()).isEqualTo(401);
                assertThat(post(c, uri, key).statusCode()).isEqualTo(401);
                assertThat(post(c, URI.create(uri + "?access_token=" + key), "Bearer " + wrong).statusCode())
                        .isEqualTo(401);
            }
        } finally {
            p.destroy();
            if (!p.waitFor(30, TimeUnit.SECONDS)) {
                p.destroyForcibly().waitFor();
            }
        }
        List<Path> files = new ArrayList<>(List.of(out, err));
        for (Path dir : List.of(logDir, dataDir)) {
            try (Stream<Path> s = Files.walk(dir)) {
                s.filter(Files::isRegularFile).forEach(files::add);
            }
        }
        assertThat(Files.size(logDir.resolve(AccessLog.NEWEST))).isPositive();
        assertThat(Files.readString(logDir.resolve("application.0.log")))
                .contains("event=started", "event=build", "event=stopped");
        assertThat(logDir.resolve("ontology-baseline.json")).exists();
        assertThat(logDir.resolve("statistics.state")).exists();
        assertThat(logDir.resolve("statistics.0.log")).exists();
        for (Path f : files) {
            String content = Files.readString(f, StandardCharsets.ISO_8859_1);
            for (String s : sent) {
                assertThat(content.contains(s)).withFailMessage("%s holds a sent credential", f).isFalse();
            }
        }
        assertThat(Files.readString(err)).contains("event=started").contains("key_file=" + keyFile)
                .contains("key_state=created");
    }

    private static String ready(Process p, Path out) throws IOException, InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < deadline) {
            for (String line : Files.readAllLines(out)) {
                if (line.startsWith("ready ")) {
                    return line;
                }
            }
            assertThat(p.isAlive()).as("process alive").isTrue();
            Thread.sleep(50);
        }
        throw new AssertionError("no ready line");
    }

    private static HttpResponse<String> post(HttpClient c, URI uri, String authorization) throws Exception {
        return c.send(HttpRequest.newBuilder(uri).header("Authorization", authorization)
                .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(CALL)).build(), HttpResponse.BodyHandlers.ofString());
    }
}
