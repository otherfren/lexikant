// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ToolsTest {

    @TempDir
    Path tmp;

    private Path wiki;
    private Engine engine;
    private Tools tools;

    @BeforeEach
    void setUp() throws IOException {
        wiki = tmp.resolve("wiki");
        FixtureWiki.writeTo(wiki);
        engine = Engine.open(wiki, OntologyTest.fixture(), tmp.resolve("data"), null);
        tools = new Tools(engine);
        engine.rebuild();
    }

    @AfterEach
    void tearDown() {
        engine.close();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> reply, String key) {
        return (List<Map<String, Object>>) reply.get(key);
    }

    private static List<Object> column(List<Map<String, Object>> rows, String key) {
        return rows.stream().map(r -> r.get(key)).toList();
    }

    @Test
    void everyToolIsDefinedWithASchemaAndADescription() {
        assertThat(tools.defs()).extracting(Tools.Def::name).containsExactlyInAnyOrder("wiki_search", "wiki_get",
                "wiki_list", "wiki_links", "wiki_neighbors", "wiki_resolve", "wiki_props", "wiki_health");
        for (Tools.Def d : tools.defs()) {
            assertThat(d.description()).isNotBlank().hasSizeLessThan(800);
            assertThat(d.schema()).containsEntry("type", "object").containsKey("properties");
        }
        assertThat(tools.defs()).filteredOn(d -> d.name().equals("wiki_search")).singleElement()
                .satisfies(d -> assertThat(d.description()).contains("Lucene").contains("language"));
    }

    @Test
    void searchFindsSectionsWithFiltersAndPages() {
        Map<String, Object> r = tools.call("wiki_search", Map.of("query", "Aneignung"));
        assertThat(r).containsEntry("reply", "wiki_search").containsEntry("index_building", false);
        assertThat(items(r, "hits")).singleElement().satisfies(h -> {
            assertThat(h).containsEntry("path", "begriffe/eigentum.md").containsEntry("title", "Eigentum")
                    .containsEntry("type", "concept").containsEntry("heading", "Erwerb");
            assertThat((String) h.get("snippet")).contains("Aneignung");
            assertThat(((Number) h.get("score")).doubleValue()).isPositive();
        });
        assertThat(r.get("next_cursor")).isNull();

        Map<String, Object> filtered = tools.call("wiki_search", Map.of("query", "Eigentum", "type", "principle"));
        assertThat(column(items(filtered, "hits"), "path")).containsOnly("prinzipien/selbsteigentum.md");
        Map<String, Object> byProps = tools.call("wiki_search", Map.of("props", Map.of("status", "stub")));
        assertThat(column(items(byProps, "hits"), "path")).containsOnly("personen/rothbard.md");
        Map<String, Object> byYear = tools.call("wiki_search", Map.of("props", Map.of("year", 1982)));
        assertThat(column(items(byYear, "hits"), "path")).containsOnly("werke/ethik-der-freiheit.md");
        Map<String, Object> byTag = tools.call("wiki_search", Map.of("tags", List.of("oekonomie"), "folder", "begriffe"));
        assertThat(column(items(byTag, "hits"), "path")).containsOnly("begriffe/eigentum.md", "begriffe/privateigentum.md");

        Map<String, Object> rel = tools.call("wiki_search",
                Map.of("query", "Eigentum", "relation", Map.of("target", "Die Ethik der Freiheit", "predicate", "source")));
        assertThat(column(items(rel, "hits"), "path")).containsOnly("begriffe/privateigentum.md", "prinzipien/selbsteigentum.md");

        Map<String, Object> first = tools.call("wiki_search", Map.of("query", "Eigentum", "limit", 2));
        assertThat(items(first, "hits")).hasSize(2);
        assertThat(first.get("next_cursor")).isEqualTo(2);
        Map<String, Object> second = tools.call("wiki_search", Map.of("query", "Eigentum", "limit", 2, "cursor", 2));
        assertThat(column(items(second, "hits"), "path")).doesNotContainAnyElementsOf(column(items(first, "hits"), "path"));

        assertThat(items(tools.call("wiki_search", Map.of()), "hits")).isEmpty();
    }

    @Test
    void searchRefusesBadArguments() {
        assertThatThrownBy(() -> tools.call("wiki_search", Map.of("query", "x", "limit", "viele")))
                .isInstanceOf(Tools.Failure.class).hasMessage("limit: expected an integer");
        assertThatThrownBy(() -> tools.call("wiki_search", Map.of("tags", "recht")))
                .isInstanceOf(Tools.Failure.class).hasMessageContaining("tags");
        assertThatThrownBy(() -> tools.call("wiki_search", Map.of("relation", Map.of("predicate", "source"))))
                .isInstanceOf(Tools.Failure.class).hasMessageContaining("relation.target");
        assertThatThrownBy(() -> tools.call("wiki_search", Map.of("relation", Map.of("target", "Nirgendwo"))))
                .isInstanceOf(Tools.Failure.class).hasMessageContaining("Nirgendwo");
    }

    @Test
    void searchRefusesQueriesThatAreTooLongOrTooBroad() {
        assertThatThrownBy(() -> tools.call("wiki_search", Map.of("query", "x".repeat(Tools.MAX_QUERY + 1))))
                .isInstanceOf(Tools.Failure.class).hasMessage("query: at most " + Tools.MAX_QUERY + " characters");
        String many = String.join(" ", java.util.stream.IntStream.range(0, 300).mapToObj(i -> "w" + i).toList());
        assertThatThrownBy(() -> tools.call("wiki_search", Map.of("query", many)))
                .isInstanceOf(Tools.Failure.class).hasMessage("query: too many terms");
        assertThat(items(tools.call("wiki_search", Map.of("query", "Eigentum", "cursor", Integer.MAX_VALUE)), "hits")).isEmpty();
        assertThat(items(tools.call("wiki_search", Map.of("query", "*:*")), "hits")).isNotEmpty();
    }

    @Test
    void pathsAreOnlyLookedUpInTheStore() {
        for (String path : List.of("../wiki/begriffe/recht.md", "/etc/passwd", "begriffe/../begriffe/recht.md", "%", "")) {
            assertThatThrownBy(() -> tools.call("wiki_get", Map.of("path", path))).isInstanceOf(Tools.Failure.class);
            assertThatThrownBy(() -> tools.call("wiki_links", Map.of("path", path))).isInstanceOf(Tools.Failure.class);
        }
        for (String prefix : List.of("..", "../wiki/begriffe", "%", "_egriffe", "begriffe/..")) {
            assertThat(tools.call("wiki_list", Map.of("prefix", prefix))).containsEntry("total", 0);
        }
        assertThatThrownBy(() -> tools.call("wiki_get", Map.of("path", 42)))
                .isInstanceOf(Tools.Failure.class).hasMessage("path: expected a string");
        assertThatThrownBy(() -> tools.call("wiki_neighbors", Map.of("path", "begriffe/recht.md", "transitive", "ja")))
                .isInstanceOf(Tools.Failure.class).hasMessage("transitive: expected true or false");
        assertThatThrownBy(() -> tools.call("wiki_health", Map.of("limit", 1.5)))
                .isInstanceOf(Tools.Failure.class).hasMessage("limit: expected an integer");
    }

    @Test
    void getReturnsThePageInFull() {
        Map<String, Object> r = tools.call("wiki_get", Map.of("path", "begriffe/recht.md"));
        assertThat(r).containsEntry("reply", "wiki_document").containsEntry("path", "begriffe/recht.md")
                .containsEntry("content", FixtureWiki.PAGES.get("begriffe/recht.md"));
        @SuppressWarnings("unchecked")
        Map<String, Object> props = (Map<String, Object>) r.get("props");
        assertThat(props).containsEntry("title", "Recht").containsEntry("is_a", "[[Norm]]")
                .containsEntry("aliases", List.of("Right", "Law"));
        assertThat(r).containsEntry("links_out", 2).containsEntry("links_in", 1);

        assertThatThrownBy(() -> tools.call("wiki_get", Map.of("path", "begriffe/fehlt.md")))
                .isInstanceOf(Tools.Failure.class).hasMessage("unknown path: begriffe/fehlt.md");
        assertThatThrownBy(() -> tools.call("wiki_get", Map.of()))
                .isInstanceOf(Tools.Failure.class).hasMessage("path: required");
    }

    @Test
    void listPagesThroughAFolder() {
        Map<String, Object> r = tools.call("wiki_list", Map.of("prefix", "begriffe", "limit", 2));
        assertThat(r).containsEntry("reply", "wiki_list").containsEntry("total", 5)
                .containsEntry("next_cursor", "begriffe/eigentum.md");
        assertThat(column(items(r, "docs"), "path")).containsExactly("begriffe/besitz.md", "begriffe/eigentum.md");
        assertThat(items(r, "docs").get(0)).containsEntry("title", "Besitz").containsKey("bytes");

        Map<String, Object> last = tools.call("wiki_list", Map.of("prefix", "begriffe", "cursor", "begriffe/norm.md"));
        assertThat(column(items(last, "docs"), "path")).containsExactly("begriffe/privateigentum.md", "begriffe/recht.md");
        assertThat(last.get("next_cursor")).isNull();
        assertThat(tools.call("wiki_list", Map.of())).containsEntry("total", 9);
    }

    @Test
    void linksCarryHeaderLocatorAndPages() {
        Map<String, Object> r = tools.call("wiki_links",
                Map.of("path", "begriffe/privateigentum.md", "direction", "out", "predicate", "source"));
        assertThat(r).containsEntry("reply", "wiki_links").containsEntry("total", 1);
        assertThat(items(r, "edges")).singleElement().satisfies(e -> assertThat(e)
                .containsEntry("path", "werke/ethik-der-freiheit.md").containsEntry("predicate", "source")
                .containsEntry("direction", "out").containsEntry("header", false).containsEntry("locator", "S. 45")
                .containsEntry("section", 0).containsEntry("title", "Die Ethik der Freiheit"));

        Map<String, Object> paged = tools.call("wiki_links", Map.of("path", "begriffe/eigentum.md", "limit", 4));
        assertThat(paged).containsEntry("total", 6).containsEntry("next_cursor", 4);
        Map<String, Object> rest = tools.call("wiki_links", Map.of("path", "begriffe/eigentum.md", "cursor", 4));
        assertThat(items(rest, "edges")).hasSize(2);
        assertThat(rest.get("next_cursor")).isNull();

        assertThatThrownBy(() -> tools.call("wiki_links", Map.of("path", "fehlt.md")))
                .isInstanceOf(Tools.Failure.class).hasMessage("unknown path: fehlt.md");
        assertThatThrownBy(() -> tools.call("wiki_links", Map.of("path", "begriffe/eigentum.md", "direction", "up")))
                .isInstanceOf(Tools.Failure.class).hasMessage("direction: out, in or both");
    }

    @Test
    void neighborsSayHowEachPageWasReached() {
        Map<String, Object> r = tools.call("wiki_neighbors",
                Map.of("path", "begriffe/privateigentum.md", "predicate", "is_a", "direction", "out", "depth", 2));
        assertThat(r).containsEntry("reply", "wiki_neighbors").containsEntry("capped", false);
        assertThat(items(r, "docs")).extracting(d -> d.get("path"), d -> d.get("distance"), d -> d.get("via"))
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("begriffe/eigentum.md", 1, List.of()),
                        org.assertj.core.groups.Tuple.tuple("begriffe/recht.md", 2, List.of("begriffe/eigentum.md")));
        assertThat(items(r, "docs").get(0)).containsEntry("predicate", "is_a").containsEntry("direction", "out");

        Map<String, Object> closure = tools.call("wiki_neighbors",
                Map.of("path", "begriffe/privateigentum.md", "predicate", "is_a", "direction", "out", "transitive", true));
        assertThat(column(items(closure, "docs"), "path"))
                .containsExactly("begriffe/eigentum.md", "begriffe/recht.md", "begriffe/norm.md");

        Map<String, Object> limited = tools.call("wiki_neighbors", Map.of("path", "begriffe/eigentum.md", "limit", 1));
        assertThat(items(limited, "docs")).hasSize(1);
        assertThat(limited).containsEntry("capped", true);

        assertThatThrownBy(() -> tools.call("wiki_neighbors", Map.of("path", "begriffe/eigentum.md", "transitive", true)))
                .isInstanceOf(Tools.Failure.class).hasMessageContaining("predicate");
        assertThatThrownBy(() -> tools.call("wiki_neighbors", Map.of("path", "begriffe/eigentum.md", "depth", 3)))
                .isInstanceOf(Tools.Failure.class).hasMessage("depth: 1 or 2");
    }

    @Test
    void resolveNamesTheBindingAndTheCandidates() {
        Map<String, Object> r = tools.call("wiki_resolve", Map.of("name", "Property"));
        assertThat(r).containsEntry("reply", "wiki_resolve").containsEntry("name", "Property")
                .containsEntry("exact", "begriffe/eigentum.md");
        assertThat(items(r, "candidates")).singleElement().satisfies(c -> assertThat(c)
                .containsEntry("path", "begriffe/eigentum.md").containsEntry("via", "alias"));

        Map<String, Object> none = tools.call("wiki_resolve", Map.of("name", "Nirgendwo"));
        assertThat(none.get("exact")).isNull();
        assertThat(items(none, "candidates")).isEmpty();
    }

    @Test
    void resolveUnderAPredicateNarrowsLikeTheGraphAndSaysSo() throws IOException {
        Files.writeString(wiki.resolve("begriffe/rothbard-institut.md"),
                "---\ntype: concept\ntitle: Rothbard-Institut\naliases: [Rothbard]\n---\n");
        engine.rebuild();

        Map<String, Object> plain = tools.call("wiki_resolve", Map.of("name", "Rothbard"));
        assertThat(plain.get("exact")).isNull();
        assertThat(items(plain, "candidates")).hasSize(2);
        assertThat(plain).doesNotContainKeys("predicate", "narrowed");

        Map<String, Object> typed = tools.call("wiki_resolve", Map.of("name", "Rothbard", "predicate", "held_by"));
        assertThat(typed).containsEntry("exact", "personen/rothbard.md").containsEntry("predicate", "held_by")
                .containsEntry("narrowed", true);
        assertThat(items(typed, "candidates")).hasSize(2);

        assertThat(tools.call("wiki_resolve", Map.of("name", "Property", "predicate", "held_by")))
                .containsEntry("exact", "begriffe/eigentum.md").containsEntry("narrowed", false);
        assertThat(tools.call("wiki_resolve", Map.of("name", "Rothbard", "predicate", "is_a")))
                .containsEntry("exact", null).containsEntry("narrowed", false);
    }

    @Test
    void propsListKeysAndPredicatesInUse() {
        Map<String, Object> r = tools.call("wiki_props", Map.of());
        assertThat(r).containsEntry("reply", "wiki_props");
        Map<String, Object> status = items(r, "keys").stream().filter(k -> k.get("key").equals("status")).findFirst().orElseThrow();
        assertThat(status).containsEntry("pages", 9).containsEntry("distinct", 3).containsEntry("declared", true);
        assertThat(items(status, "values")).contains(Map.of("value", "draft", "count", 7));
        assertThat(items(r, "predicates")).contains(Map.of("predicate", "is_a", "edges", 3, "declared", true));
    }

    @Test
    void healthGroupsFindingsAndReportsTheStatus() throws IOException {
        Files.writeString(wiki.resolve("begriffe/neu.md"), "---\ntitle: Neu\ntype: concept\n---\n[[Nirgendwo]] und [[Nirgendwo]], [[Anderswo]].");
        Files.writeString(wiki.resolve("begriffe/zwei.md"), "---\ntitle: Zwei\ntype: concept\n---\n[[Nirgendwo]].");
        engine.rebuild();

        Map<String, Object> r = tools.call("wiki_health", Map.of("limit", 1));
        assertThat(r).containsEntry("reply", "wiki_health").containsEntry("dangling_total", 2)
                .containsEntry("orphans_total", 2);
        assertThat(items(r, "dangling")).singleElement().satisfies(d -> assertThat(d)
                .containsEntry("name", "Nirgendwo").containsEntry("from", List.of("begriffe/neu.md")).containsEntry("from_total", 2));
        assertThat((List<?>) r.get("orphans")).hasSize(1);
        Map<String, Object> missing = items(r, "findings").stream()
                .filter(f -> f.get("kind").equals("missing_required")).findFirst().orElseThrow();
        assertThat(((Number) missing.get("total")).intValue()).isGreaterThan(1);
        assertThat(items(missing, "items")).hasSize(1).first().satisfies(i -> assertThat(i).containsKeys("path", "detail"));
        assertThat(column(items(r, "findings"), "kind")).doesNotContain("dangling_link", "orphan");
        @SuppressWarnings("unchecked")
        Map<String, Object> st = (Map<String, Object>) r.get("status");
        assertThat(st).containsEntry("state", "ready").containsEntry("pages", 11).containsEntry("lang", "de")
                .containsKeys("edges", "findings", "pages_lang", "built_at", "build_ms", "error")
                .containsEntry("watch_error", "not started").containsEntry("ontology_error", null)
                .containsEntry("ontology_warning", null);
        engine.watchProblem("not watching 1 directories, first x: AccessDeniedException");
        @SuppressWarnings("unchecked")
        Map<String, Object> watched = (Map<String, Object>) tools.call("wiki_health", Map.of()).get("status");
        assertThat(watched).containsEntry("watch_error", "not watching 1 directories, first x: AccessDeniedException");
        engine.loadOntology(Files.writeString(tmp.resolve("bad.yaml"), "version: 2\ntypes: {a: {}}\n"));
        @SuppressWarnings("unchecked")
        Map<String, Object> bad = (Map<String, Object>) tools.call("wiki_health", Map.of()).get("status");
        assertThat(bad).containsEntry("ontology_error", "ontology version must be 1, got 2")
                .containsEntry("ontology_warning", null);
        engine.loadOntology(Files.writeString(tmp.resolve("unflagged.yaml"), OntologyTest.UNFLAGGED));
        @SuppressWarnings("unchecked")
        Map<String, Object> unflagged = (Map<String, Object>) tools.call("wiki_health", Map.of()).get("status");
        assertThat(unflagged).containsEntry("ontology_warning", OntologyTest.UNFLAGGED_WARNING)
                .containsEntry("ontology_error", null);

        Map<String, Object> onlyOrphans = tools.call("wiki_health", Map.of("kind", "orphan"));
        assertThat(onlyOrphans).containsEntry("orphans_total", 2).containsEntry("dangling_total", 0);
        assertThat(items(onlyOrphans, "findings")).isEmpty();
    }

    @SuppressWarnings("unchecked")
    private List<Object> healthPages(String kind, String list, int limit) {
        List<Object> all = new java.util.ArrayList<>();
        Object cursor = null;
        do {
            Map<String, Object> args = new java.util.HashMap<>(Map.of("kind", kind, "limit", limit));
            if (cursor != null) {
                args.put("cursor", cursor);
            }
            Map<String, Object> r = tools.call("wiki_health", args);
            List<Object> page = (List<Object>) (list.equals("findings")
                    ? items(r, "findings").stream().flatMap(f -> ((List<Object>) f.get("items")).stream()).toList()
                    : r.get(list));
            assertThat(page).hasSizeLessThanOrEqualTo(limit).isNotEmpty();
            all.addAll(page);
            cursor = r.get("next_cursor");
        } while (cursor != null);
        return all;
    }

    @Test
    void healthPagesThroughOneKindWithACursor() throws IOException {
        for (int i = 0; i < 5; i++) {
            Files.writeString(wiki.resolve("begriffe/neu" + i + ".md"),
                    "---\ntitle: Neu" + i + "\ntype: concept\n---\n[[Fehlt" + i + "]]");
        }
        engine.rebuild();

        Map<String, Object> first = tools.call("wiki_health", Map.of("kind", "orphan", "limit", 2));
        assertThat(first).containsEntry("orphans_total", 5).containsEntry("next_cursor", 2);
        assertThat(healthPages("orphan", "orphans", 2)).hasSize(5).doesNotHaveDuplicates();
        assertThat(healthPages("dangling_link", "dangling", 2)).hasSize(5).doesNotHaveDuplicates();
        assertThat(healthPages("missing_required", "findings", 10)).hasSize(25).doesNotHaveDuplicates();
        Map<String, Object> last = tools.call("wiki_health", Map.of("kind", "missing_required", "limit", 10, "cursor", 20));
        assertThat(items(items(last, "findings").get(0), "items")).hasSize(5);
        assertThat(last).containsEntry("next_cursor", null);

        assertThat(tools.call("wiki_health", Map.of("kind", "nothing", "cursor", 3))).containsEntry("next_cursor", null);
        assertThat(tools.call("wiki_health", Map.of())).doesNotContainKey("next_cursor");
        assertThatThrownBy(() -> tools.call("wiki_health", Map.of("cursor", 2)))
                .isInstanceOf(Tools.Failure.class).hasMessage("cursor: needs a kind");
    }

    @Test
    void readToolsSayIndexBuildingBeforeTheFirstBuild() throws IOException {
        engine.close();
        engine = Engine.open(wiki, OntologyTest.fixture(), tmp.resolve("data2"), null);
        tools = new Tools(engine);

        assertThat(tools.call("wiki_search", Map.of("query", "Eigentum")))
                .containsEntry("index_building", true).containsEntry("hits", List.of());
        assertThat(tools.call("wiki_list", Map.of())).containsEntry("index_building", true).containsEntry("docs", List.of());
        assertThat(tools.call("wiki_links", Map.of("path", "begriffe/eigentum.md"))).containsEntry("index_building", true);
        assertThat(tools.call("wiki_neighbors", Map.of("path", "begriffe/eigentum.md"))).containsEntry("index_building", true);
        assertThat(tools.call("wiki_resolve", Map.of("name", "Eigentum"))).containsEntry("index_building", true);
        assertThat(tools.call("wiki_props", Map.of())).containsEntry("index_building", true);
        Map<String, Object> health = tools.call("wiki_health", Map.of());
        assertThat(health).containsEntry("index_building", true);
        assertThat(health.get("status")).isNotNull();
        assertThatThrownBy(() -> tools.call("wiki_get", Map.of("path", "begriffe/eigentum.md")))
                .isInstanceOf(Tools.Failure.class).hasMessageContaining("index building");
    }

    @Test
    void anUnknownToolIsAFailure() {
        assertThatThrownBy(() -> tools.call("wiki_edit", Map.of())).isInstanceOf(Tools.Failure.class)
                .hasMessage("unknown tool: wiki_edit");
    }
}
