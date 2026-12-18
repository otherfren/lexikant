// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.util.UUID;

// Physical build identity is immutable. The transaction in H2 selects the Lucene revision within it.
record PublishedBuild(Path directory, Engine.Stores stores, SnapshotGraph.Summary summary) {
    private static final int FORMAT = 8;
    private record Manifest(int format, String id, String wiki, String ontology, String override,
                            String parser, String analyzer, String rootKey) {}

    static void checkSpace(java.nio.file.FileStore volume, long previous) throws IOException {
        long required = Math.max(64L << 20, previous + previous / 4);
        if (volume.getUsableSpace() < required)
            throw new IOException("Insufficient space for snapshot, need " + required + " bytes free");
    }

    static Path staging(Path data, Path wiki, Ontology ontology, String override, PublishedBuild old)
            throws IOException {
        Path builds = Files.createDirectories(data.resolve("builds"));
        long bytes = 0;
        if (old != null) {
            try (var files = Files.walk(old.directory())) {
                for (Path file : files.filter(Files::isRegularFile).toList()) bytes += Files.size(file);
            }
        }
        checkSpace(Files.getFileStore(builds), bytes);
        Path dir = Files.createDirectory(builds.resolve(UUID.randomUUID().toString()));
        StateFile.save(data.resolve("STAGING"), manifest(dir, wiki, ontology, override));
        return dir;
    }

