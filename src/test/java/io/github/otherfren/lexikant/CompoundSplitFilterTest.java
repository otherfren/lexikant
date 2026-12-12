// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.core.WhitespaceTokenizer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.analysis.tokenattributes.PositionIncrementAttribute;
import org.junit.jupiter.api.Test;

class CompoundSplitFilterTest {

    // each token as "term/positionIncrement"
    private static List<String> tokens(String text, Set<String> dictionary) throws IOException {
        WhitespaceTokenizer tokenizer = new WhitespaceTokenizer();
        tokenizer.setReader(new StringReader(text));
        List<String> out = new ArrayList<>();
        try (TokenStream ts = new CompoundSplitFilter(tokenizer, dictionary)) {
            CharTermAttribute term = ts.addAttribute(CharTermAttribute.class);
            PositionIncrementAttribute inc = ts.addAttribute(PositionIncrementAttribute.class);
            ts.reset();
            while (ts.incrementToken()) {
                out.add(term + "/" + inc.getPositionIncrement());
            }
            ts.end();
        }
        return out;
    }

    @Test
    void splitsAtALinkingElementAndKeepsTheOriginal() throws IOException {
        assertThat(tokens("die wissensdatenbank wächst", Set.of("wissen", "datenbank")))
                .containsExactly("die/1", "wissensdatenbank/1", "wissen/0", "datenbank/0", "wächst/1");
    }

    @Test
    void acceptsOnlyCompleteCovers() {
        assertThat(CompoundSplitFilter.split("geldmenge", Set.of("geld", "menge", "enge"))).containsExactly("geld", "menge");
        assertThat(CompoundSplitFilter.split("kartoffelsalat", Set.of("kartoffel", "sala"))).isEmpty();
        assertThat(CompoundSplitFilter.split("kartoffelsalat", Set.of("kartoffel"))).isEmpty();
    }

    @Test
    void prefersTheFewestParts() {
        assertThat(CompoundSplitFilter.split("datenbankwesen", Set.of("daten", "bank", "datenbank", "wesen")))
                .containsExactly("datenbank", "wesen");
    }

    @Test
    void prefersLongerWordsOverLinkingElements() {
        assertThat(CompoundSplitFilter.split("kostenrechnung", Set.of("kost", "kosten", "rechnung")))
                .containsExactly("kosten", "rechnung");
    }

    @Test
    void rejectsShortWordsShortPartsAndTrailingLinks() {
        assertThat(CompoundSplitFilter.split("bankgeld", Set.of("bank", "geld"))).containsExactly("bank", "geld");
        assertThat(CompoundSplitFilter.split("banküber", Set.of("bank", "über"))).containsExactly("bank", "über");
        assertThat(CompoundSplitFilter.split("bankzins", Set.of("bank", "zins"))).containsExactly("bank", "zins");
        assertThat(CompoundSplitFilter.split("geldbank", Set.of("geld"))).isEmpty();
        assertThat(CompoundSplitFilter.split("hausboot", Set.of("haus", "boot", "hausboot"))).containsExactly("haus", "boot");
        assertThat(CompoundSplitFilter.split("bankgeb", Set.of("bank", "geb"))).isEmpty();
        assertThat(CompoundSplitFilter.split("abcdwxyzab", Set.of("abc", "dwxyzab"))).isEmpty();
        assertThat(CompoundSplitFilter.split("bankgelden", Set.of("bank", "geld"))).isEmpty();
        assertThat(CompoundSplitFilter.split("datenbankdaten", Set.of())).isEmpty();
    }
}
