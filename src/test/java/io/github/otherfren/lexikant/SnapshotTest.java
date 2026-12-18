// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SnapshotTest {
    @TempDir Path temp;
    Path wiki;
    Path data;
    Ontology ontology = OntologyTest.fixture();

    @BeforeEach
    void setup() throws Exception {
        wiki = temp.resolve("wiki");
        data = temp.resolve("data");
        FixtureWiki.writeTo(wiki);
    }

    private Engine open() {
        return Engine.openSnapshots(wiki, ontology, data, "en");
    }

    private void compare(Engine engine) throws Exception {
        var graph = GraphBuilder.build(VaultReader.read(wiki), ontology);
        var edges = new ArrayList<Model.Edge>();
        var findings = new ArrayList<Model.Finding>();
        var store = engine.read(Engine.Stores::store);
        try (var db = new SnapshotGraph(wiki, ontology, store)) {
            db.export(edges::add, findings::add);
        }
        assertThat(edges).containsExactlyInAnyOrderElementsOf(graph.edges());
        assertThat(findings).containsExactlyInAnyOrderElementsOf(graph.findings());
        assertThat(store.stats().nodes()).isEqualTo(graph.nodes().size());
        for (var n : graph.nodes()) {
            var page = store.get(n.path()).orElseThrow();
            assertThat(page.content()).isEqualTo(n.content());
            assertThat(page.props()).isEqualTo(n.props());
        }
    }

    private String revision(Engine engine) {
        Map<String, Object> status = new java.util.HashMap<>();
        engine.freshness(status);
        return (String) status.get("revision");
    }

    @Test
    void stagedAndIncrementalMatchReference() throws Exception {
        String revision;
        try (Engine engine = open()) {
            assertThat(engine.rebuild()).as(() -> engine.status().error()).isTrue();
            compare(engine);
            String base = revision(engine);
            int i = 1;
            for (String change : new String[]{"source.md", "alias.md", "other.md", "alias.md", "other.md"}) {
                Path file = wiki.resolve(change);
                if (Files.exists(file)) Files.delete(file);
                else Files.writeString(file, change.equals("source.md") ? "[[New alias]]" :
                        "---\ntitle: New\ntype: concept\naliases: [New alias]\n---\nuniquephrase");
                assertThat(engine.change(Set.of(change))).as(() -> engine.status().error()).isTrue();
                compare(engine);
                assertThat(revision(engine)).isEqualTo(base.replace("/1", "/" + ++i));
            }
            revision = revision(engine);
        }
        Files.writeString(wiki.resolve("offline.md"), "offlinetext");
        try (Engine engine = open()) {
            assertThat(revision(engine)).isEqualTo(revision);
            assertThat(engine.read(s -> s.store().get("offline.md").isPresent()).booleanValue()).isFalse();
            assertThat(engine.rebuild()).isTrue();
            compare(engine);
        }
    }

    @Test
    void interruptedCommitRecoversMatchingPair() throws Exception {
        for (String point : new String[]{"beforeLucene", "afterLucene", "afterSql"}) {
            try (Engine engine = open()) {
                assertThat(engine.rebuild()).isTrue();
                Files.writeString(wiki.resolve(point + ".md"), point + "keyword");
                engine.checkpoint = stage -> { if (stage.equals(point)) throw new IllegalStateException(point); };
                assertThat(engine.change(Set.of(point + ".md"))).isFalse();
            }
            try (Engine engine = open()) {
                boolean committed = point.equals("afterSql");
                boolean hasPage = engine.read(s -> s.store().get(point + ".md").isPresent());
                boolean hasHit = engine.read(s -> !s.index().search(point + "keyword", null, 0, 10).hits().isEmpty());
                assertThat(hasPage).isEqualTo(committed);
                assertThat(hasHit).isEqualTo(committed);
                assertThat(engine.rebuild()).isTrue();
                compare(engine);
            }
        }
    }

    @Test
    void germanDictionaryCrossingRebuildsAndMissingRootPreservesState() throws Exception {
        try (Engine engine = Engine.openSnapshots(wiki, ontology, data, "de")) {
            assertThat(engine.rebuild()).isTrue();
            String old = revision(engine);
            Files.writeString(wiki.resolve("word.md"), "Mondlicht Mondlicht Mondlicht");
            assertThat(engine.change(Set.of("word.md"))).isTrue();
            assertThat(revision(engine)).doesNotStartWith(old.split("/")[0]);
            compare(engine);
            Files.move(wiki, temp.resolve("gone"));
            assertThat(engine.rebuild()).isFalse();
            assertThat(engine.status().pages()).isPositive();
            assertThatThrownBy(() -> Engine.open(wiki, ontology, data, "de")).isInstanceOf(Engine.Locked.class);
        }
    }

    @Test
    void continuationBindsRevisionAndFilters() throws Exception {
        for (int i = 0; i < 12; i++)
            Files.writeString(wiki.resolve("example" + i + ".md"), "## A\nkeyword\n## B\nkeyword\n## C\nkeyword\n");
        try (Engine engine = open()) {
            assertThat(engine.rebuild()).as(() -> engine.status().error()).isTrue();
            Tools tools = new Tools(engine);
            var pages = scan(tools, "wiki_search", "query", "keyword", "hits");
            assertThat(pages).hasSize(24).doesNotHaveDuplicates();
            var token = tools.search(Map.of("query", "keyword", "continuation", "start")).get("next_continuation");
            assertThatThrownBy(() -> tools.search(Map.of("query", "other", "continuation", token)))
                    .hasMessageContaining("filters changed");
            String path = "begriffe/eigentum.md";
            assertThat(scan(tools, "wiki_links", "path", path, "edges"))
                    .isEqualTo(tools.links(Map.of("path", path)).get("edges"));
            Files.delete(wiki.resolve("example1.md"));
            assertThat(engine.change(Set.of("example1.md"))).isTrue();
            assertThatThrownBy(() -> tools.search(Map.of("query", "keyword", "continuation", token)))
                    .hasMessageContaining("stale");
        }
    }

    private ArrayList<Object> scan(Tools tools, String tool, String filter, String value, String items) {
        String token = "start";
        var results = new ArrayList<Object>();
        while (token != null) {
            var response = tools.call(tool, Map.of(filter, value, "limit", 1, "continuation", token));
            results.addAll((java.util.List<?>) response.get(items));
            token = (String) response.get("next_continuation");
            assertThat(results.size()).isLessThan(30);
        }
        return results;
    }

    @Test
    void symmetricEdgeSurvivesRemovalOfEitherAssertion() throws Exception {
        Files.writeString(wiki.resolve("a.md"), "---\ntitle: Left\ncontrasts_with: '[[Right]]'\n---\n");
        Files.writeString(wiki.resolve("b.md"), "---\ntitle: Right\ncontrasts_with: '[[Left]]'\n---\n");
        try (Engine engine = open()) {
            assertThat(engine.rebuild()).isTrue();
            compare(engine);
            for (String file : new String[]{"a.md", "b.md"}) {
                Files.writeString(wiki.resolve(file), "---\ntitle: " + (file.equals("a.md") ? "Left" : "Right") + "\n---\n");
                assertThat(engine.change(Set.of(file))).isTrue();
                compare(engine);
            }
        }
    }

    @Test
    void interruptedPassResumesAndReplaysEditsBeforePublication() throws Exception {
        try (Engine engine = open()) {
            engine.checkpoint = stage -> {
                if (stage.equals("resolve")) throw new IllegalStateException("stop after parse");
            };
            assertThat(engine.rebuild()).isFalse();
            assertThat(data.resolve("CURRENT")).doesNotExist();
        }
        try (Engine engine = open()) {
            engine.checkpoint = stage -> {
                if (stage.equals("resolve")) throw new AssertionError("parse repeated");
                if (stage.equals("beforeReplay")) {
                    try {
                        Files.writeString(wiki.resolve("late.md"), "---\nyear:\n---\nlatepage");
                    } catch (java.io.IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                }
            };
            assertThat(engine.rebuild()).as(() -> engine.status().error()).isTrue();
            assertThat(engine.status().pages()).isEqualTo(FixtureWiki.PAGES.size() + 1);
            assertThat(revision(engine)).endsWith("/2");
            compare(engine);
        }
    }

    @Test
    void healthContinuationAndCountDeltasMatchCleanBuild() throws Exception {
        for (int i = 0; i < 6; i++)
            Files.writeString(wiki.resolve("missing" + i + ".md"), "[[Bad" + i + "]] [[Unknown]]");
        try (Engine engine = open()) {
            assertThat(engine.rebuild()).isTrue();
            Tools tools = new Tools(engine);
            assertThat(scan(tools, "wiki_health", "kind", "dangling_link", "dangling")).hasSize(7);
            assertThat(scan(tools, "wiki_health", "kind", "orphan", "orphans")).hasSize(6);
            Files.delete(wiki.resolve("missing0.md"));
            assertThat(engine.change(Set.of("missing0.md"))).isTrue();
            assertThat(scan(tools, "wiki_health", "kind", "dangling_link", "dangling")).hasSize(6);
            assertThat(scan(tools, "wiki_health", "kind", "orphan", "orphans")).hasSize(5);
            compare(engine);
        }
    }

    @Test
    void corruptManifestCannotDeleteLastBuildOrUnrelatedFiles() throws Exception {
        try (Engine engine = open()) {
            assertThat(engine.rebuild()).isTrue();
        }
        String id = Files.readString(data.resolve("CURRENT"));
        Path original = data.resolve("builds").resolve(id);
        Files.writeString(original.resolve("manifest.json"), "invalid");
        Files.writeString(data.resolve("keep.txt"), "preserve");
        try (Engine engine = open()) {
            assertThatThrownBy(() -> engine.read(s -> 1)).isInstanceOf(Engine.Building.class);
            assertThat(engine.rebuild()).isTrue();
            assertThat(Files.readString(data.resolve("CURRENT"))).isNotEqualTo(id);
            assertThat(original.resolve("graph.mv.db")).exists();
            assertThat(Files.readString(data.resolve("keep.txt"))).isEqualTo("preserve");
        }
    }

    @Test
    void deterministicEditsKeepAllCountsAndProperties() throws Exception {
        var random = new java.util.Random(481);
        try (Engine engine = open()) {
            assertThat(engine.rebuild()).isTrue();
            for (int step = 0; step < 32; step++) {
                Set<String> batch = new java.util.HashSet<>();
                for (int i = 0; i < 1 + step % 3; i++) {
                    int number = random.nextInt(8);
                    String path = "test" + number + ".md";
                    batch.add(path);
                    if (random.nextInt(4) == 0) {
                        Files.deleteIfExists(wiki.resolve(path));
                    } else {
                        String body = "---\ntype: " + (random.nextBoolean() ? "person" : "concept")
                                + "\ntitle: Entity " + random.nextInt(5) + "\naliases: [Alias " + number + ", Common]"
                                + "\nsummary:\n---\n[[Alias " + random.nextInt(8)
                                + "]] [[Common]] [[Entity " + random.nextInt(5) + "]] [[test3]]";
                        Files.writeString(wiki.resolve(path), body);
                    }
                }
                assertThat(engine.change(batch)).as("edit %s", step).isTrue();
                compare(engine);
                var store = engine.read(Engine.Stores::store);
                try (var db = new SnapshotGraph(wiki, ontology, store)) {
                    var metrics = db.summary();
                    assertThat(metrics.findings()).isEqualTo(metrics.counts().values().stream().mapToInt(i -> i).sum());
                    assertThat(metrics.findings()).isEqualTo(engine.status().findings());
                }
            }
        }
    }

    @Test
    void caseSensitiveAliasesAndPagedTypeNarrowing() throws Exception {
        Files.writeString(wiki.resolve("a.md"), "---\ntype: concept\naliases: [CO, Shared]\n---\n");
        Files.writeString(wiki.resolve("b.md"), "---\ntype: person\naliases: [Co, Shared]\n---\n");
        try (Engine engine = open()) {
            assertThat(engine.rebuild()).isTrue();
            Tools tools = new Tools(engine);
            assertThat(tools.resolve(Map.of("name", "CO"))).containsEntry("exact", "a.md");
            assertThat(tools.resolve(Map.of("name", "Co"))).containsEntry("exact", "b.md");
            var first = tools.resolve(Map.of("name", "Shared", "limit", 1, "predicate", "held_by"));
            assertThat(first).containsEntry("exact", "b.md").containsEntry("candidates_total", 2)
                    .containsEntry("next_cursor", "a.md");
            assertThat(tools.resolve(Map.of("name", "Shared", "cursor", "a.md", "predicate", "held_by")))
                    .containsEntry("next_cursor", null).containsEntry("narrowed", true);
        }
    }

    @Test
    void priorBuildRecoversWhenNewDictionaryIsLost() throws Exception {
        String first;
        try (Engine engine = Engine.openSnapshots(wiki, ontology, data, "de")) {
            assertThat(engine.rebuild()).isTrue();
            first = engine.revision();
            Files.writeString(wiki.resolve("new.md"), "Mondlicht Mondlicht Mondlicht");
            assertThat(engine.change(Set.of("new.md"))).isTrue();
        }
        Path active = data.resolve("builds").resolve(Files.readString(data.resolve("CURRENT")));
        Files.delete(active.resolve("compounds.bin"));
        try (Engine engine = Engine.openSnapshots(wiki, ontology, data, "de")) {
            assertThat(engine.revision()).isEqualTo(first);
            assertThat(engine.rebuild()).isTrue();
            compare(engine);
        }
    }

    @Test
    void unrelatedEventAfterFailedBatchRechecksTheMissedPage() throws Exception {
        try (Engine engine = open()) {
            assertThat(engine.rebuild()).isTrue();
            String old = revision(engine);
            Path file = wiki.resolve("missed.md");
            Files.write(file, new byte[(8 << 20) + 1]);
            assertThat(engine.change(Set.of("missed.md"))).isFalse();
            assertThat(revision(engine)).isEqualTo(old);
            assertThat(engine.status().error()).contains("missed.md");
            Files.writeString(file, "Recovered");
            Files.writeString(wiki.resolve("other.md"), "Another edit");
            assertThat(engine.change(Set.of("other.md"))).isTrue();
            assertThat(engine.status().error()).isNull();
            compare(engine);
        }
    }

    @Test
    void startupMetadataCheckIsFollowedByFullDigestVerification() throws Exception {
        Path first = Files.writeString(wiki.resolve("fast.md"), "old");
        Path second = Files.writeString(wiki.resolve("hidden.md"), "old");
        var timestamp = Files.getLastModifiedTime(second);
        try (Engine engine = open()) {
            assertThat(engine.rebuild()).isTrue();
        }
        Files.writeString(first, "added sections\n## One\ncontent\n## Two\nend");
        Files.writeString(second, "new");
        Files.setLastModifiedTime(second, timestamp);
        try (Engine engine = open()) {
            var checked = new java.util.concurrent.atomic.AtomicBoolean();
            engine.checkpoint = stage -> {
                if (stage.equals("metadataChecked")) {
                    checked.set(true);
                    var store = engine.read(Engine.Stores::store);
                    assertThat(store.get("fast.md").orElseThrow().content()).contains("## Two");
                    assertThat(store.get("hidden.md").orElseThrow().content()).isEqualTo("old");
                }
            };
            assertThat(engine.rebuild()).as(() -> engine.status().error()).isTrue();
            assertThat(checked).isTrue();
            compare(engine);
        }
    }

    @Test
    void emptyReplacementMountCannotSupersedeTheOriginalWiki() throws Exception {
        String revision;
        try (Engine engine = open()) {
            assertThat(engine.rebuild()).isTrue();
            revision = engine.revision();
            assertThatThrownBy(this::open).isInstanceOf(Engine.Locked.class);
        }
        Path unmounted = Files.move(wiki, temp.resolve("unmounted"));
        Files.createDirectory(wiki);
        try (Engine engine = open()) {
            assertThat(engine.rebuild()).isFalse();
            assertThat(engine.status().error()).contains("source mount");
        }
        Files.delete(wiki);
        Files.move(unmounted, wiki);
        try (Engine engine = open()) {
            assertThat(engine.revision()).isEqualTo(revision);
            compare(engine);
        }
    }

    @Test
    void overflowCoalescesToOneSweepAndTracksInFlightAge() throws Exception {
        var started = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var swept = new java.util.concurrent.CountDownLatch(1);
        try (var queue = new ChangeQueue(batch -> {
            if (batch == null) swept.countDown();
            else {
                started.countDown();
                try {
                    release.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        })) {
            queue.offer(Set.of("one.md"));
            assertThat(started.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var oldest = queue.oldest();
            assertThat(oldest).isNotNull();
            queue.offer(java.util.stream.IntStream.rangeClosed(0, 10000).mapToObj(i -> i + ".md")
                    .collect(java.util.stream.Collectors.toSet()));
            queue.offer(Set.of("last.md"));
            assertThat(queue.pending(0)).isEqualTo(2);
            assertThat(queue.oldest()).isEqualTo(oldest);
            release.countDown();
            assertThat(swept.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        } finally {
            release.countDown();
        }
    }

    @Test
    void damagedSearchCommitIsKeptForInspection() throws Exception {
        try (Engine engine = open()) {
            assertThat(engine.rebuild()).isTrue();
        }
        Path dir = data.resolve("builds").resolve(Files.readString(data.resolve("CURRENT"))).resolve("index");
        Path commit;
        try (var files = Files.list(dir)) {
            commit = files.filter(p -> p.getFileName().toString().startsWith("segments_")).findFirst().orElseThrow();
        }
        Files.writeString(commit, "corrupt");
        try (Engine engine = open()) {
            assertThat(engine.revision()).isNull();
            assertThat(engine.rebuild()).isTrue();
            compare(engine);
            assertThat(Files.readString(commit)).isEqualTo("corrupt");
        }
    }

    @Test
    void editedSearchAndRelationFiltersMatchFreshBuilds() throws Exception {
        Path article = wiki.resolve("article.md");
        Files.writeString(wiki.resolve("city.md"), "---\ntype: concept\ntitle: 東京\naliases: [City]\n---\n");
        try (Engine engine = open()) {
            assertThat(engine.rebuild()).isTrue();
            int step = 0;
            for (String body : java.util.List.of("## Start\nuniquephrase [[City]]", "## Part\nreplacement",
                    "## Final\nuniquephrase [[東京]]")) {
                Files.writeString(article, "---\ntype: concept\ntitle: Article\n---\n" + body);
                assertThat(engine.change(Set.of("article.md"))).isTrue();
                try (Engine fresh = Engine.open(wiki, ontology, temp.resolve("clean" + step++), "en")) {
                    assertThat(fresh.rebuild()).isTrue();
                    var actual = new Tools(engine);
                    var reference = new Tools(fresh);
                    for (Map<String, Object> args : java.util.List.<Map<String, Object>>of(
                            Map.of("query", "uniquephrase", "type", "concept"),
                            Map.of("query", "replacement"),
                            Map.of("relation", Map.of("target", "city.md")),
                            Map.of("query", "uniquephrase", "relation", Map.of("target", "city.md")))) {
                        assertThat(actual.search(args).get("hits")).usingRecursiveComparison()
                                .ignoringFieldsMatchingRegexes(".*score").isEqualTo(reference.search(args).get("hits"));
                    }
                }
            }
        }
    }

    @Test
    void lowSpaceAndFailedWritesKeepServingPriorBuild() throws Exception {
        try (Engine engine = Engine.openSnapshots(wiki, ontology, data, "de")) {
            assertThat(engine.rebuild()).isTrue();
            String old = engine.revision();
            var volume = Files.getFileStore(data);
            assertThatThrownBy(() -> PublishedBuild.checkSpace(volume, volume.getTotalSpace()))
                    .isInstanceOf(java.io.IOException.class).hasMessageContaining("Insufficient space");
            Path page = Files.writeString(wiki.resolve("new.md"), "Mondlicht Mondlicht Mondlicht");
            engine.checkpoint = event -> {
                if (event.equals("beforePointer")) throw new java.io.UncheckedIOException(
                        new java.io.IOException("No space left on device"));
            };
            assertThat(engine.change(Set.of("new.md"))).isFalse();
            assertThat(engine.status().error()).contains("No space");
            assertThat(engine.revision()).isEqualTo(old);
            assertThat(engine.read(s -> s.store().get("new.md").isEmpty()).booleanValue()).isTrue();
            assertThat(Files.readString(page)).isEqualTo("Mondlicht Mondlicht Mondlicht");
        }
    }
}