    static Path interrupted(Path data, Path wiki, Ontology ontology, String override) {
        try {
            Manifest saved = StateFile.JSON.readValue(Files.readAllBytes(data.resolve("STAGING")), Manifest.class);
            Path dir = data.resolve("builds").resolve(UUID.fromString(saved.id()).toString());
            if (!Files.isRegularFile(dir.resolve("graph.mv.db")) || Files.exists(dir.resolve("manifest.json"))
                    || selected(data, "CURRENT", dir) || selected(data, "PREVIOUS", dir)
                    || Files.isSymbolicLink(dir) || !manifest(dir, wiki, ontology, override).equals(saved)) return null;
            return dir;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static boolean selected(Path data, String name, Path dir) throws IOException {
        Path pointer = data.resolve(name);
        return Files.exists(pointer) && Files.readString(pointer).strip().equals(dir.getFileName().toString());
    }

    static String rootKey(Path wiki) throws IOException {
        var attrs = Files.readAttributes(wiki, java.nio.file.attribute.BasicFileAttributes.class);
        if (!attrs.isDirectory()) throw new IOException("Missing wiki root");
        return String.valueOf(attrs.fileKey());
    }

    private static Manifest manifest(Path dir, Path wiki, Ontology ontology, String override) throws IOException {
        return new Manifest(FORMAT, dir.getFileName().toString(), wiki.toRealPath().toString(), ontology.digest,
                override, "markdown-1", "lexikant-1/" + org.apache.lucene.util.Version.LATEST, rootKey(wiki));
    }

    static boolean rootReplaced(Path data, Path wiki) throws IOException {
        Path pointer = data.resolve("CURRENT");
        if (!Files.isRegularFile(pointer)) return false;
        String id = Files.readString(pointer).strip();
        Manifest prior;
        try {
            Path file = data.resolve("builds").resolve(UUID.fromString(id).toString()).resolve("manifest.json");
            if (!Files.isRegularFile(file)) return false;
            prior = StateFile.JSON.readValue(Files.readAllBytes(file), Manifest.class);
        } catch (RuntimeException invalid) {
            return false;
        }
        return wiki.toRealPath().toString().equals(prior.wiki())
                && prior.rootKey() != null && !prior.rootKey().equals(rootKey(wiki));
    }

    static PublishedBuild reopen(Path data, Path wiki, Ontology ontology, String override)
            throws IOException, SQLException {
        IOException failure = null;
        for (String pointer : java.util.List.of("CURRENT", "PREVIOUS")) {
            Path current = data.resolve(pointer);
            if (!Files.exists(current)) continue;
            try {
                PublishedBuild build = reopen(data, wiki, ontology, override, current);
                if (build != null) {
                    if (pointer.equals("PREVIOUS")) {
                        try {
                            pointer(data, "CURRENT", build.directory());
                        } catch (IOException | RuntimeException e) {
                            build.stores().close();
                            throw e;
                        }
                    }
                    return build;
                }
            } catch (IOException | SQLException | RuntimeException e) {
                failure = new IOException("Invalid " + pointer + " snapshot: " + Engine.oneLine(e), e);
            }
        }
        if (failure != null) throw failure;
        return null;
    }

    private static PublishedBuild reopen(Path data, Path wiki, Ontology ontology, String override, Path current)
            throws IOException, SQLException {
        String id = UUID.fromString(Files.readString(current).strip()).toString();
        Path dir = data.resolve("builds").resolve(id);
        Manifest saved = StateFile.JSON.readValue(Files.readAllBytes(dir.resolve("manifest.json")), Manifest.class);
        if (!manifest(dir, wiki, ontology, override).equals(saved)) return null;
        if (!Files.isRegularFile(dir.resolve("graph.mv.db")) || !Files.isDirectory(dir.resolve("index")))
            throw new IOException("Incomplete snapshot " + id);
        Engine.Stores stores = Engine.openStores(dir, ontology, true);
        try {
            SnapshotGraph.Summary summary;
            try (var graph = new SnapshotGraph(wiki, ontology, stores.store())) {
                summary = graph.summary();
                if (!summary.revision().startsWith(id + "/")
                        || graph.count("SELECT COUNT(*) FROM inventory") != summary.pages())
                    throw new IOException("Snapshot identity or inventory mismatch");
            }
            stores.index().recover(summary.revision());
            stores.index().verify(summary);
            return new PublishedBuild(dir, stores, summary);
        } catch (IOException | SQLException | RuntimeException e) {
            stores.close();
            throw e;
        }
    }

    void publish(Path data, Path wiki, Ontology ontology, String override, PublishedBuild previous) throws IOException {
        Path file = directory.resolve("manifest.json");
        StateFile.save(file, manifest(directory, wiki, ontology, override));
        force(file);
        sync(directory);
        sync(directory.getParent());
        if (previous != null) pointer(data, "PREVIOUS", previous.directory);
        pointer(data, "CURRENT", directory);
    }

    static Path prior(Path data) {
        try {
            String id = UUID.fromString(Files.readString(data.resolve("PREVIOUS")).strip()).toString();
            return data.resolve("builds").resolve(id);
        } catch (IOException | IllegalArgumentException e) {
            return null;
        }
    }

    // Only retire a previously selected build. Never sweep unknown directories or follow symbolic links.
    static void retire(Path data, Path candidate) throws IOException {
        if (candidate == null || Files.isSymbolicLink(candidate) || selected(data, "CURRENT", candidate)
                || selected(data, "PREVIOUS", candidate)) return;
        Path file = candidate.resolve("manifest.json");
        if (!Files.isRegularFile(file)) return;
        Manifest saved = StateFile.JSON.readValue(Files.readAllBytes(file), Manifest.class);
        if (saved.format() != FORMAT || !saved.id().equals(candidate.getFileName().toString())) return;
        try (var files = Files.walk(candidate)) {
            for (Path path : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }

    private static void pointer(Path data, String name, Path directory) throws IOException {
        Path tmp = Files.createTempFile(data, "." + name + "-", ".tmp");
        try {
            Files.writeString(tmp, directory.getFileName().toString());
            force(tmp);
            Files.move(tmp, data.resolve(name), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            sync(data);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static void force(Path path) throws IOException {
        try (FileChannel file = FileChannel.open(path, StandardOpenOption.WRITE)) {
            file.force(true);
        }
    }

    private static void sync(Path directory) {
        try (FileChannel dir = FileChannel.open(directory, StandardOpenOption.READ)) {
            dir.force(true);
        } catch (IOException | UnsupportedOperationException ignored) {
            // Some filesystems disallow opening a directory as a channel.
        }
    }
}
