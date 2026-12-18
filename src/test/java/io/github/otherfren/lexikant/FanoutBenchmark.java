// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

// The only edited files are created inside a fresh, exclusive scratch directory.
public final class FanoutBenchmark {
    private static long millis(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private static void require(boolean success, Engine engine) throws IOException {
        if (!success) throw new IOException("Benchmark failed at revision " + engine.revision()
                + " " + engine.status().error());
    }

    public static void main(String[] args) throws Exception {
        Path out = Files.createDirectory(Path.of(args[0]));
        int sources = Integer.parseInt(args[1]);
        if (sources < 10_001) throw new IllegalArgumentException("Expected more than 10000 sources");
        Path wiki = Files.createDirectory(out.resolve("wiki"));
        Path ontology = Files.writeString(out.resolve("ontology.yaml"),
                "version: 1\ntypes: {topic: {}}\npredicates: {link: {}}\nlink_keys: [alias, stem]\n");
        Path hub = Files.writeString(wiki.resolve("hub.md"), "---\ntype: topic\naliases: [central]\n---\noldtoken");
        for (int i = 0; i < sources; i++) {
            Path folder = wiki.resolve("p" + i / 1000);
            if (i % 1000 == 0) Files.createDirectory(folder);
            Files.writeString(folder.resolve(i + ".md"), "---\ntype: topic\n---\n[[central]]");
        }
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("sources", sources);
        report.put("codeRevision", args[2]);
        report.put("success", false);
        try (Engine engine = Engine.openSnapshots(wiki, Ontology.load(ontology), out.resolve("data"), "en")) {
            long start = System.nanoTime();
            require(engine.rebuild() && engine.status().edges() == sources, engine);
            report.put("importMs", millis(start));
            Tools tools = new Tools(engine);
            start = System.nanoTime();
            var response = tools.search(Map.of("relation", Map.of("target", "hub.md"), "limit", 10));
            require(((java.util.List<?>) response.get("hits")).size() == 10, engine);
            report.put("hubFilterMs", millis(start));
            for (int count : new int[]{1000, 10000}) {
                Set<String> paths = new LinkedHashSet<>();
                for (int i = 0; i < count; i++) {
                    String path = "p" + i / 1000 + "/" + i + ".md";
                    Files.writeString(wiki.resolve(path), "---\ntype: topic\n---\n[[central]] batch" + count);
                    paths.add(path);
                }
                start = System.nanoTime();
                require(engine.change(paths) && engine.status().edges() == sources, engine);
                report.put("batch" + count + "Ms", millis(start));
                require(engine.read(s -> !s.index().search("batch" + count, null, 0, 1).hits().isEmpty()), engine);
            }
            String old = engine.revision();
            var stop = new AtomicBoolean();
            try (var pool = Executors.newSingleThreadExecutor()) {
                var reads = pool.submit(() -> {
                    int prior = 0;
                    while (!stop.get()) {
                        boolean before = engine.read(s -> {
                            boolean original = old.equals(engine.revision());
                            boolean page = s.store().get("hub.md").orElseThrow().content().contains("oldtoken");
                            boolean text = !s.index().search("oldtoken", null, 0, 1).hits().isEmpty();
                            boolean edge = !s.store().links("p0/0.md", "out", null, 0, 1).items().isEmpty();
                            if (original != page || page != text || text != edge) throw new AssertionError("Mixed revision");
                            return original;
                        });
                        if (before) prior++;
                        Thread.sleep(20);
                    }
                    return prior;
                });
                try {
                    Files.writeString(hub, "---\ntype: topic\naliases: [renamed]\n---\nnewtoken");
                    start = System.nanoTime();
                    require(engine.change(Set.of("hub.md")), engine);
                    report.put("renameMs", millis(start));
                } finally {
                    stop.set(true);
                }
                int prior = reads.get();
                report.put("readsDuringReplacement", prior);
                require(prior > 0 && engine.status().edges() == 0 && !old.equals(engine.revision()), engine);
                require(engine.read(s -> !s.index().search("newtoken", null, 0, 1).hits().isEmpty()), engine);
            }
            engine.freshness(report);
            require(((Number) report.get("fallback_count")).longValue() > 0, engine);
            report.put("success", true);
        } finally {
            StateFile.save(out.resolve("fanout.json"), report);
        }
    }
}
