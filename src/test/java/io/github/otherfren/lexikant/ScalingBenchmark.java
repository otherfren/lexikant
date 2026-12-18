// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import static io.github.otherfren.lexikant.StateFile.JSON;

import io.github.otherfren.lexikant.Model.Graph;
import io.github.otherfren.lexikant.Model.Page;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

// Opt-in, one fresh JVM per build. Fingerprinting is outside the import timer.
public final class ScalingBenchmark {
    private final Map<String, Object> report = new LinkedHashMap<>();
    private final Map<String, Long> phases = new LinkedHashMap<>();
    private final Map<String, Long> peaks = new TreeMap<>();
    private long start;
    private long last;

    private void mark(String name) {
        long now = System.nanoTime();
        phases.put(name, (now - last) / 1_000_000);
        last = now;
    }

    private void sample(Path data) {
        resources(data).forEach((key, value) -> peaks.merge(key, value, Math::max));
    }

    static Map<String, Long> resources(Path data) {
        Map<String, Long> values = new java.util.TreeMap<>();
        values.put("heapBytes", ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
        for (var pool : ManagementFactory.getPlatformMXBeans(java.lang.management.BufferPoolMXBean.class)) {
            values.put(pool.getName() + "Bytes", pool.getMemoryUsed());
        }
        if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.UnixOperatingSystemMXBean unix) {
            values.put("openFiles", unix.getOpenFileDescriptorCount());
        }
        if (!Files.isDirectory(data)) return values;
        try (var files = Files.walk(data)) {
            long bytes = 0, commits = 0;
            for (var it = files.iterator(); it.hasNext();) {
                Path file = it.next();
                if (Files.isRegularFile(file)) {
                    bytes += Files.size(file);
                    if (file.getFileName().toString().startsWith("segments_")) commits++;
                }
            }
            values.put("storeBytes", bytes);
            values.put("commitFiles", commits);
        } catch (IOException | java.io.UncheckedIOException ignored) {
            // A merge can unlink files while sampling.
        }
        Path status = Path.of("/proc/self/status");
        if (Files.isRegularFile(status)) {
            try {
                for (String line : Files.readAllLines(status)) {
                    if (line.startsWith("VmHWM:")) values.put("peakRssKiB", Long.parseLong(line.split("\\s+")[1]));
                    if (line.startsWith("VmRSS:")) values.put("rssKiB", Long.parseLong(line.split("\\s+")[1]));
                }
            } catch (IOException ignored) {
                // Optional Linux metric.
            }
        }
        return values;
    }

