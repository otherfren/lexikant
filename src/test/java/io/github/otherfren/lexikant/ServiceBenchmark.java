// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import static io.github.otherfren.lexikant.StateFile.JSON;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.Implementation;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

// Run only on a newly generated scratch wiki. The load clock is independent of request completion.
public final class ServiceBenchmark {
    private static final String[] ROUTES = {"search", "page", "links", "search", "resolve", "neighbors",
            "search", "page", "search", "links", "pages", "search", "page", "resolve", "search", "links",
            "health", "search", "page", "search"};
    private final String key = ApiKey.generate();
    private final Map<String, Histogram> results = new ConcurrentHashMap<>();
    private final List<McpSyncClient> clients = new ArrayList<>();
    private final Path wiki;
    private final Path out;
    private final int pages;
    private final int rate;
    private final int parallel;
    private final int duration;
    private final int warmup;
    private final int restart;
    private int edits;
    private long rejected;
    private final Map<String, Object> report = new TreeMap<>();

    private static final class Histogram {
        final TreeMap<Long, Long> bins = new TreeMap<>();
        long samples;
        long errors;

        synchronized void add(long nanos, boolean error) {
            samples++;
            if (error) errors++;
            bins.merge(TimeUnit.NANOSECONDS.toMillis(nanos), 1L, Long::sum);
        }

        long percentile(int p) {
            long seen = 0;
            for (var entry : bins.entrySet()) {
                seen += entry.getValue();
                if (seen * 100 >= samples * p) return entry.getKey();
            }
            return 0;
        }

        synchronized Map<String, Long> summary() {
            return Map.of("samples", samples, "errors", errors, "p50Ms", percentile(50),
                    "p95Ms", percentile(95), "p99Ms", percentile(99), "maxMs", bins.lastKey());
        }
    }

    private ServiceBenchmark(String[] args) throws IOException {
        out = Path.of(args[0]);
        wiki = out.resolve("wiki");
        warmup = Integer.parseInt(args[1]);
        duration = Integer.parseInt(args[2]);
        restart = Integer.parseInt(args[6]);
        if (restart < 0) throw new IllegalArgumentException("Invalid restart interval");
        rate = Integer.parseInt(args[3]);
        parallel = Integer.parseInt(args[4]);
        if (warmup < 0 || duration < 1 || rate < 1 || parallel < 1) throw new IllegalArgumentException();
        var fixture = JSON.readTree(Files.readAllBytes(wiki.resolve(".lexikant-fixture.json")));
        pages = fixture.get("pages").asInt();
        report.put("fixture", fixture);
        report.put("codeRevision", args[5]);
        report.put("java", System.getProperty("java.runtime.version"));
        report.put("maxHeapBytes", Runtime.getRuntime().maxMemory());
        report.put("warmupSeconds", warmup);
        report.put("seconds", duration);
        report.put("rate", rate);
        report.put("clients", parallel);
        report.put("restartIntervalSeconds", restart);
    }

    public static void main(String[] args) throws Exception {
        ServiceBenchmark run = new ServiceBenchmark(args);
        try {
            run.execute();
        } finally {
            var timings = new TreeMap<String, Object>();
            run.results.forEach((name, histogram) -> timings.put(name, histogram.summary()));
            run.report.put("timings", timings);
            StateFile.save(run.out.resolve("service.json"), run.report);
        }
        if (!Long.valueOf(0).equals(run.report.get("rejected"))
                || run.results.values().stream().anyMatch(h -> h.errors > 0)) throw new IOException("Service errors");
    }

    private void execute() throws Exception {
        Path ontology = wiki.resolve("ontology.yaml");
        Path data = Files.createDirectory(out.resolve("data"));
        // Exclusive creation protects any pre-existing file, even if the runner is called directly.
        Files.writeString(wiki.resolve("probe.md"), "probeinitial [[p0/page1]]", java.nio.file.StandardOpenOption.CREATE_NEW);
        int left = duration;
        List<Long> recovery = new ArrayList<>();
        report.put("recoveryMs", recovery);
        while (left > 0) {
            int interval = restart == 0 ? left : Math.min(left, restart);
            cycle(ontology, data, interval, left == duration, recovery);
            left -= interval;
        }
    }

