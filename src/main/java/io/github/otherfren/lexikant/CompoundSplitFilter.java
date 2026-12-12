// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedList;
import java.util.List;
import java.util.Set;
import org.apache.lucene.analysis.TokenFilter;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.analysis.tokenattributes.PositionIncrementAttribute;

// Adds the parts of a compound only when dictionary words cover it completely.
public final class CompoundSplitFilter extends TokenFilter {

    static final int MIN_WORD = 8;
    static final int MIN_PART = 4;
    static final int MAX_PART = 24;
    private static final List<String> LINKS = List.of("s", "es", "n", "en", "e");

    private final Set<String> dictionary;
    private final CharTermAttribute term = addAttribute(CharTermAttribute.class);
    private final PositionIncrementAttribute increment = addAttribute(PositionIncrementAttribute.class);
    private final Deque<String> pending = new ArrayDeque<>();
    private State original;

    public CompoundSplitFilter(TokenStream input, Set<String> dictionary) {
        super(input);
        this.dictionary = dictionary;
    }

    @Override
    public boolean incrementToken() throws IOException {
        if (!pending.isEmpty()) {
            restoreState(original);
            term.setEmpty().append(pending.poll());
            increment.setPositionIncrement(0);
            return true;
        }
        if (!input.incrementToken()) {
            return false;
        }
        List<String> parts = split(term.toString(), dictionary);
        if (!parts.isEmpty()) {
            pending.addAll(parts);
            original = captureState();
        }
        return true;
    }

    @Override
    public void reset() throws IOException {
        super.reset();
        pending.clear();
        original = null;
    }

    static List<String> split(String word, Set<String> dictionary) {
        int n = word.length();
        if (n < MIN_WORD || dictionary.isEmpty()) {
            return List.of();
        }
        // parts[k]: fewest parts covering word[0, k); start/end: the last part and its word without link
        int[] parts = new int[n + 1];
        int[] start = new int[n + 1];
        int[] end = new int[n + 1];
        Arrays.fill(parts, Integer.MAX_VALUE);
        parts[0] = 0;
        for (int i = 0; i < n; i++) {
            if (parts[i] == Integer.MAX_VALUE) {
                continue;
            }
            for (int j = i + MIN_PART; j <= Math.min(n, i + MAX_PART); j++) {
                if ((i == 0 && j == n) || !dictionary.contains(word.substring(i, j))) {
                    continue;
                }
                relax(parts, start, end, i, j, j);
                for (String link : LINKS) {
                    int k = j + link.length();
                    if (k < n && word.startsWith(link, j)) {
                        relax(parts, start, end, i, j, k);
                    }
                }
            }
        }
        if (parts[n] == Integer.MAX_VALUE) {
            return List.of();
        }
        LinkedList<String> out = new LinkedList<>();
        for (int k = n; k > 0; k = start[k]) {
            out.addFirst(word.substring(start[k], end[k]));
        }
        return List.copyOf(out);
    }

    // on a tie the longer last word wins, so kosten|rechnung beats kost+en|rechnung
    private static void relax(int[] parts, int[] start, int[] end, int i, int j, int k) {
        int n = parts[i] + 1;
        if (n < parts[k] || (n == parts[k] && j - i > end[k] - start[k])) {
            parts[k] = n;
            start[k] = i;
            end[k] = j;
        }
    }
}
