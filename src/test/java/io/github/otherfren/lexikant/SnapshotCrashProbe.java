// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

// Opt-in hard stops only in disposable child JVMs, outside the regular Maven test suite.
public final class SnapshotCrashProbe {
    private static Engine open(Path root) {
        return Engine.openSnapshots(root.resolve("wiki"), Ontology.load(root.resolve("ontology.yaml")),
                root.resolve("data"), "de");
    }

    public static void main(String[] args) throws Exception {
        Path out = Path.of(args[0]);
        if (args.length == 2) {
            try (var engine = open(out)) {
                engine.checkpoint = event -> {
                    if (event.equals(args[1])) Runtime.getRuntime().halt(73);
                };
                engine.change(Set.of("page.md"));
                throw new AssertionError("Missed interruption point " + args[1]);
            }
        }
        Files.createDirectory(out);
        for (String phase : List.of("beforeLucene", "afterLucene", "beforeSql", "afterSql", "afterSwap",
                "resolve", "audit", "index", "beforePointer", "afterPointer", "beforeCleanup", "afterCleanup")) {
            Path root = Files.createDirectory(out.resolve(phase));
            Path wiki = Files.createDirectory(root.resolve("wiki"));
            Files.writeString(root.resolve("ontology.yaml"), "version: 1\ntypes: {topic: {}}\npredicates: {link: {}}\n");
            Path page = Files.writeString(wiki.resolve("page.md"), "originaltoken");
            String old;
            try (Engine engine = open(root)) {
                if (!engine.rebuild()) throw new IOException(engine.status().error());
                old = engine.revision();
            }
            boolean stage = Set.of("resolve", "audit", "index", "beforePointer", "afterPointer", "beforeCleanup", "afterCleanup").contains(phase);
            Files.writeString(page, stage ? "editedtoken Zeitschrift Zeitschrift Zeitschrift" : "editedtoken");
            Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Xmx256m", "-cp", System.getProperty("java.class.path"), SnapshotCrashProbe.class.getName(),
                    root.toString(), phase).redirectErrorStream(true).redirectOutput(root.resolve("child.log").toFile()).start();
            if (!child.waitFor(60, TimeUnit.SECONDS)) {
                child.destroyForcibly();
                throw new IOException("Child timed out at " + phase);
            }
            if (child.exitValue() != 73) throw new IOException("Child failed at " + phase);
            boolean published = Set.of("afterSql", "afterSwap", "afterPointer", "beforeCleanup", "afterCleanup").contains(phase);
            try (Engine engine = open(root)) {
                if (engine.revision() == null || published == old.equals(engine.revision()))
                    throw new IOException("Incorrect restart revision at " + phase);
                verify(engine, phase, published);
                if (Set.of("resolve", "audit", "index").contains(phase)) {
                    String interrupted = StateFile.JSON.readTree(Files.readAllBytes(root.resolve("data/STAGING")))
                            .get("id").asString();
                    engine.checkpoint = event -> {
                        if (event.equals("parse")) throw new AssertionError("Discarded checkpoint at " + phase);
                        if (event.equals("afterPointer") && !engine.revision().startsWith(interrupted))
                            throw new AssertionError("Did not resume " + phase);
                    };
                }
                if (!engine.rebuild()) throw new IOException(phase + " " + engine.status().error());
                verify(engine, phase, true);
            }
        }
    }

    private static void verify(Engine engine, String phase, boolean published) {
        engine.read(s -> {
            boolean graph = s.store().get("page.md").orElseThrow().content().contains("editedtoken");
            boolean index = !s.index().search("editedtoken", null, 0, 1).hits().isEmpty();
            if (graph != published || index != published) throw new AssertionError("Inconsistent stores at " + phase);
            return null;
        });
    }
}
