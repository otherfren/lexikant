package io.github.otherfren.lexikant;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.otherfren.lexikant.Model.Link;
import io.github.otherfren.lexikant.Model.Page;
import java.util.List;
import org.junit.jupiter.api.Test;

class PageParserTest {

    private static final String PAGE = """
            ---
            type: principle
            title: Nichtaggressionsprinzip
            aliases: ["Non-Aggression Principle", "NAP"]
            summary: "Grundsatz: keine Gewalt."
            topic: ["[[Freiheit und Eigentum]]"]
            last_reviewed: 2026-12-02
            born: 1926
            status: draft
            lang: de
            ---

            # Nichtaggressionsprinzip

            Das Prinzip ist ein Grundsatz, siehe [[Aggression]].

            ## Begründung
            Es wird aus dem [[derived_from::Selbsteigentum]] abgeleitet, anders als der [[Pazifismus|Pazifismus der Tat]].
            Kein Link: `[[held_by::Niemand]]`.

            ```markdown
            [[source::nicht-im-graph]]
            ```

            ## Quellen
            - [[source::rothbard-the-ethics-of-liberty]], Teil II, Kap. 8
            """;

    @Test
    void readsFrontMatterAsStrings() {
        Page p = PageParser.parse("prinzipien/nichtaggressionsprinzip.md", PAGE);
        assertThat(p.stem()).isEqualTo("nichtaggressionsprinzip");
        assertThat(p.frontMatter().get("type")).isEqualTo("principle");
        assertThat(p.frontMatter().get("last_reviewed")).isEqualTo("2026-12-02");
        assertThat(p.frontMatter().get("born")).isEqualTo("1926");
        assertThat(p.frontMatter().get("aliases")).isEqualTo(List.of("Non-Aggression Principle", "NAP"));
        assertThat(p.problems()).isEmpty();
    }

    @Test
    void splitsSectionsAndRendersLinksAsText() {
        Page p = PageParser.parse("x/y.md", PAGE);
        assertThat(p.sections()).extracting(s -> s.heading()).containsExactly("", "Begründung", "Quellen");
        assertThat(p.sections().get(0).text()).isEqualTo("Das Prinzip ist ein Grundsatz, siehe Aggression.");
        assertThat(p.sections().get(1).text())
                .contains("aus dem Selbsteigentum abgeleitet").contains("Pazifismus der Tat");
    }

    @Test
    void extractsLinksOutsideCode() {
        Page p = PageParser.parse("x/y.md", PAGE);
        assertThat(p.links()).containsExactly(
                new Link(null, "Aggression", null, 0),
                new Link("derived_from", "Selbsteigentum",
                        "abgeleitet, anders als der [[Pazifismus|Pazifismus der Tat]].", 1),
                new Link(null, "Pazifismus", null, 1),
                new Link("source", "rothbard-the-ethics-of-liberty", "Teil II, Kap. 8", 2));
    }

    @Test
    void acceptsBlockListsAndUnquotedLinks() {
        Page p = PageParser.parse("a/b.md", """
                ---
                type: concept
                topic:
                  - "[[Eins]]"
                  - "[[Zwei]]"
                is_a: [[Oberbegriff]]
                ---
                Text.
                """);
        assertThat(p.frontMatter().get("topic")).isEqualTo(List.of("[[Eins]]", "[[Zwei]]"));
        assertThat(p.frontMatter().get("is_a")).isEqualTo(List.of(List.of("Oberbegriff")));
    }

    @Test
    void reportsMissingAndBrokenFrontMatter() {
        assertThat(PageParser.parse("a/b.md", "Nur Text.").problems()).containsExactly("no_front_matter");
        Page broken = PageParser.parse("a/b.md", "---\ntype: concept\ntitle: A: B: [\n---\nText.");
        assertThat(broken.problems()).containsExactly("bad_front_matter");
        assertThat(broken.frontMatter().get("type")).isEqualTo("concept");
        assertThat(broken.sections().get(0).text()).isEqualTo("Text.");
    }

    @Test
    void keepsOrdStableAndDeeperHeadingsInside() {
        Page p = PageParser.parse("a/b.md", """
                ---
                type: concept
                ---
                # Titel
                ## Leer
                ## Voll
                ### Unter
                Siehe [[Ziel#Abschnitt|hier]] und [[is_a::Oben#X]].
                """);
        assertThat(p.sections()).extracting(s -> s.ord()).containsExactly(2);
        assertThat(p.sections().get(0).text()).isEqualTo("### Unter\nSiehe hier und Oben.");
        assertThat(p.links()).containsExactly(new Link(null, "Ziel", null, 2), new Link("is_a", "Oben", ".", 2));
    }

    @Test
    void handlesWindowsLineEndings() {
        Page p = PageParser.parse("a/b.md", "---\r\ntype: concept\r\n---\r\n\r\n# T\r\n\r\nEins [[Zwei]].\r\n");
        assertThat(p.frontMatter().get("type")).isEqualTo("concept");
        assertThat(p.links()).containsExactly(new Link(null, "Zwei", null, 0));
    }
}