    private void cycle(Path ontology, Path data, int interval, boolean initial, List<Long> recovery) throws Exception {
        long start = System.nanoTime();
        try (Engine engine = Engine.openSnapshots(wiki, Ontology.load(ontology), data, null);
             AccessLog log = new AccessLog(out.resolve("log"), AccessLog.LIMIT, AccessLog.COUNT, message -> {});
             WikiWatcher watcher = new WikiWatcher(wiki, data, ontology, Duration.ofMillis(150), engine::rebuild,
                     () -> engine.loadOntology(ontology), engine::watchProblem).changes(engine::enqueue)) {
            engine.monitorOntology(out.resolve("log"), false);
            engine.scheduleVerification(ontology);
            watcher.start();
            if (!initial && engine.revision() == null) throw new IOException("Snapshot missing on restart");
            if (!engine.rebuild()) throw new IOException(engine.status().error());
            long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            if (initial) report.put("importMs", ms);
            else recovery.add(ms);
            report.put("pages", engine.status().pages());
            report.put("edges", engine.status().edges());
            try (HttpService http = HttpService.start("127.0.0.1", 0, new Tools(engine), log, ApiKey.of(key));
                 HttpClient rest = HttpClient.newHttpClient()) {
                URI uri = http.uri();
                try {
                    for (int i = 0; i < parallel; i++) {
                        var client = McpClient.sync(HttpClientStreamableHttpTransport
                                .builder(uri.getScheme() + "://" + uri.getAuthority()).endpoint(uri.getPath())
                                .httpRequestCustomizer((b, method, u, body, ctx) ->
                                        b.header("Authorization", "Bearer " + key)).build())
                                .clientInfo(new Implementation("scaling-benchmark", "1")).build();
                        clients.add(client);
                        client.initialize();
                    }
                    try (var sampler = Executors.newSingleThreadScheduledExecutor()) {
                        var task = sampler.scheduleWithFixedDelay(() -> {
                            try {
                                recordResources(engine, data);
                            } catch (IOException e) {
                                throw new java.io.UncheckedIOException(e);
                            }
                        }, 0, 30, TimeUnit.SECONDS);
                        try {
                            if (initial && warmup > 0) load(uri, rest, engine, warmup, false);
                            load(uri, rest, engine, interval, true);
                        } finally {
                            if (!task.cancel(false)) task.get();
                        }
                    }
                    recordResources(engine, data);
                } finally {
                    clients.forEach(McpSyncClient::close);
                    clients.clear();
                }
            }
        }
    }

