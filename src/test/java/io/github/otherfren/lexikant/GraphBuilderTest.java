// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.otherfren.lexikant.Model.Edge;
import io.github.otherfren.lexikant.Model.Finding;
import io.github.otherfren.lexikant.Model.Graph;
import io.github.otherfren.lexikant.Model.Node;
import io.github.otherfren.lexikant.Model.Page;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class GraphBuilderTest {

    private static final Ontology ONTOLOGY = OntologyTest.fixture();

    private static Page page(String path, String frontMatter, String body) {
        return PageParser.parse(path, "---\n" + frontMatter + "\n---\n" + body + "\n");
    }

    private static Page concept(String path, String title, String body) {
        return page(path, "type: concept\ntitle: " + title, body);
    }

    private static Graph build(Page... pages) {
        return GraphBuilder.build(Arrays.asList(pages), ONTOLOGY);
    }

    private static Node node(Graph g, String path) {
        return g.nodes().stream().filter(n -> n.path().equals(path)).findFirst().orElseThrow();
    }

    private static List<Finding> findings(Graph g, String kind) {
        return g.findings().stream().filter(f -> f.kind().equals(kind)).toList();
    }

    @Test
    void nodeTakesNamedFieldsFromFrontMatter() {
        Graph g = build(
                page("begriffe/eigentum.md", """
                        type: concept
                        title: Eigentum
                        summary: Verfügungsrecht.
                        lang: de
                        aliases: [Property, Ownership]
                        tags: [recht, ökonomie]""", "Text."),
                page("begriffe/besitz.md", "aliases: Possession\ntags: a, b", "Text."));
        Node e = node(g, "begriffe/eigentum.md");
        assertThat(e.stem()).isEqualTo("eigentum");
        assertThat(e.type()).isEqualTo("concept");
        assertThat(e.title()).isEqualTo("Eigentum");
        assertThat(e.summary()).isEqualTo("Verfügungsrecht.");
        assertThat(e.lang()).isEqualTo("de");
        assertThat(e.aliases()).containsExactly("Property", "Ownership");
        assertThat(e.tags()).containsExactly("recht", "ökonomie");
        assertThat(e.sections()).hasSize(1);
        assertThat(e.content()).contains("Verfügungsrecht.");
        Node b = node(g, "begriffe/besitz.md");
        assertThat(b.type()).isEmpty();
        assertThat(b.title()).isEqualTo("besitz");
        assertThat(b.aliases()).containsExactly("Possession");
        assertThat(b.tags()).containsExactly("a", "b");
    }

    @Test
    void propsHoldEveryKeyNotConsumedAsEdge() {
        Graph g = build(
                page("personen/rothbard.md", "type: person\ntitle: Murray Rothbard", "Text."),
                page("begriffe/eigentum.md", """
                        type: concept
                        title: Eigentum
                        status: draft
                        born: 1926
                        held_by: "Murray Rothbard"
                        topic: ["[[Murray Rothbard]]"]
                        extra: [[a, b], c]""", "Text."));
        Node e = node(g, "begriffe/eigentum.md");
        assertThat(e.props()).containsEntry("type", List.of("concept"))
                .containsEntry("title", List.of("Eigentum"))
                .containsEntry("status", List.of("draft"))
                .containsEntry("born", List.of("1926"))
                .containsEntry("held_by", List.of("Murray Rothbard"))
                .containsEntry("extra", List.of("a", "b", "c"))
                .doesNotContainKey("topic");
    }

    @Test
    void frontMatterPredicatesBecomeHeaderEdges() {
        Graph g = build(
                page("themen/eins.md", "type: topic\ntitle: Eins", ""),
                page("themen/zwei.md", "type: topic\ntitle: Zwei", ""),
                page("begriffe/ober.md", "type: concept\ntitle: Oberbegriff", ""),
                page("personen/p.md", "type: person\ntitle: Person P", ""),
                page("begriffe/x.md", """
                        type: concept
                        title: X
                        topic: ["[[Eins]]", "[[Zwei]]"]
                        is_a: [[Oberbegriff]]
                        held_by: Person P""", "Text."));
        assertThat(g.edges()).filteredOn(e -> e.src().equals("begriffe/x.md")).containsExactlyInAnyOrder(
                new Edge("begriffe/x.md", "themen/eins.md", "topic", null, -1, true),
                new Edge("begriffe/x.md", "themen/zwei.md", "topic", null, -1, true),
                new Edge("begriffe/x.md", "begriffe/ober.md", "is_a", null, -1, true));
    }

    @Test
    void plainBodyLinkUsesPlainLinkName() {
        Graph g = build(concept("a.md", "A", "Siehe [[B]]."), concept("b.md", "B", ""));
        assertThat(g.edges()).containsExactly(new Edge("a.md", "b.md", "links_to", null, 0, false));
    }

    @Test
    void undeclaredPredicateIsReportedAndStillAnEdge() {
        Graph g = build(concept("a.md", "A", "Aus [[derived_from::B]]."), concept("b.md", "B", ""));
        assertThat(g.edges()).containsExactly(new Edge("a.md", "b.md", "derived_from", null, 0, false));
        assertThat(findings(g, "undeclared_predicate")).containsExactly(
                new Finding("undeclared_predicate", "a.md", "derived_from"));
    }

    @Test
    void navigationPredicateCreatesNoEdge() {
        Graph g = build(concept("a.md", "A", "[[startpunkt::B]]"), concept("b.md", "B", ""));
        assertThat(g.edges()).isEmpty();
        assertThat(findings(g, "undeclared_predicate")).isEmpty();
    }

    @Test
    void locatorOnlyForLocatorPredicates() {
        Graph g = build(
                page("werke/w.md", "type: work\ntitle: Werk", ""),
                concept("b.md", "B", ""),
                concept("a.md", "A", "- [[source::Werk]], Kap. 8\n- [[presupposes::B]], weil"));
        assertThat(g.edges()).containsExactlyInAnyOrder(
                new Edge("a.md", "werke/w.md", "source", "Kap. 8", 0, false),
                new Edge("a.md", "b.md", "presupposes", null, 0, false));
    }

    @Test
    void selfLinksAreDropped() {
        Graph g = build(concept("a.md", "A", "[[A]] und [[a]]"));
        assertThat(g.edges()).isEmpty();
        assertThat(findings(g, "self_link")).isEmpty();
    }

    @Test
    void typedSelfLinksAreReportedWithoutAnEdge() {
        Graph g = build(page("a.md", "type: concept\ntitle: A\nis_a: \"[[A]]\"",
                "[[A]] [[presupposes::a]] [[startpunkt::A]] [[derived_from::A]]"));
        assertThat(g.edges()).isEmpty();
        assertThat(findings(g, "self_link")).containsExactly(
                new Finding("self_link", "a.md", "is_a"),
                new Finding("self_link", "a.md", "presupposes"),
                new Finding("self_link", "a.md", "derived_from"));
    }

    @Test
    void plainTextUnderAPredicateIsReportedUnlessItAllowsText() {
        Graph g = build(
                page("personen/p.md", "type: person\ntitle: P", ""),
                page("werke/w.md", "type: work\ntitle: W\nauthor: Ein Verlag", ""),
                page("begriffe/c.md", """
                        type: concept
                        title: C
                        held_by: ["[[P]]", Jemand]
                        is_a:
                          - Etwas
                        topic: ""
                        startpunkt: Anfang""", ""));
        assertThat(findings(g, "text_relation")).containsExactly(
                new Finding("text_relation", "begriffe/c.md", "held_by=Jemand"),
                new Finding("text_relation", "begriffe/c.md", "is_a=Etwas"));
        assertThat(g.edges()).containsExactly(new Edge("begriffe/c.md", "personen/p.md", "held_by", null, -1, true));
    }

    @Test
    void symmetricEdgeIsStoredOnceWithSmallerPathFirst() {
        Graph g = build(
                concept("b.md", "B", "[[contrasts_with::A]]"),
                concept("a.md", "A", "[[contrasts_with::B]]"),
                concept("c.md", "C", "[[contrasts_with::A]]"));
        assertThat(g.edges()).containsExactlyInAnyOrder(
                new Edge("a.md", "b.md", "contrasts_with", null, 0, false),
                new Edge("a.md", "c.md", "contrasts_with", null, 0, false));
    }

    @Test
    void duplicateEdgesCollapse() {
        Graph g = build(
                page("werke/w.md", "type: work\ntitle: W", ""),
                page("a.md", "type: concept\ntitle: A\nsource: \"[[W]]\"",
                        "[[W]] [[W]]\n## Zwei\n[[W]]\n[[source::W]] S. 1\n[[source::W]] S. 1\n[[source::W]] S. 2"));
        assertThat(g.edges()).containsExactlyInAnyOrder(
                new Edge("a.md", "werke/w.md", "source", null, -1, true),
                new Edge("a.md", "werke/w.md", "links_to", null, 0, false),
                new Edge("a.md", "werke/w.md", "source", "S. 1", 1, false),
                new Edge("a.md", "werke/w.md", "source", "S. 2", 1, false));
    }

    @Test
    void exactPathBindsWithOrWithoutExtension() {
        Graph g = build(
                concept("begriffe/eigentum.md", "Anderer Titel", ""),
                concept("a.md", "A", "[[begriffe/eigentum]] [[is_a::begriffe/eigentum.md]]"));
        assertThat(g.edges()).extracting(Edge::dst).containsOnly("begriffe/eigentum.md").hasSize(2);
    }

    @Test
    void firstLinkKeyWithCandidatesDecides() {
        Graph g = build(
                concept("x/foo.md", "Etwas", ""),
                concept("y/bar.md", "foo", ""),
                concept("z/baz.md", "Baz", "[[foo]]"));
        assertThat(g.edges()).containsExactly(new Edge("z/baz.md", "y/bar.md", "links_to", null, 0, false));
        assertThat(findings(g, "ambiguous_link")).isEmpty();
    }

    @Test
    void matchingNormalisesWhitespaceAndUnicodeButKeepsCase() {
        Graph g = build(
                concept("a.md", "Gru\u0308ndung  Neu", ""),
                concept("b.md", "B", "[[ Gründung Neu ]] [[gründung neu]]"));
        assertThat(g.edges()).containsExactly(new Edge("b.md", "a.md", "links_to", null, 0, false));
        assertThat(findings(g, "dangling_link")).containsExactly(
                new Finding("dangling_link", "b.md", "links_to -> gründung neu"));
    }

    @Test
    void ambiguityIsNarrowedByToTypes() {
        Graph g = build(
                page("personen/mises.md", "type: person\ntitle: Ludwig von Mises\naliases: [Mises]", ""),
                page("schulen/mises.md", "type: concept\ntitle: Mises-Institut\naliases: [Mises]", ""),
                concept("a.md", "A", "[[held_by::Mises]] [[Mises]] [[is_a::Mises]]"));
        assertThat(g.edges()).containsExactly(new Edge("a.md", "personen/mises.md", "held_by", null, 0, false));
        assertThat(findings(g, "ambiguous_link")).containsExactly(
                new Finding("ambiguous_link", "a.md", "links_to -> Mises"),
                new Finding("ambiguous_link", "a.md", "is_a -> Mises"));
    }

    @Test
    void ambiguityRemainsWhenSeveralCandidatesHaveTheToType() {
        Graph g = build(
                page("personen/a.md", "type: person\ntitle: Smith", ""),
                page("personen/b.md", "type: person\ntitle: Smith", ""),
                concept("c.md", "C", "[[held_by::Smith]]"));
        assertThat(g.edges()).isEmpty();
        assertThat(findings(g, "ambiguous_link")).containsExactly(
                new Finding("ambiguous_link", "c.md", "held_by -> Smith"));
    }

    @Test
    void unresolvedLinkIsDangling() {
        Graph g = build(page("a.md", "type: concept\ntitle: A\ntopic: \"[[Nirgends]]\"", "[[Woanders]]"));
        assertThat(g.edges()).isEmpty();
        assertThat(findings(g, "dangling_link")).containsExactly(
                new Finding("dangling_link", "a.md", "topic -> Nirgends"),
                new Finding("dangling_link", "a.md", "links_to -> Woanders"));
    }

    @Test
    void resolverReportsCandidatesWithHowTheyMatched() {
        Graph g = build(
                page("personen/mises.md", "type: person\ntitle: Ludwig von Mises\naliases: [Mises]", ""),
                page("schulen/mises.md", "type: concept\ntitle: Mises-Institut\naliases: [Mises]", ""));
        LinkResolver r = new LinkResolver(g.nodes(), ONTOLOGY.linkKeys());
        assertThat(r.resolve("Mises").path()).isNull();
        assertThat(r.resolve("Mises").candidates()).containsExactly(
                new LinkResolver.Candidate("personen/mises.md", "alias"),
                new LinkResolver.Candidate("schulen/mises.md", "alias"));
        assertThat(r.resolve("Mises", Set.of("person")).path()).isEqualTo("personen/mises.md");
        assertThat(r.resolve("schulen/mises").candidates()).containsExactly(
                new LinkResolver.Candidate("schulen/mises.md", "path"));
        assertThat(r.resolve("Ludwig von Mises").candidates()).containsExactly(
                new LinkResolver.Candidate("personen/mises.md", "title"));
        assertThat(r.resolve("Niemand").path()).isNull();
        assertThat(r.resolve("Niemand").candidates()).isEmpty();
    }

    @Test
    void parserProblemsBecomeFindings() {
        Graph g = build(PageParser.parse("a.md", "Kein Kopf."), PageParser.parse("b.md", "---\nx: [\n---\n"));
        assertThat(findings(g, "no_front_matter")).containsExactly(new Finding("no_front_matter", "a.md", ""));
        assertThat(findings(g, "bad_front_matter")).containsExactly(new Finding("bad_front_matter", "b.md", ""));
    }

    @Test
    void schemaDeviationsOfNodesAreReported() {
        Graph g = build(
                page("a.md", "type: gadget\ntitle: A", ""),
                page("b.md", """
                        type: concept
                        title: B
                        aliases: []
                        summary: ""
                        status: final
                        lang: de
                        topic: x
                        birth: 1900
                        born: 1900""", ""),
                page("m.md", "type: meta\ntitle: M\naliases: [x]\nsummary: s\nstatus: stub\nlang: de", ""));
        assertThat(findings(g, "undeclared_type")).containsExactly(new Finding("undeclared_type", "a.md", "gadget"));
        assertThat(findings(g, "missing_required")).filteredOn(f -> f.path().equals("b.md"))
                .extracting(Finding::detail).containsExactlyInAnyOrder("aliases (empty)", "summary (empty)");
        assertThat(findings(g, "missing_required")).filteredOn(f -> f.path().equals("m.md")).isEmpty();
        assertThat(findings(g, "missing_required")).filteredOn(f -> f.path().equals("a.md"))
                .extracting(Finding::detail).contains("aliases", "summary");
        assertThat(findings(g, "undeclared_key")).filteredOn(f -> f.path().equals("b.md"))
                .extracting(Finding::detail).containsExactlyInAnyOrder("birth", "born");
        assertThat(findings(g, "invalid_enum")).containsExactly(new Finding("invalid_enum", "b.md", "status=final"));
    }

    @Test
    void typeViolationsAreReportedAndEdgesKept() {
        Graph g = build(
                page("personen/p.md", "type: person\ntitle: P", "[[presupposes::C]] [[is_a::C]]"),
                concept("c.md", "C", "[[held_by::C2]] [[topic::C2]]"),
                concept("c2.md", "C2", ""));
        assertThat(g.edges()).hasSize(4);
        assertThat(findings(g, "from_violation")).containsExactly(
                new Finding("from_violation", "personen/p.md", "presupposes -> C (person -> concept)"));
        assertThat(findings(g, "same_type_violation")).containsExactly(
                new Finding("same_type_violation", "personen/p.md", "is_a -> C (person -> concept)"));
        assertThat(findings(g, "to_violation")).containsExactlyInAnyOrder(
                new Finding("to_violation", "c.md", "held_by -> C2 (concept -> concept)"),
                new Finding("to_violation", "c.md", "topic -> C2 (concept -> concept)"));
    }

    @Test
    void duplicateTitlesAndStemsAreReportedPerPage() {
        Graph g = build(
                concept("x/eigentum.md", "Eigentum", ""),
                concept("y/eigentum.md", "Besitz", ""),
                concept("z/property.md", "Eigentum", ""));
        assertThat(findings(g, "duplicate_title")).containsExactlyInAnyOrder(
                new Finding("duplicate_title", "x/eigentum.md", "Eigentum"),
                new Finding("duplicate_title", "z/property.md", "Eigentum"));
        assertThat(findings(g, "duplicate_stem")).containsExactlyInAnyOrder(
                new Finding("duplicate_stem", "x/eigentum.md", "eigentum"),
                new Finding("duplicate_stem", "y/eigentum.md", "eigentum"));
    }

    @Test
    void namesThatAnotherPageCarriesAreReportedPerPageExceptTitlePairs() {
        Graph g = build(
                page("personen/mises.md", "type: person\ntitle: Ludwig von Mises\naliases: [Mises]", ""),
                page("schulen/mises.md", "type: concept\ntitle: Mises-Institut\naliases: [Mises, Institut, Mises]", ""),
                concept("x/institut.md", "Institut", ""),
                concept("x/solo.md", "Solo", ""),
                concept("y/solo.md", "Solo", ""),
                concept("x/eigentum.md", "Eigentum", ""),
                concept("y/eigentum.md", "Eigentum", ""),
                page("z/a.md", "type: concept\ntitle: A\naliases: [Eigentum, A]", ""),
                concept("x/gruendung.md", "Gründung Neu", ""),
                page("y/b.md", "type: concept\ntitle: B\naliases: [\"Gru\u0308ndung  Neu\"]", ""));
        assertThat(findings(g, "duplicate_name")).containsExactlyInAnyOrder(
                new Finding("duplicate_name", "personen/mises.md", "Mises"),
                new Finding("duplicate_name", "schulen/mises.md", "Mises"),
                new Finding("duplicate_name", "schulen/mises.md", "Institut"),
                new Finding("duplicate_name", "x/institut.md", "Institut"),
                new Finding("duplicate_name", "x/eigentum.md", "Eigentum"),
                new Finding("duplicate_name", "y/eigentum.md", "Eigentum"),
                new Finding("duplicate_name", "z/a.md", "Eigentum"),
                new Finding("duplicate_name", "x/gruendung.md", "Gründung Neu"),
                new Finding("duplicate_name", "y/b.md", "Gründung Neu"));
        assertThat(findings(g, "duplicate_title")).extracting(Finding::detail).containsOnly("Solo", "Eigentum");
    }

    @Test
    void orphansAreNodesWithoutIncomingEdges() {
        Graph g = build(
                concept("a.md", "A", "[[B]] [[contrasts_with::C]] [[startpunkt::D]]"),
                concept("b.md", "B", ""),
                concept("c.md", "C", ""),
                concept("d.md", "D", ""),
                concept("e.md", "E", "[[contrasts_with::A]]"),
                page("m.md", "type: meta\ntitle: M", ""));
        assertThat(findings(g, "orphan")).extracting(Finding::path).containsExactlyInAnyOrder("d.md");
    }
}
