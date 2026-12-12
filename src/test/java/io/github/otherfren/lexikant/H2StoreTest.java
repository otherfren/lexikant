// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.otherfren.lexikant.H2Store.Candidate;
import io.github.otherfren.lexikant.H2Store.Entry;
import io.github.otherfren.lexikant.H2Store.FindingGroup;
import io.github.otherfren.lexikant.H2Store.FindingItem;
import io.github.otherfren.lexikant.H2Store.KeyUse;
import io.github.otherfren.lexikant.H2Store.Link;
import io.github.otherfren.lexikant.H2Store.Links;
import io.github.otherfren.lexikant.H2Store.Neighbor;
import io.github.otherfren.lexikant.H2Store.Neighbors;
import io.github.otherfren.lexikant.H2Store.PageView;
import io.github.otherfren.lexikant.H2Store.PredicateUse;
import io.github.otherfren.lexikant.H2Store.Props;
import io.github.otherfren.lexikant.H2Store.Resolved;
import io.github.otherfren.lexikant.Model.Graph;
import io.github.otherfren.lexikant.Model.Node;
import io.github.otherfren.lexikant.Model.Page;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class H2StoreTest {

    private static final Ontology ONTOLOGY = OntologyTest.fixture();

    @TempDir
    Path dataDir;

    private H2Store store;

    @BeforeEach
    void open() {
        store = H2Store.open(dataDir, ONTOLOGY);
        store.replace(FixtureWiki.graph());
    }

    @AfterEach
    void close() {
        store.close();
    }

    private static Graph graph(String... pathAndText) {
        List<Page> pages = new ArrayList<>();
        for (int i = 0; i < pathAndText.length; i += 2) {
            pages.add(PageParser.parse(pathAndText[i], pathAndText[i + 1]));
        }
        return GraphBuilder.build(pages, ONTOLOGY);
    }

    @Test
    void getReturnsTheWholeNode() {
        PageView p = store.get("begriffe/eigentum.md").orElseThrow();
        assertThat(p.stem()).isEqualTo("eigentum");
        assertThat(p.type()).isEqualTo("concept");
        assertThat(p.title()).isEqualTo("Eigentum");
        assertThat(p.summary()).isEqualTo("Das umfassende Herrschaftsrecht an einer Sache.");
        assertThat(p.lang()).isEqualTo("de");
        assertThat(p.aliases()).containsExactly("Property");
        assertThat(p.tags()).containsExactly("recht", "oekonomie");
        assertThat(p.props()).containsEntry("status", List.of("reviewed"))
                .containsEntry("tags", List.of("recht", "oekonomie"));
        assertThat(List.copyOf(p.props().keySet())).startsWith("type", "title", "aliases");
        String content = FixtureWiki.PAGES.get("begriffe/eigentum.md");
        assertThat(p.content()).isEqualTo(content);
        assertThat(p.bytes()).isEqualTo(content.getBytes(StandardCharsets.UTF_8).length);
        assertThat(store.get("nirgends.md")).isEmpty();
    }

    @Test
    void contentSurvivesReopen() {
        store.close();
        store = H2Store.open(dataDir, ONTOLOGY);
        assertThat(store.get("begriffe/norm.md")).isPresent();
        assertThat(store.stats().nodes()).isEqualTo(9);
    }

    @Test
    void replaceDropsTheOldContent() {
        store.replace(graph("a.md", "---\ntype: concept\ntitle: A\n---\nText."));
        assertThat(store.get("begriffe/eigentum.md")).isEmpty();
        assertThat(store.get("a.md")).isPresent();
        assertThat(store.stats().nodes()).isEqualTo(1);
        assertThat(store.stats().edges()).isZero();
        store.close();
        store = H2Store.open(dataDir, ONTOLOGY);
        assertThat(store.get("a.md")).isPresent();
        assertThat(store.stats().nodes()).isEqualTo(1);
    }

    @Test
    void failedReplaceKeepsTheOldContent() {
        Graph good = graph("a.md", "---\ntype: concept\ntitle: A\n---\n");
        Node n = good.nodes().get(0);
        Graph bad = new Graph(List.of(n, n), List.of(), List.of());
        assertThatThrownBy(() -> store.replace(bad)).isInstanceOf(H2Store.StoreException.class);
        assertThat(store.stats().nodes()).isEqualTo(9);
        assertThat(store.get("begriffe/eigentum.md")).isPresent();
        store.close();
        store = H2Store.open(dataDir, ONTOLOGY);
        assertThat(store.stats().nodes()).isEqualTo(9);
    }

    @Test
    void preparedGraphStaysInvisibleUntilActivated() {
        store.prepare(graph("a.md", "---\ntype: concept\ntitle: A\n---\nText."));
        assertThat(store.get("a.md")).isEmpty();
        assertThat(store.stats().nodes()).isEqualTo(9);
        store.activate();
        assertThat(store.get("a.md")).isPresent();
        assertThat(store.get("begriffe/norm.md")).isEmpty();
        store.close();
        store = H2Store.open(dataDir, ONTOLOGY);
        assertThat(store.get("a.md")).isPresent();
    }

    @Test
    void aReadCompletesWhileABuildIsInFlight() throws Exception {
        CountDownLatch inBuild = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        store.duringPrepare = () -> {
            inBuild.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> build = pool.submit(() -> store.prepare(graph("a.md", "---\ntype: concept\ntitle: A\n---\nText.")));
            assertThat(inBuild.await(10, TimeUnit.SECONDS)).isTrue();
            Future<Optional<PageView>> read = pool.submit(() -> store.get("begriffe/norm.md"));
            assertThat(read.get(10, TimeUnit.SECONDS)).isPresent();
            release.countDown();
            build.get(10, TimeUnit.SECONDS);
            store.activate();
            assertThat(store.get("a.md")).isPresent();
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void revertGoesBackToTheGenerationBeforeActivate() {
        store.prepare(graph("a.md", "---\ntype: concept\ntitle: A\n---\nText."));
        store.activate();
        store.revert();
        assertThat(store.get("a.md")).isEmpty();
        assertThat(store.stats().nodes()).isEqualTo(9);
        assertThatThrownBy(() -> store.revert()).isInstanceOf(IllegalStateException.class);
        store.close();
        store = H2Store.open(dataDir, ONTOLOGY);
        assertThat(store.stats().nodes()).isEqualTo(9);
        store.replace(graph("b.md", "---\ntype: concept\ntitle: B\n---\nText."));
        assertThat(store.get("b.md")).isPresent();
        assertThat(store.stats().nodes()).isEqualTo(1);
    }

    @Test
    void activateNeedsAPreparedGraph() {
        assertThatThrownBy(() -> store.activate()).isInstanceOf(IllegalStateException.class);
        assertThat(store.stats().nodes()).isEqualTo(9);
    }

    @Test
    void listStaysInsideAFolder() {
        assertThat(store.list("begriffe", null, 10).items()).extracting(Entry::path).containsExactly(
                "begriffe/besitz.md", "begriffe/eigentum.md", "begriffe/norm.md",
                "begriffe/privateigentum.md", "begriffe/recht.md");
        assertThat(store.list("begriffe/", null, 10).total()).isEqualTo(5);
        assertThat(store.list("begr", null, 10).total()).isZero();
        assertThat(store.list("", null, 100).total()).isEqualTo(9);
        H2Store.Listing page = store.list("begriffe", "begriffe/besitz.md", 2);
        assertThat(page.total()).isEqualTo(5);
        assertThat(page.items()).extracting(Entry::path).containsExactly("begriffe/eigentum.md", "begriffe/norm.md");
        Entry e = page.items().get(0);
        assertThat(e.title()).isEqualTo("Eigentum");
        assertThat(e.bytes()).isPositive();
    }

    @Test
    void listTreatsLikeWildcardsLiterally() {
        store.replace(graph("a_b/x.md", "---\ntitle: X\n---\n", "axb/y.md", "---\ntitle: Y\n---\n"));
        assertThat(store.list("a_b", null, 10).items()).extracting(Entry::path).containsExactly("a_b/x.md");
    }

    @Test
    void linksOutAndInWithTheOtherEnd() {
        Links out = store.links("begriffe/eigentum.md", "out", null, 0, 50);
        assertThat(out.items()).extracting(Link::path, Link::predicate, Link::direction).containsExactlyInAnyOrder(
                org.assertj.core.groups.Tuple.tuple("begriffe/recht.md", "is_a", "out"),
                org.assertj.core.groups.Tuple.tuple("themen/eigentumsordnung.md", "topic", "out"),
                org.assertj.core.groups.Tuple.tuple("begriffe/besitz.md", "contrasts_with", "out"));
        Link isA = out.items().stream().filter(l -> l.predicate().equals("is_a")).findFirst().orElseThrow();
        assertThat(isA.title()).isEqualTo("Recht");
        assertThat(isA.type()).isEqualTo("concept");
        assertThat(isA.header()).isTrue();
        assertThat(isA.section()).isEqualTo(-1);

        Links in = store.links("begriffe/eigentum.md", "in", null, 0, 50);
        assertThat(in.items()).extracting(Link::path, Link::predicate).containsExactlyInAnyOrder(
                org.assertj.core.groups.Tuple.tuple("begriffe/privateigentum.md", "is_a"),
                org.assertj.core.groups.Tuple.tuple("prinzipien/selbsteigentum.md", "presupposes"),
                org.assertj.core.groups.Tuple.tuple("themen/eigentumsordnung.md", "links_to"),
                org.assertj.core.groups.Tuple.tuple("begriffe/besitz.md", "contrasts_with"));
        assertThat(in.items()).extracting(Link::direction).containsOnly("in");
    }

    @Test
    void symmetricEdgeShowsFromBothEndsInBothDirections() {
        for (String dir : List.of("out", "in")) {
            assertThat(store.links("begriffe/besitz.md", dir, "contrasts_with", 0, 10).items())
                    .extracting(Link::path).containsExactly("begriffe/eigentum.md");
            assertThat(store.links("begriffe/eigentum.md", dir, "contrasts_with", 0, 10).items())
                    .extracting(Link::path).containsExactly("begriffe/besitz.md");
        }
        assertThat(store.links("begriffe/eigentum.md", "both", "contrasts_with", 0, 10).total()).isEqualTo(1);
    }

    @Test
    void linksFilterByPredicateCarryLocatorsAndPage() {
        Links src = store.links("begriffe/privateigentum.md", "out", "source", 0, 10);
        assertThat(src.items()).singleElement().satisfies(l -> {
            assertThat(l.path()).isEqualTo("werke/ethik-der-freiheit.md");
            assertThat(l.locator()).isEqualTo("S. 45");
            assertThat(l.section()).isZero();
            assertThat(l.header()).isFalse();
        });
        Links both = store.links("begriffe/eigentum.md", "both", null, 0, 50);
        assertThat(both.total()).isEqualTo(6);
        Links paged = store.links("begriffe/eigentum.md", "both", null, 2, 3);
        assertThat(paged.total()).isEqualTo(6);
        assertThat(paged.items()).hasSize(3).isEqualTo(both.items().subList(2, 5));
    }

    @Test
    void neighborsWalkOneOrTwoHops() {
        Neighbors one = store.neighbors("begriffe/privateigentum.md", "is_a", "out", 1, false);
        assertThat(one.items()).containsExactly(
                new Neighbor("begriffe/eigentum.md", "Eigentum", "concept", 1, "is_a", "out", List.of()));
        Neighbors two = store.neighbors("begriffe/privateigentum.md", "is_a", "out", 2, false);
        assertThat(two.items()).extracting(Neighbor::path, Neighbor::distance, Neighbor::via).containsExactly(
                org.assertj.core.groups.Tuple.tuple("begriffe/eigentum.md", 1, List.of()),
                org.assertj.core.groups.Tuple.tuple("begriffe/recht.md", 2, List.of("begriffe/eigentum.md")));
        assertThat(two.capped()).isFalse();
    }

    @Test
    void transitiveWalkReachesTheFixpoint() {
        Neighbors up = store.neighbors("begriffe/privateigentum.md", "is_a", "out", 1, true);
        assertThat(up.items()).extracting(Neighbor::path, Neighbor::distance, Neighbor::via).containsExactly(
                org.assertj.core.groups.Tuple.tuple("begriffe/eigentum.md", 1, List.of()),
                org.assertj.core.groups.Tuple.tuple("begriffe/recht.md", 2, List.of("begriffe/eigentum.md")),
                org.assertj.core.groups.Tuple.tuple("begriffe/norm.md", 3,
                        List.of("begriffe/eigentum.md", "begriffe/recht.md")));
        Neighbors down = store.neighbors("begriffe/norm.md", "is_a", "in", 1, true);
        assertThat(down.items()).extracting(Neighbor::path).containsExactly(
                "begriffe/recht.md", "begriffe/eigentum.md", "begriffe/privateigentum.md");
        assertThat(down.items()).extracting(Neighbor::direction).containsOnly("in");
        assertThatThrownBy(() -> store.neighbors("begriffe/norm.md", null, "in", 1, true))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void neighborsListEachPageOnceAtItsSmallestDistanceWithoutTheStart() {
        Neighbors n = store.neighbors("begriffe/privateigentum.md", null, "both", 2, false);
        assertThat(n.items()).extracting(Neighbor::path).doesNotHaveDuplicates()
                .doesNotContain("begriffe/privateigentum.md");
        assertThat(n.items()).filteredOn(x -> x.path().equals("themen/eigentumsordnung.md"))
                .singleElement().extracting(Neighbor::distance).isEqualTo(1);
        assertThat(n.items()).extracting(Neighbor::distance).isSorted();
        Neighbor sym = store.neighbors("begriffe/besitz.md", "contrasts_with", "in", 1, false).items().get(0);
        assertThat(sym.path()).isEqualTo("begriffe/eigentum.md");
        assertThat(sym.direction()).isEqualTo("in");
    }

    @Test
    void neighborsAreCappedAt500() {
        List<String> args = new ArrayList<>(List.of("hub.md", "---\ntitle: Hub\n---\n"));
        for (int i = 0; i < 510; i++) {
            args.add("p/" + i + ".md");
            args.add("---\ntitle: P" + i + "\n---\n[[Hub]]");
        }
        store.replace(graph(args.toArray(String[]::new)));
        Neighbors n = store.neighbors("hub.md", null, "in", 1, false);
        assertThat(n.items()).hasSize(500);
        assertThat(n.capped()).isTrue();
    }

    @Test
    void resolveFollowsTheLinkKeys() {
        assertThat(store.resolve("Eigentum")).isEqualTo(new Resolved("begriffe/eigentum.md",
                List.of(new Candidate("begriffe/eigentum.md", "Eigentum", "concept", "title"))));
        assertThat(store.resolve(" Private  property ").path()).isEqualTo("begriffe/privateigentum.md");
        assertThat(store.resolve("begriffe/norm").candidates()).extracting(Candidate::key).containsExactly("path");
        assertThat(store.resolve("rothbard").candidates()).extracting(Candidate::key).containsExactly("stem");
        assertThat(store.resolve("Niemand")).isEqualTo(new Resolved(null, List.of()));

        store.replace(graph(
                "personen/mises.md", "---\ntype: person\ntitle: Ludwig von Mises\naliases: [Mises]\n---\n",
                "schulen/mises.md", "---\ntype: concept\ntitle: Mises-Institut\naliases: [Mises]\n---\n"));
        Resolved r = store.resolve("Mises");
        assertThat(r.path()).isNull();
        assertThat(r.candidates()).containsExactly(
                new Candidate("personen/mises.md", "Ludwig von Mises", "person", "alias"),
                new Candidate("schulen/mises.md", "Mises-Institut", "concept", "alias"));
        assertThat(store.resolve("Mises", "held_by")).isEqualTo(new Resolved("personen/mises.md", r.candidates(), true));
        assertThat(store.resolve("Mises", "is_a")).isEqualTo(new Resolved(null, r.candidates(), false));
        assertThat(store.resolve("Mises", "undeclared")).isEqualTo(new Resolved(null, r.candidates(), false));
        assertThat(store.resolve("Ludwig von Mises", "held_by")).isEqualTo(new Resolved("personen/mises.md",
                List.of(new Candidate("personen/mises.md", "Ludwig von Mises", "person", "title")), false));
    }

    @Test
    void propsCountKeysAndPredicates() {
        Props p = store.props();
        KeyUse status = p.keys().stream().filter(k -> k.key().equals("status")).findFirst().orElseThrow();
        assertThat(status.pages()).isEqualTo(9);
        assertThat(status.distinct()).isEqualTo(3);
        assertThat(status.values()).isEqualTo(Map.of("draft", 7, "reviewed", 1, "stub", 1));
        assertThat(status.declared()).isTrue();
        assertThat(p.keys()).filteredOn(k -> k.key().equals("born")).singleElement()
                .extracting(KeyUse::declared).isEqualTo(true);
        assertThat(p.predicates()).contains(new PredicateUse("is_a", 3, true), new PredicateUse("contrasts_with", 1, true));
        assertThat(p.predicates()).extracting(PredicateUse::predicate).contains("links_to");

        List<String> args = new ArrayList<>();
        for (int i = 0; i < 51; i++) {
            args.add("p" + i + ".md");
            args.add("---\ntitle: P" + i + "\nmood: m" + i + "\n---\n[[derived_from::P0]]");
        }
        store.replace(graph(args.toArray(String[]::new)));
        KeyUse mood = store.props().keys().stream().filter(k -> k.key().equals("mood")).findFirst().orElseThrow();
        assertThat(mood).isEqualTo(new KeyUse("mood", 51, 51, null, false));
        assertThat(store.props().predicates()).contains(new PredicateUse("derived_from", 50, false));
    }

    @Test
    void findingsGroupByKindWithTotals() {
        store.replace(graph(
                "a.md", "---\ntitle: A\n---\n[[X]] [[Y]] [[Z]]",
                "b.md", "---\ntitle: B\n---\n[[A]]"));
        List<FindingGroup> all = store.findings(null, 2);
        FindingGroup dangling = all.stream().filter(g -> g.kind().equals("dangling_link")).findFirst().orElseThrow();
        assertThat(dangling.total()).isEqualTo(3);
        assertThat(dangling.items()).hasSize(2);
        assertThat(dangling.items().get(0)).isEqualTo(new FindingItem("a.md", "links_to -> X"));
        assertThat(store.findings("dangling_link", 1, 5)).containsExactly(new FindingGroup("dangling_link", 3,
                List.of(new FindingItem("a.md", "links_to -> Y"), new FindingItem("a.md", "links_to -> Z"))));
        assertThat(store.findings("orphan", 10)).containsExactly(
                new FindingGroup("orphan", 1, List.of(new FindingItem("b.md", ""))));
        assertThat(store.findings("nothing", 10)).isEmpty();
    }

    @Test
    void sourcesLinkingToRespectSymmetry() {
        assertThat(store.sourcesLinkingTo("begriffe/eigentum.md", null)).containsExactlyInAnyOrder(
                "begriffe/privateigentum.md", "prinzipien/selbsteigentum.md",
                "themen/eigentumsordnung.md", "begriffe/besitz.md");
        assertThat(store.sourcesLinkingTo("begriffe/besitz.md", "contrasts_with"))
                .containsExactly("begriffe/eigentum.md");
        assertThat(store.sourcesLinkingTo("begriffe/eigentum.md", "is_a"))
                .containsExactly("begriffe/privateigentum.md");
    }

    @Test
    void statsCountEverything() {
        H2Store.Stats s = store.stats();
        assertThat(s.nodes()).isEqualTo(9);
        assertThat(s.edges()).isEqualTo(FixtureWiki.graph().edges().size());
        assertThat(s.findings()).isEqualTo(FixtureWiki.graph().findings().size());
        assertThat(s.types()).isEqualTo(Map.of("topic", 1, "concept", 5, "principle", 1, "person", 1, "work", 1));
    }
}