    public static void main(String[] args) throws Exception {
        Path wiki = Path.of(args[0]).toRealPath();
        Path out = Path.of(args[1]).toAbsolutePath().normalize();
        if (!Files.isDirectory(wiki) || out.getParent().toRealPath().startsWith(wiki)) {
            throw new IllegalArgumentException("Expected a wiki directory and separate output location");
        }
        Files.createDirectory(out);
        ScalingBenchmark run = new ScalingBenchmark();
        run.report.put("codeRevision", args[2]);
        run.report.put("java", System.getProperty("java.runtime.version"));
        run.report.put("vmFlags", ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
                .filter(arg -> arg.startsWith("-Xmx") || arg.startsWith("-XX:NativeMemoryTracking=")
                        || arg.equals("-Dlexikant.timing=true")).toList());
        run.report.put("os", System.getProperty("os.name") + " " + System.getProperty("os.arch"));
        run.report.put("processors", Runtime.getRuntime().availableProcessors());
        run.report.put("maxHeapBytes", Runtime.getRuntime().maxMemory());
        run.report.put("phaseMs", run.phases);
        run.report.put("filesystem", Files.getFileStore(out).type());
        run.report.put("h2", org.h2.engine.Constants.FULL_VERSION);
        run.report.put("lucene", org.apache.lucene.util.Version.LATEST.toString());
        run.report.put("success", false);
        try (var timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()) {
            timer.scheduleWithFixedDelay(() -> run.sample(out.resolve("data")), 0, 1, java.util.concurrent.TimeUnit.SECONDS);
            if (args.length == 4 && args[3].equals("snapshots")) run.snapshot(wiki, out.resolve("data"));
            else run.build(wiki, out.resolve("data"));
            run.report.put("success", true);
        } catch (Exception | OutOfMemoryError e) {
            run.report.put("failure", e.getClass().getName());
            throw e;
        } finally {
            run.report.put("sampledPeak", run.peaks);
            var work = new TreeMap<String, Object>();
            for (var timing : ImportTiming.values())
                work.put(timing.name(), Map.of("calls", timing.calls(), "ms", timing.millis()));
            run.report.put("workerTotals", work);
            System.gc();
            run.report.put("heapAfterGcRequest", ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
            Path io = Path.of("/proc/self/io");
            if (Files.isReadable(io)) {
                for (String line : Files.readAllLines(io)) {
                    String[] pair = line.split(": ");
                    if (pair[0].equals("read_bytes") || pair[0].equals("write_bytes"))
                        run.report.put(pair[0], Long.parseLong(pair[1]));
                }
            }
            run.report.put("gcMs", ManagementFactory.getGarbageCollectorMXBeans().stream()
                    .mapToLong(gc -> Math.max(0, gc.getCollectionTime())).sum());
            Path status = Path.of("/proc/self/status");
            if (Files.isReadable(status)) {
                Files.readAllLines(status).stream().filter(l -> l.startsWith("VmHWM:"))
                        .forEach(l -> run.report.put("peakRssKiB", Long.parseLong(l.split("\\s+")[1])));
            }
            Files.write(out.resolve("report.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(run.report));
        }
    }

    private void snapshot(Path wiki, Path data) throws Exception {
        report.put("mode", "snapshots");
        start = last = System.nanoTime();
        Ontology ontology = Ontology.load(wiki.resolve("ontology.yaml"));
        String revision;
        try (var engine = Engine.openSnapshots(wiki, ontology, data, null)) {
            engine.checkpoint = stage -> mark(switch (stage) {
                case "parse" -> "openAndInventory";
                case "resolve" -> "readParseAndStore";
                case "audit" -> "resolve";
                case "index" -> "validate";
                case "analyze" -> "dictionary";
                case "verify" -> "lucene";
                case "beforeReplay" -> "verify";
                case "beforePointer" -> "reconcile";
                case "afterPointer" -> "pointer";
                case "beforeCleanup" -> "unlock";
                case "afterCleanup" -> "cleanup";
                default -> stage;
            });
            if (!engine.rebuild()) throw new IOException(engine.status().error());
            mark("publish");
            report.put("importMs", (last - start) / 1_000_000);
            report.put("pages", engine.status().pages());
            report.put("edges", engine.status().edges());
            report.put("findings", engine.status().findings());
            report.put("language", engine.status().lang());
            engine.freshness(report);
            revision = (String) report.get("revision");
            report.put("dictionarySize", engine.read(s -> s.index().dictionarySize()));
            try (var db = new SnapshotGraph(wiki, ontology, engine.read(Engine.Stores::store))) {
                report.putAll(db.volumeMetrics());
            }
            if (Boolean.getBoolean("lexikant.compare")) compare(engine, wiki, ontology, data);
            mark("metricsAndComparison");
        }
        mark("close");
        try (var files = Files.walk(data)) {
            long bytes = 0;
            for (Path file : files.filter(Files::isRegularFile).toList()) bytes += Files.size(file);
            report.put("storeBytes", bytes);
        }
        mark("measureStore");
        try (var engine = Engine.openSnapshots(wiki, ontology, data, null)) {
            engine.read(s -> {
                var items = s.store().list("", null, 1).items();
                if (!items.isEmpty()) s.store().get(items.getFirst().path()).orElseThrow();
                s.index().search("Athena", null, 0, 10);
                return null;
            });
            mark("restartToRead");
            Map<String, Object> status = new LinkedHashMap<>();
            engine.freshness(status);
            if (!revision.equals(status.get("revision"))) throw new IOException("Revision changed on restart");
        }
        Path fixture = wiki.resolve(".lexikant-fixture.json");
        if (Files.exists(fixture)) {
            var expected = JSON.readValue(Files.readAllBytes(fixture), Map.class);
            report.put("seed", expected.get("seed"));
            for (String key : List.of("pages", "edges", "bytes", "sections")) {
                if (expected.get(key) instanceof Number min && ((Number) report.get(key)).longValue() < min.longValue())
                    throw new IOException("Undersized fixture: " + key);
            }
        }
    }

    private void compare(Engine engine, Path wiki, Ontology ontology, Path data) throws Exception {
        Graph reference = GraphBuilder.build(VaultReader.read(wiki), ontology);
        var edges = new ArrayList<Model.Edge>();
        var findings = new ArrayList<Model.Finding>();
        var paths = reference.nodes().stream().map(Model.Node::path).collect(Collectors.toSet());
        var store = engine.read(Engine.Stores::store);
        try (var db = new SnapshotGraph(wiki, ontology, store)) {
            db.export(edges::add, findings::add);
            var expected = new java.util.HashMap<String, Model.Node>();
            reference.nodes().forEach(n -> expected.put(n.path(), n));
            for (var n : db.nodes(paths)) {
                var page = store.get(n.path()).orElseThrow();
                var actual = new Model.Node(n.path(), n.stem(), n.type(), n.title(), n.summary(), n.lang(),
                        n.aliases(), n.tags(), n.props(), page.content(), n.sections());
                if (!actual.equals(expected.remove(n.path()))) throw new IOException("Node mismatch: " + n.path());
            }
            if (!expected.isEmpty() || engine.status().pages() != paths.size()) throw new IOException("Page mismatch");
        }
        report.put("nodesSha256", fingerprint(reference.nodes().stream()));
        report.put("edgesSha256", fingerprint(edges.stream()));
        report.put("findingsSha256", fingerprint(findings.stream()));
        if (!report.get("edgesSha256").equals(fingerprint(reference.edges().stream()))
                || !report.get("findingsSha256").equals(fingerprint(reference.findings().stream()))) {
            throw new IOException("Snapshot differs from clean reference");
        }
        report.put("rankedHits", engine.read(s -> probes(s.index())));
        report.put("referenceMatched", true);
        profileTypes(reference, data, wiki);
        report.put("domainHits", engine.read(s -> probes(s.index(),
                List.of("H2O", "pH", "CO", "Co", "buffer", "أثينا", "אתנה", "Athéna"))));
    }

    // Only on small, freshly imported comparison corpora. Count one posting per field, term and document.
    private void profileTypes(Graph reference, Path snapshotData, Path wiki) throws IOException {
        var groups = new TreeMap<String, Map<String, Long>>();
        var pages = new java.util.HashMap<String, Map<String, Long>>();
        for (var node : reference.nodes()) {
            var group = groups.computeIfAbsent(node.type(), k -> new TreeMap<>());
            pages.put(node.path(), group);
            group.merge("pages", 1L, Long::sum);
            group.merge("aliases", (long) node.aliases().size(), Long::sum);
            group.merge("sections", (long) node.sections().size(), Long::sum);
            byte[] raw = Files.readAllBytes(wiki.resolve(node.path()));
            group.merge("bytes", (long) raw.length, Long::sum);
            var zipped = new java.io.ByteArrayOutputStream();
            try (var gzip = new java.util.zip.GZIPOutputStream(zipped)) {
                gzip.write(raw);
            }
            group.merge("gzipBytes", (long) zipped.size(), Long::sum);
        }
        for (var edge : reference.edges()) pages.get(edge.src()).merge("edges", 1L, Long::sum);
        Path dir = Path.of(report.get("revision").toString().split("/")[0]);
        try (var storage = org.apache.lucene.store.FSDirectory.open(snapshotData.resolve("builds").resolve(dir).resolve("index"));
             var index = org.apache.lucene.index.DirectoryReader.open(storage)) {
            for (var leaf : index.leaves()) {
                var reader = leaf.reader();
                var stored = reader.storedFields();
                var documents = new ArrayList<Map<String, Long>>();
                for (int i = 0; i < reader.maxDoc(); i++)
                    documents.add(pages.get(stored.document(i, java.util.Set.of("path")).get("path")));
                for (var field : reader.getFieldInfos()) {
                    var terms = reader.terms(field.name);
                    if (terms == null) continue;
                    var it = terms.iterator();
                    org.apache.lucene.index.PostingsEnum docs = null;
                    while (it.next() != null) {
                        docs = it.postings(docs, org.apache.lucene.index.PostingsEnum.NONE);
                        for (int id = docs.nextDoc(); id != org.apache.lucene.index.PostingsEnum.NO_MORE_DOCS; id = docs.nextDoc())
                            if (reader.getLiveDocs() == null || reader.getLiveDocs().get(id))
                                documents.get(id).merge("postings", 1L, Long::sum);
                    }
                }
            }
        }
        report.put("byType", groups);
    }

    private Map<String, Object> probes(SearchIndex index) {
        return probes(index, List.of("liberty", "freedom", "Eigentum", "Freiheit", "Athena", "Αθηνά", "東京"));
    }

    private Map<String, Object> probes(SearchIndex index, List<String> queries) {
        Map<String, Object> hits = new LinkedHashMap<>();
        for (String query : queries) {
            hits.put(query, index.search(query, SearchIndex.Filter.NONE, 0, 10).hits().stream()
                    .map(h -> List.of(h.path(), h.section())).toList());
        }
        return hits;
    }

    private void build(Path wiki, Path data) throws Exception {
        Path config = wiki.resolve("ontology.yaml");
        Path fixture = wiki.resolve(".lexikant-fixture.json");
        Map<?, ?> expected = Files.exists(fixture) ? JSON.readValue(Files.readAllBytes(fixture), Map.class) : Map.of();
        Map<String, Object> metadata = new LinkedHashMap<>();
        for (String key : List.of("pages", "bytes", "links", "sections", "edges", "seed")) {
            if (expected.get(key) instanceof Number value) metadata.put(key, value);
        }
        report.put("fixture", metadata);
        report.put("ontologySha256", HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(config))));
        start = last = System.nanoTime();
        Ontology ontology = Ontology.load(config);
        Files.createDirectory(data);
        try (H2Store store = H2Store.open(data, ontology); SearchIndex index = SearchIndex.open(data)) {
            mark("open");
            List<Path> paths = new ArrayList<>();
            VaultReader.discover(wiki, paths::add);
            mark("discovery");
            List<Page> pages = new ArrayList<>();
            long bytes = 0;
            for (Path path : paths) {
                bytes += Files.size(path);
                pages.add(VaultReader.readPage(wiki, path));
            }
            pages.sort(Comparator.comparing(Page::path));
            mark("readAndParse");
            report.put("bytes", bytes);
            report.put("pages", pages.size());
            report.put("bodyReferences", pages.stream().mapToLong(p -> p.links().size()).sum());
            report.put("sections", pages.stream().mapToLong(p -> p.sections().size()).sum());
            Graph graph = GraphBuilder.build(pages, ontology);
            String lang = "en".equals(Engine.pagesLang(graph.nodes())) ? "en" : "de";
            mark("graphAndLanguage");
            report.put("language", lang);
            report.put("edges", graph.edges().size());
            report.put("findings", graph.findings().size());
            store.prepare(graph, ontology);
            mark("sql");
            var pending = index.prepare(graph, lang);
            mark("lucene");
            store.activate();
            pending.commit();
            mark("publish");
            report.put("importMs", (last - start) / 1_000_000);
            report.put("dictionarySize", index.dictionarySize());
            report.put("rankedHits", probes(index));
            report.put("findingsByKind", graph.findings().stream().collect(Collectors.groupingBy(
                    Model.Finding::kind, TreeMap::new, Collectors.counting())));
            report.put("nodesSha256", fingerprint(graph.nodes().stream()));
            report.put("edgesSha256", fingerprint(graph.edges().stream()));
            report.put("findingsSha256", fingerprint(graph.findings().stream()));
        }
        report.put("h2Bytes", Files.size(data.resolve("graph.mv.db")));
        long size = 0;
        try (var files = Files.list(data.resolve("index"))) {
            for (Path file : files.toList()) size += Files.size(file);
        }
        report.put("indexBytes", size);
        for (String key : List.of("bytes", "pages", "edges", "sections")) {
            if (expected.get(key) instanceof Number min && ((Number) report.get(key)).longValue() < min.longValue()) {
                throw new IOException("Undersized fixture: " + key);
            }
        }
    }

    static String fingerprint(Stream<?> records) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        // Sort fixed-length hashes instead of retaining serialized page contents.
        var hashes = records.map(record -> sha.digest(JSON.writeValueAsBytes(record)))
                .sorted(Arrays::compareUnsigned).toList();
        hashes.forEach(sha::update);
        return HexFormat.of().formatHex(sha.digest());
    }
}
