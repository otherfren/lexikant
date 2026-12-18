// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import io.github.otherfren.lexikant.Model.Link;
import io.github.otherfren.lexikant.Model.Page;
import io.github.otherfren.lexikant.Model.Section;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.representer.Representer;
import org.yaml.snakeyaml.resolver.Resolver;

public final class PageParser {

    // start/end span the whole [[...]] in the scanned string
    record WikiLink(String predicate, String target, String display, int start, int end) {
        String rendered() {
            return display != null ? display : target;
        }
    }

    private static final class StringsOnly extends Resolver {
        @Override
        protected void addImplicitResolvers() {}
    }

    static final int MAX_VALUES = 10_000;
    static final int MAX_LOCATOR = 200;

    private PageParser() {}

    public static Page parse(String path, String content) {
        String text = content.replace("\r\n", "\n");
        if (text.startsWith("﻿")) {
            text = text.substring(1);
        }
        List<String> lines = List.of(text.split("\n", -1));
        List<String> problems = new ArrayList<>();
        Map<String, Object> fm = new LinkedHashMap<>();
        int bodyStart = 0;
        int close = frontMatterEnd(lines);
        if (close < 0) {
            problems.add("no_front_matter");
        } else {
            List<String> block = lines.subList(1, close);
            long started = ImportTiming.start();
            try {
                Object root = yaml().load(String.join("\n", block));
                if (root instanceof Map<?, ?> m) {
                    int[] budget = {MAX_VALUES};
                    m.forEach((k, v) -> fm.put(String.valueOf(k), plain(v, budget)));
                } else if (root != null) {
                    throw new YAMLException("front matter is not a mapping");
                }
            } catch (YAMLException e) {
                problems.add("bad_front_matter");
                fm.clear();
                fm.putAll(lineBased(block));
            } finally {
                ImportTiming.YAML.finish(started);
            }
            bodyStart = close + 1;
        }

        String file = path.substring(path.lastIndexOf('/') + 1);
        String stem = file.endsWith(".md") ? file.substring(0, file.length() - 3) : file;
        Body body = body(lines.subList(bodyStart, lines.size()));
        return new Page(path, stem, fm, content, body.sections, body.links, List.copyOf(problems));
    }

    static List<WikiLink> wikiLinks(String s) {
        List<WikiLink> out = new ArrayList<>();
        int from = 0;
        while (true) {
            int open = s.indexOf("[[", from);
            if (open < 0) {
                return out;
            }
            int end = s.indexOf("]]", open + 2);
            if (end < 0) {
                return out;
            }
            out.add(wikiLink(s.substring(open + 2, end), open, end + 2));
            from = end + 2;
        }
    }

    static WikiLink wikiLink(String inner, int start, int end) {
        String display = null;
        int bar = inner.indexOf('|');
        if (bar >= 0) {
            display = inner.substring(bar + 1).trim();
            inner = inner.substring(0, bar);
        }
        String predicate = null;
        int sep = inner.indexOf("::");
        if (sep >= 0) {
            predicate = inner.substring(0, sep).trim();
            inner = inner.substring(sep + 2);
        }
        int hash = inner.indexOf('#');
        String target = (hash >= 0 ? inner.substring(0, hash) : inner).trim();
        if (target.isEmpty() && display == null) {
            display = inner.trim();
        }
        return new WikiLink(predicate, target, display, start, end);
    }

    private static Yaml yaml() {
        LoaderOptions lo = new LoaderOptions();
        DumperOptions dumper = new DumperOptions();
        return new Yaml(new SafeConstructor(lo), new Representer(dumper), dumper, lo, new StringsOnly());
    }

    private static int frontMatterEnd(List<String> lines) {
        if (lines.isEmpty() || !lines.get(0).stripTrailing().equals("---")) {
            return -1;
        }
        for (int i = 1; i < lines.size(); i++) {
            if (lines.get(i).stripTrailing().equals("---")) {
                return i;
            }
        }
        return -1;
    }

