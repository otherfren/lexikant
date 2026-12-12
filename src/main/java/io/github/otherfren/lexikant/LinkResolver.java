// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import io.github.otherfren.lexikant.Model.Node;
import java.text.Normalizer;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

public final class LinkResolver {

    // key is how the name matched: path, title, alias or stem
    public record Candidate(String path, String key) {}

    // path null: unbound; then no candidates means dangling, several mean ambiguous
    public record Resolution(String path, List<Candidate> candidates) {}

    private final List<String> linkKeys;
    private final Map<String, String> typeOf = new HashMap<>();
    private final Map<String, Map<String, Set<String>>> index = new HashMap<>();

    public LinkResolver(List<Node> nodes, List<String> linkKeys) {
        this.linkKeys = List.copyOf(linkKeys);
        for (Node n : nodes) {
            typeOf.put(n.path(), n.type());
            add("path", n.path(), n.path());
            add("path", n.path().endsWith(".md") ? n.path().substring(0, n.path().length() - 3) : n.path(), n.path());
            add("title", n.title(), n.path());
            n.aliases().forEach(a -> add("alias", a, n.path()));
            add("stem", n.stem(), n.path());
        }
    }

    public static String normalize(String name) {
        return Normalizer.normalize(name.strip().replaceAll("\\s+", " "), Normalizer.Form.NFC);
    }

    public Resolution resolve(String name) {
        return resolve(name, Set.of());
    }

    public Resolution resolve(String name, Set<String> toTypes) {
        String n = normalize(name);
        Set<String> byPath = lookup("path", n);
        if (!byPath.isEmpty()) {
            String p = byPath.iterator().next();
            return new Resolution(p, List.of(new Candidate(p, "path")));
        }
        for (String key : linkKeys) {
            Set<String> hits = lookup(key, n);
            if (hits.isEmpty()) {
                continue;
            }
            List<Candidate> candidates = hits.stream().map(p -> new Candidate(p, key)).toList();
            if (hits.size() == 1) {
                return new Resolution(hits.iterator().next(), candidates);
            }
            return new Resolution(narrow(hits, typeOf::get, toTypes), candidates);
        }
        return new Resolution(null, List.of());
    }

    // the one hit whose type toTypes allows, else null
    static <T> T narrow(Collection<T> hits, Function<T, String> type, Set<String> toTypes) {
        List<T> allowed = hits.stream().filter(h -> toTypes.contains(type.apply(h))).toList();
        return allowed.size() == 1 ? allowed.get(0) : null;
    }

    private void add(String key, String name, String path) {
        if (name == null || name.isBlank()) {
            return;
        }
        index.computeIfAbsent(key, k -> new HashMap<>())
                .computeIfAbsent(normalize(name), k -> new LinkedHashSet<>())
                .add(path);
    }

    private Set<String> lookup(String key, String normalized) {
        return index.getOrDefault(key, Map.of()).getOrDefault(normalized, Set.of());
    }
}