    private void recordResources(Engine engine, Path data) throws IOException {
        Map<String, Object> row = new TreeMap<>(ScalingBenchmark.resources(data));
        engine.freshness(row);
        Instant now = Instant.now();
        row.put("at", now.toString());
        if (row.get("oldest_pending_at") instanceof String since)
            row.put("pendingAgeMs", Duration.between(Instant.parse(since), now).toMillis());
        try (var files = Files.list(out.resolve("tmp"))) {
            row.put("tempEntries", files.count());
        }
        try (var files = Files.list(data.resolve("builds"))) {
            row.put("builds", files.count());
        }
        Files.writeString(out.resolve("resources.jsonl"), JSON.writeValueAsString(row) + "\n",
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
    }

    private void load(URI uri, HttpClient rest, Engine engine, int seconds, boolean measure) throws Exception {
        Semaphore backlog = new Semaphore(parallel * 4);
        long start = System.nanoTime();
        try (var pool = Executors.newFixedThreadPool(parallel);
             var edits = Executors.newSingleThreadExecutor()) {
            for (int i = 0; i < Math.multiplyExact(seconds, rate); i++) {
                long scheduled = start + i * 1_000_000_000L / rate;
                while (System.nanoTime() < scheduled) LockSupport.parkNanos(scheduled - System.nanoTime());
                int id = i;
                if (i % (rate * 5) == 0) edits.execute(() -> edit(engine, measure));
                if (!backlog.tryAcquire()) {
                    rejected++;
                    continue;
                }
                pool.execute(() -> {
                    String route = ROUTES[id % ROUTES.length];
                    boolean mcp = ((id + id / ROUTES.length) & 1) != 0;
                    boolean error = true;
                    try {
                        request(uri, rest, id, route, mcp);
                        error = false;
                    } catch (Exception ignored) {
                        // Only counts are persisted. Requests can contain sensitive text.
                    } finally {
                        if (measure) sample((mcp ? "mcp." : "rest.") + route, scheduled, error);
                        backlog.release();
                    }
                });
            }
        }
        if (measure) report.put("rejected", rejected);
    }

    private void request(URI uri, HttpClient rest, int id, String route, boolean mcp) throws Exception {
        int page = (int) ((id * 7919L + 1) % pages);
        String path = "p" + page / 1000 + "/page" + page + ".md";
        Map<String, Object> args = switch (route) {
            case "resolve" -> Map.of("name", "Athena");
            case "search" -> Map.of("query", id % 3 == 0 ? "Athena" : "history", "limit", 10);
            case "health", "pages" -> Map.of("limit", 10);
            default -> Map.of("path", path);
        };
        if (mcp) {
            var result = clients.get(id % parallel).callTool(CallToolRequest.builder(RestServlet.ROUTES.get(route))
                    .arguments(args).build());
            if (Boolean.TRUE.equals(result.isError())) throw new IOException("Tool failed");
        } else {
            var builder = HttpRequest.newBuilder().header("Authorization", "Bearer " + key)
                    .timeout(Duration.ofSeconds(15));
            String url = RestServlet.BASE + "/" + route;
            if (route.equals("search")) {
                builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(
                        JSON.writeValueAsBytes(args)));
            } else {
                var arg = args.entrySet().iterator().next();
                url += "?" + arg.getKey() + "=" + arg.getValue();
            }
            var response = rest.send(builder.uri(uri.resolve(url)).build(), HttpResponse.BodyHandlers.discarding());
            if (response.statusCode() != 200) throw new IOException("Request failed");
        }
    }

    private void edit(Engine engine, boolean measure) {
        int id = ++edits;
        long start = System.nanoTime();
        boolean failed = true;
        try {
            String token = (measure ? "measured" : "warmup") + id;
            String target = "p0/page" + (1 + id % 2);
            Path tmp = Files.writeString(wiki.resolve(".probe.tmp"), token + " [[" + target + "]]");
            Files.move(tmp, wiki.resolve("probe.md"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            start = System.nanoTime();
            while (System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5)) {
                boolean visible = engine.read(s -> {
                    boolean text = !s.index().search(token, null, 0, 1).hits().isEmpty();
                    boolean content = s.store().get("probe.md").orElseThrow().content().contains(token);
                    boolean link = s.store().links("probe.md", "out", null, 0, 1).items().getFirst()
                            .path().equals(target + ".md");
                    if (text != content || (text && !link)) throw new IllegalStateException("Mixed revision");
                    return text;
                });
                if (visible) {
                    failed = false;
                    return;
                }
                Thread.sleep(10);
            }
        } catch (Exception ignored) {
            // A timeout, exception or inconsistent read fails the measurement.
        } finally {
            if (measure) sample("visibility", start, failed);
        }
    }

    private void sample(String name, long scheduled, boolean error) {
        results.computeIfAbsent(name, k -> new Histogram()).add(System.nanoTime() - scheduled, error);
    }
}