    // explicit tags like !!int still construct non-strings; the budget stops aliases expanding into a tree bomb
    private static Object plain(Object v, int[] budget) {
        if (--budget[0] < 0) {
            throw new YAMLException("front matter has more than " + MAX_VALUES + " values");
        }
        if (v == null) {
            return "";
        }
        if (v instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            list.forEach(x -> out.add(plain(x, budget)));
            return List.copyOf(out);
        }
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, x) -> out.put(String.valueOf(k), plain(x, budget)));
            return out;
        }
        return String.valueOf(v);
    }

    private static Map<String, Object> lineBased(List<String> block) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String line : block) {
            int colon = line.indexOf(':');
            if (colon <= 0 || Character.isWhitespace(line.charAt(0)) || line.startsWith("-") || line.startsWith("#")) {
                continue;
            }
            String value = line.substring(colon + 1).trim();
            if (value.length() >= 2 && (value.charAt(0) == '"' || value.charAt(0) == '\'')
                    && value.charAt(value.length() - 1) == value.charAt(0)) {
                value = value.substring(1, value.length() - 1);
            }
            out.put(line.substring(0, colon).trim(), value);
        }
        return out;
    }

    private record Body(List<Section> sections, List<Link> links) {}

    private static Body body(List<String> lines) {
        List<Section> sections = new ArrayList<>();
        List<Link> links = new ArrayList<>();
        int ord = 0;
        String heading = "";
        List<String> text = new ArrayList<>();
        boolean titleSeen = false;
        String fence = null;
        for (String line : lines) {
            String stripped = line.stripLeading();
            if (fence != null) {
                text.add(line);
                if (stripped.startsWith(fence) && stripped.substring(fence.length()).replace(fence.substring(0, 1), "").isBlank()) {
                    fence = null;
                }
                continue;
            }
            String opener = fenceOpener(stripped);
            if (opener != null) {
                fence = opener;
                text.add(line);
                continue;
            }
            if (line.startsWith("## ")) {
                addSection(sections, ord, heading, text);
                ord++;
                heading = render(line.substring(3).trim(), links, ord);
                text = new ArrayList<>();
                continue;
            }
            if (ord == 0 && !titleSeen && line.startsWith("# ")) {
                titleSeen = true;
                continue;
            }
            text.add(render(line, links, ord));
        }
        addSection(sections, ord, heading, text);
        return new Body(List.copyOf(sections), List.copyOf(links));
    }

    private static void addSection(List<Section> sections, int ord, String heading, List<String> text) {
        String joined = String.join("\n", text).trim();
        if (!joined.isEmpty()) {
            sections.add(new Section(ord, heading, joined));
        }
    }

    private static String fenceOpener(String stripped) {
        for (char c : new char[] {'`', '~'}) {
            int n = 0;
            while (n < stripped.length() && stripped.charAt(n) == c) {
                n++;
            }
            if (n >= 3) {
                return String.valueOf(c).repeat(n);
            }
        }
        return null;
    }

    // renders links outside inline code as text and collects them
    private static String render(String line, List<Link> links, int ord) {
        StringBuilder out = new StringBuilder();
        Runs runs = null;
        int i = 0;
        while (i < line.length()) {
            char c = line.charAt(i);
            if (c == '`') {
                int run = runLength(line, i, '`');
                if (runs == null) {
                    runs = new Runs(line);
                }
                int closing = runs.next(i + run, run);
                if (closing >= 0) {
                    out.append(line, i, closing + run);
                    i = closing + run;
                } else {
                    out.append(line, i, i + run);
                    i += run;
                }
                continue;
            }
            if (line.startsWith("[[", i)) {
                int end = line.indexOf("]]", i + 2);
                if (end < 0) {
                    out.append(line, i, line.length());
                    break;
                }
                WikiLink w = wikiLink(line.substring(i + 2, end), i, end + 2);
                out.append(w.rendered());
                if (!w.target().isEmpty()) {
                    links.add(new Link(w.predicate(), w.target(), w.predicate() == null ? null : trailing(line, end + 2), ord));
                }
                i = end + 2;
                continue;
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    private static int runLength(String s, int at, char c) {
        int n = 0;
        while (at + n < s.length() && s.charAt(at + n) == c) {
            n++;
        }
        return n;
    }

    // backtick runs by length, so finding a closing run does not rescan the line
    private static final class Runs {
        private final Map<Integer, ArrayDeque<Integer>> starts = new HashMap<>();

        Runs(String s) {
            for (int i = 0; i < s.length(); ) {
                if (s.charAt(i) == '`') {
                    int n = runLength(s, i, '`');
                    starts.computeIfAbsent(n, k -> new ArrayDeque<>()).add(i);
                    i += n;
                } else {
                    i++;
                }
            }
        }

        // callers ask with growing from
        int next(int from, int len) {
            ArrayDeque<Integer> q = starts.get(len);
            if (q == null) {
                return -1;
            }
            while (!q.isEmpty() && q.peekFirst() < from) {
                q.pollFirst();
            }
            return q.isEmpty() ? -1 : q.peekFirst();
        }
    }

    // the locator ends at the next link
    private static String trailing(String line, int from) {
        int next = line.indexOf("[[", from);
        String rest = line.substring(from, Math.min(next < 0 ? line.length() : next, from + MAX_LOCATOR));
        int i = 0;
        while (i < rest.length() && (Character.isWhitespace(rest.charAt(i)) || ",;:".indexOf(rest.charAt(i)) >= 0)) {
            i++;
        }
        String t = rest.substring(i).stripTrailing();
        return t.isEmpty() ? null : t;
    }
}
