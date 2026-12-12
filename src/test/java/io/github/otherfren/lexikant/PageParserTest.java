// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.otherfren.lexikant.Model.Link;
import io.github.otherfren.lexikant.Model.Page;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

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
                new Link("derived_from", "Selbsteigentum", "abgeleitet, anders als der", 1),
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

    @Test
    @Timeout(value = 20, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aTenMegabyteLineOfOpenBracketsParsesInLinearTime() {
        Page p = PageParser.parse("a.md", "---\ntype: concept\n---\n" + "[[".repeat(5_000_000));
        assertThat(p.links()).isEmpty();
        assertThat(p.sections()).hasSize(1);
    }

    @Test
    @Timeout(value = 20, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aTenMegabyteLineOfBacktickRunsParsesInLinearTime() {
        StringBuilder ladder = new StringBuilder();
        for (int k = 1; ladder.length() < 10_000_000; k++) {
            ladder.append("`".repeat(k)).append(" [[a]] ");
        }
        Page p = PageParser.parse("a.md", "---\ntype: concept\n---\n" + ladder);
        assertThat(p.sections()).hasSize(1);
    }

    @Test
    @Timeout(value = 20, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void anAliasBombIsBadFrontMatter() {
        StringBuilder fm = new StringBuilder("---\ntype: concept\na0: &a0 [x, x]\n");
        for (int i = 1; i <= 25; i++) {
            fm.append("a").append(i).append(": &a").append(i).append(" [*a").append(i - 1).append(", *a").append(i - 1)
                    .append("]\n");
        }
        Page p = PageParser.parse("a.md", fm + "---\nText.\n");
        assertThat(p.problems()).containsExactly("bad_front_matter");
        assertThat(p.frontMatter()).containsEntry("type", "concept");
    }

    @Test
    @Timeout(value = 20, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void aTenMegabyteLineOfTypedLinksParsesInLinearTime() {
        Page p = PageParser.parse("a.md", "---\ntype: concept\n---\n" + "[[source::w]] S. 1 ".repeat(500_000));
        assertThat(p.links()).hasSize(500_000).allSatisfy(l -> assertThat(l.trailing()).isEqualTo("S. 1"));
    }

    @Test
    void aLocatorEndsAtTheNextLink() {
        Page p = PageParser.parse("a.md", "- [[source::a]], S. 3; [[source::b]], S. 5\n");
        assertThat(p.links()).extracting(Link::trailing).containsExactly("S. 3;", "S. 5");
    }
}
