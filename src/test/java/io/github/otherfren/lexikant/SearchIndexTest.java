// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.otherfren.lexikant.Model.Graph;
import io.github.otherfren.lexikant.SearchIndex.Filter;
import io.github.otherfren.lexikant.SearchIndex.Hit;
import io.github.otherfren.lexikant.SearchIndex.Result;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.DisjunctionMaxQuery;
import org.apache.lucene.search.Query;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SearchIndexTest {

    @TempDir
    Path dataDir;

    private SearchIndex index;

    @BeforeEach
    void open() {
        index = SearchIndex.open(dataDir);
        index.rebuild(FixtureWiki.graph(), "de");
    }

    @AfterEach
    void close() {
        index.close();
    }

    private List<String> paths(String query) {
        return paths(index.search(query, Filter.NONE, 0, 50));
    }

    private static List<String> paths(Result r) {
        return r.hits().stream().map(Hit::path).toList();
    }

    private static Graph graph(String... pathAndText) {
        List<Model.Page> pages = new ArrayList<>();
        for (int i = 0; i < pathAndText.length; i += 2) {
            pages.add(PageParser.parse(pathAndText[i], pathAndText[i + 1]));
        }
        return GraphBuilder.build(pages, OntologyTest.fixture());
    }

    @Test
    void inflectedFormFindsTheBaseForm() {
        assertThat(paths("Besitzes")).first().isEqualTo("begriffe/besitz.md");
        assertThat(index.search("Aneignungen", Filter.NONE, 0, 10).hits()).singleElement().satisfies(h -> {
            assertThat(h.path()).isEqualTo("begriffe/eigentum.md");
            assertThat(h.heading()).isEqualTo("Erwerb");
            assertThat(h.section()).isEqualTo(1);
            assertThat(h.title()).isEqualTo("Eigentum");
            assertThat(h.type()).isEqualTo("concept");
            assertThat(h.score()).isPositive();
        });
    }

    @Test
    void compoundPartFindsTheCompoundBelowTheWordItself() {
        assertThat(paths("Datenbank")).containsExactly("begriffe/norm.md", "personen/rothbard.md");
    }

    @Test
    void queryWordsAreNotSplit() {
        assertThat(paths("Wissensdatenbank")).containsExactly("personen/rothbard.md");
    }

    @Test
    void englishAliasFindsTheGermanPage() {
        assertThat(paths("private property")).first().isEqualTo("begriffe/privateigentum.md");
        assertThat(paths("ethics of liberty")).first().isEqualTo("werke/ethik-der-freiheit.md");
        assertThat(paths("properties")).contains("begriffe/eigentum.md", "begriffe/privateigentum.md");
    }

    @Test
    void eachWordScoresByItsBestField() {
        Query q = index.query("property rights");
        assertThat(q).isInstanceOf(BooleanQuery.class);
        assertThat(((BooleanQuery) q).clauses()).hasSize(2)
                .allSatisfy(c -> assertThat(c.query()).isInstanceOf(DisjunctionMaxQuery.class));
    }

    @Test
    void aHyphenatedWordIsAPhraseScoredByItsBestField() {
        index.rebuild(graph(
                "prinzipien/nap.md", "---\ntitle: Nichtaggressionsprinzip\naliases: [Non-Aggression Principle, NAP]\n---\n"
                        + "Der Grundsatz verbietet, Gewalt einzuleiten.",
                "begriffe/aggression.md", "---\ntitle: Aggression\naliases: [Aggression]\n---\n"
                        + "Aggression ist Gewalt. Aggression gegen Personen. Aggression gegen Sachen. Kein Prinzip."),
                "de");
        assertThat(index.query("non-aggression")).isInstanceOf(DisjunctionMaxQuery.class);
        assertThat(paths("non-aggression principle")).first().isEqualTo("prinzipien/nap.md");
    }

    @Test
    void regularExpressionsAreNotEvaluated() {
        assertThat(paths("/(a|b)*a(a|b){25}/")).isEmpty();
        assertThat(paths("/eigen.*/")).isEmpty();
    }

    @Test
    void fuzzyWordsExpandToFewTerms() {
        List<String> pages = new ArrayList<>();
        for (char a = 'a'; a <= 'j'; a++) {
            for (char b = 'a'; b <= 'j'; b++) {
                String w = "wort" + a + b;
                pages.add("w/" + w + ".md");
                pages.add("---\ntitle: " + w + "\naliases: [" + w + "]\n---\n" + w + " steht hier.");
            }
        }
        index.rebuild(graph(pages.toArray(String[]::new)), "de");
        assertThat(paths("wortaa~ wortbb~ wortcc~")).isNotEmpty();
    }

    @Test
    void tooManyTermsIsAnArgumentError() {
        for (int words : new int[] {300, 1100}) {
            String query = String.join(" ", java.util.stream.IntStream.range(0, words).mapToObj(i -> "wort" + i).toList());
            assertThatThrownBy(() -> index.search(query, Filter.NONE, 0, 10))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("query: too many terms");
        }
    }

    @Test
    void anOffsetBeyondTheHitsFindsNothing() {
        for (int offset : new int[] {1_000_000_000, Integer.MAX_VALUE}) {
            Result r = index.search("Eigentum", Filter.NONE, offset, 10);
            assertThat(r.hits()).isEmpty();
            assertThat(r.more()).isFalse();
        }
    }

    @Test
    void summaryIsSearchable() {
        assertThat(paths("Herrschaftsrecht")).containsOnly("begriffe/eigentum.md");
    }

    @Test
    void atMostTwoSectionsPerPage() {
        Result r = index.search("Eigentum", Filter.NONE, 0, 50);
        assertThat(paths(r)).filteredOn("begriffe/eigentum.md"::equals).hasSize(2);
        assertThat(r.hits().get(0).path()).isEqualTo("begriffe/eigentum.md");
        assertThat(r.more()).isFalse();
    }

    @Test
    void pagingReportsMore() {
        Result first = index.search("Eigentum", Filter.NONE, 0, 2);
        assertThat(first.hits()).hasSize(2);
        assertThat(first.more()).isTrue();
        Result all = index.search("Eigentum", Filter.NONE, 0, 50);
        Result second = index.search("Eigentum", Filter.NONE, 2, 2);
        assertThat(second.hits()).isEqualTo(all.hits().subList(2, 4));
    }

    @Test
    void queryParserSyntaxWorks() {
        assertThat(index.search("+Eigentum -Aneignung", Filter.NONE, 0, 50).hits())
                .noneMatch(h -> h.heading().equals("Erwerb"));
        assertThat(paths("\"tatsächliche Herrschaft\"")).containsOnly("begriffe/besitz.md");
        assertThat(paths("title:Recht")).containsExactly("begriffe/recht.md");
        assertThat(paths("aliases:possession")).containsExactly("begriffe/besitz.md");
        assertThat(paths("text:Werkzeug")).containsExactly("begriffe/norm.md");
    }

    @Test
    void parseErrorFallsBackToTheEscapedQuery() {
        assertThat(paths("Besitz AND (")).contains("begriffe/besitz.md");
        assertThat(paths("\"Besitz")).contains("begriffe/besitz.md");
        assertThat(paths("Self-ownership:")).first().isEqualTo("prinzipien/selbsteigentum.md");
    }

    @Test
    void emptyQueryFindsNothingWithoutAFilter() {
        assertThat(index.search("", Filter.NONE, 0, 10).hits()).isEmpty();
        assertThat(index.search("  ", null, 0, 10).hits()).isEmpty();
        assertThat(index.search("und", Filter.NONE, 0, 10).hits()).isEmpty();
    }

    @Test
    void typeFilter() {
        Result r = index.search("", new Filter("person", null, null, null, null), 0, 10);
        assertThat(paths(r)).containsExactly("personen/rothbard.md");
        assertThat(r.hits().get(0).score()).isZero();
        assertThat(paths(index.search("Eigentum", new Filter("principle", null, null, null, null), 0, 10)))
                .containsExactly("prinzipien/selbsteigentum.md");
    }

    @Test
    void folderFilter() {
        assertThat(paths(index.search("Sache", new Filter(null, "begriffe/", null, null, null), 0, 10)))
                .isNotEmpty().allMatch(p -> p.startsWith("begriffe/"));
        assertThat(index.search("", new Filter(null, "begr", null, null, null), 0, 10).hits()).isEmpty();
    }

    @Test
    void tagsFilterNeedsEveryTag() {
        assertThat(paths(index.search("", new Filter(null, null, List.of("recht", "oekonomie"), null, null), 0, 50)))
                .containsOnly("begriffe/eigentum.md");
    }

    @Test
    void propsFilterMatchesExactValues() {
        assertThat(paths(index.search("", new Filter(null, null, null, Map.of("status", "reviewed"), null), 0, 50)))
                .containsOnly("begriffe/eigentum.md");
        assertThat(paths(index.search("", new Filter(null, null, null, Map.of("year", "1982", "status", "draft"), null), 0, 50)))
                .containsOnly("werke/ethik-der-freiheit.md");
        assertThat(index.search("", new Filter(null, null, null, Map.of("status", "Reviewed"), null), 0, 50).hits()).isEmpty();
    }

    @Test
    void longPropValuesAreNotIndexed() {
        String longValue = "x".repeat(65);
        index.rebuild(graph("a.md", "---\ntitle: A\nnote: " + longValue + "\nshort: y\n---\nText."), "de");
        assertThat(index.search("", new Filter(null, null, null, Map.of("note", longValue), null), 0, 10).hits()).isEmpty();
        assertThat(index.search("", new Filter(null, null, null, Map.of("short", "y"), null), 0, 10).hits()).hasSize(1);
    }

    @Test
    void anImmenseTypeOrTagDoesNotBreakTheIndex() {
        String huge = "x".repeat(40_000);
        index.rebuild(graph("a.md", "---\ntitle: A\ntype: " + huge + "\ntags: [" + huge + ", kurz]\n---\nText.",
                "b.md", "---\ntitle: B\ntype: concept\n---\nText."), "de");
        assertThat(paths("Text")).containsExactlyInAnyOrder("a.md", "b.md");
        assertThat(index.search("", new Filter(null, null, List.of("kurz"), null, null), 0, 10).hits()).hasSize(1);
    }

    @Test
    void pathsFilterRestrictsToTheSet() {
        Filter f = new Filter(null, null, null, null, Set.of("personen/rothbard.md", "begriffe/norm.md"));
        assertThat(paths(index.search("", f, 0, 50))).containsExactly("begriffe/norm.md", "personen/rothbard.md");
        assertThat(paths(index.search("Datenbank", new Filter(null, null, null, null, Set.of("personen/rothbard.md")), 0, 50)))
                .containsExactly("personen/rothbard.md");
        assertThat(index.search("", new Filter(null, null, null, null, Set.of()), 0, 50).hits()).isEmpty();
    }

    @Test
    void snippetShowsTheTextAroundTheFirstMatch() {
        String filler = "Lorem ipsum dolor sit amet. ".repeat(40);
        index.rebuild(graph("a.md", "---\ntitle: A\n---\n" + filler + "Hier steht das Zielwort mitten im Text. " + filler), "de");
        Hit h = index.search("Zielwort", Filter.NONE, 0, 10).hits().get(0);
        assertThat(h.snippet()).contains("Zielwort").hasSizeLessThanOrEqualTo(310);
        Hit start = index.search("title:A", Filter.NONE, 0, 10).hits().get(0);
        assertThat(start.snippet()).startsWith("Lorem ipsum");
    }

    @Test
    void pageWithoutBodyIsFoundByTitle() {
        index.rebuild(graph("a.md", "---\ntitle: Leerseite\n---\n"), "de");
        assertThat(paths("Leerseite")).containsExactly("a.md");
    }

    @Test
    void preparedIndexStaysInvisibleUntilCommitted() {
        SearchIndex.Pending pending = index.prepare(graph("a.md", "---\ntitle: Neu\n---\nGanz neuer Inhalt."), "de");
        assertThat(paths("Inhalt")).isEmpty();
        assertThat(paths("Besitz")).isNotEmpty();
        pending.commit();
        assertThat(paths("Inhalt")).containsExactly("a.md");
        assertThat(paths("Besitz")).isEmpty();
    }

    @Test
    void rolledBackIndexKeepsTheOldContent() {
        index.prepare(graph("a.md", "---\ntitle: Neu\n---\nGanz neuer Inhalt."), "de").rollback();
        assertThat(paths("Inhalt")).isEmpty();
        assertThat(paths("Besitz")).isNotEmpty();
        index.rebuild(graph("b.md", "---\ntitle: B\n---\nZweiter Inhalt."), "de");
        assertThat(paths("Inhalt")).containsExactly("b.md");
    }

    @Test
    void rebuildReplacesTheOldContent() {
        index.rebuild(graph("a.md", "---\ntitle: Neu\n---\nGanz neuer Inhalt."), "de");
        assertThat(paths("Eigentum")).isEmpty();
        assertThat(paths("Inhalt")).containsExactly("a.md");
    }

    @Test
    void failedRebuildKeepsTheOldIndex() {
        Graph bad = graph("x".repeat(40_000) + ".md", "---\ntitle: Neu\n---\nGanz neuer Inhalt.");
        assertThatThrownBy(() -> index.rebuild(bad, "de")).isInstanceOf(IllegalArgumentException.class);
        assertThat(paths("Besitz")).contains("begriffe/besitz.md");
        index.close();
        index = SearchIndex.open(dataDir);
        assertThat(paths("Besitz")).contains("begriffe/besitz.md");
    }

    @Test
    void reopenedIndexKeepsItsCompoundDictionary() {
        int size = index.dictionarySize();
        assertThat(size).isPositive();
        index.close();
        index = SearchIndex.open(dataDir);
        assertThat(index.dictionarySize()).isEqualTo(size);
        assertThat(paths("Datenbank")).containsExactly("begriffe/norm.md", "personen/rothbard.md");
    }

    @Test
    void englishWikiUsesTheEnglishAnalyzer() {
        index.rebuild(graph("a.md", "---\ntitle: Property\naliases: [Eigentum]\n---\nOwners hold properties."), "en");
        assertThat(paths("owner")).containsExactly("a.md");
        assertThat(paths("Eigentums")).containsExactly("a.md");
        assertThat(index.dictionarySize()).isZero();
    }

    @Test
    void keysetContinuesBeyondTheOffsetWindow() {
        List<Model.Node> nodes = java.util.stream.IntStream.range(10000, 20004)
                .mapToObj(i -> new Model.Node("p" + i + ".md", "p" + i, "entry", "title", "", "en",
                        List.of(), List.of(), Map.of(), "", List.of(new Model.Section(0, "", "word"))))
                .toList();
        index.rebuild(new Graph(nodes, List.of(), List.of()), "en");
        var filter = new Filter("entry", null, null, null, null);
        var after = new Continuation("revision", "filter", "p20000.md", 0, 0, null, null, false, null);
        Result page = index.search("", filter, 0, 3, null, after);
        assertThat(paths(page)).containsExactly("p20001.md", "p20002.md", "p20003.md");
        assertThat(page.more()).isFalse();
    }
}
