// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import io.github.otherfren.lexikant.LinkResolver.Resolution;
import io.github.otherfren.lexikant.Model.Edge;
import io.github.otherfren.lexikant.Model.Finding;
import io.github.otherfren.lexikant.Model.Graph;
import io.github.otherfren.lexikant.Model.Link;
import io.github.otherfren.lexikant.Model.Node;
import io.github.otherfren.lexikant.Model.Page;
import io.github.otherfren.lexikant.Ontology.Predicate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class GraphBuilder {

    private record EdgeKey(String src, String dst, String predicate, boolean header, String locator) {}

    private final Ontology ontology;
    private final Map<String, Node> nodes = new LinkedHashMap<>();
    private final Map<EdgeKey, Edge> edges = new LinkedHashMap<>();
    private final Set<Finding> findings = new LinkedHashSet<>();
    private LinkResolver resolver;

    private GraphBuilder(Ontology ontology) {
        this.ontology = ontology;
    }

    public static Graph build(List<Page> pages, Ontology ontology) {
        return new GraphBuilder(ontology).run(pages);
    }

    private Graph run(List<Page> pages) {
        Map<String, Map<String, List<String>>> headerLinks = new LinkedHashMap<>();
        for (Page p : pages) {
            Map<String, List<String>> links = new LinkedHashMap<>();
            nodes.put(p.path(), node(p, links));
            headerLinks.put(p.path(), links);
        }
        resolver = new LinkResolver(List.copyOf(nodes.values()), ontology.linkKeys());

        for (Page p : pages) {
            Node n = nodes.get(p.path());
            p.problems().forEach(problem -> finding(problem, p.path(), ""));
            checkSchema(n, p.frontMatter());
            headerLinks.get(p.path()).forEach((predicate, targets) ->
                    targets.forEach(t -> link(n, predicate, t, null, -1, true)));
            for (Link l : p.links()) {
                String predicate = l.predicate() == null ? ontology.plainLink() : l.predicate();
                if (l.predicate() != null && !ontology.predicates().containsKey(predicate)) {
                    finding("undeclared_predicate", p.path(), predicate);
                }
                link(n, predicate, l.target(), l.trailing(), l.section(), false);
            }
        }
        duplicates();
        orphans();
        return new Graph(List.copyOf(nodes.values()), List.copyOf(edges.values()), List.copyOf(findings));
    }

    record Reference(String predicate, String target, String trailing, int section, boolean header) {}
    record Parsed(Node node, List<Reference> references, List<Finding> findings) {}
    record Target(String path, String type, boolean matched) {}

    interface Lookup {
        Target find(String key, Set<String> allowed);
    }

    static Parsed parse(Page page, Ontology ontology) {
        GraphBuilder builder = new GraphBuilder(ontology);
        Map<String, List<String>> headers = new LinkedHashMap<>();
        Node node = builder.node(page, headers);
        page.problems().forEach(problem -> builder.finding(problem, page.path(), ""));
        builder.checkSchema(node, page.frontMatter());
        List<Reference> refs = new ArrayList<>();
        headers.forEach((key, names) -> names.forEach(name -> refs.add(new Reference(key, name, null, -1, true))));
        for (Link link : page.links()) {
            String predicate = link.predicate() == null ? ontology.plainLink() : link.predicate();
            if (link.predicate() != null && !ontology.predicates().containsKey(predicate)) {
                builder.finding("undeclared_predicate", page.path(), predicate);
            }
            refs.add(new Reference(predicate, link.target(), link.trailing(), link.section(), false));
        }
        return new Parsed(node, refs, List.copyOf(builder.findings));
    }

    static Graph resolved(Ontology ontology, String path, String type, List<Reference> refs, Lookup lookup) {
        GraphBuilder builder = new GraphBuilder(ontology);
        builder.resolve(path, type, refs, lookup);
        return new Graph(List.of(), List.copyOf(builder.edges.values()), List.copyOf(builder.findings));
    }

    private void resolve(String path, String type, List<Reference> refs, Lookup lookup) {
        for (Reference r : refs) {
            link(path, type, r.predicate(), r.target(), r.trailing(), r.section(), r.header(), lookup);
        }
    }

    private Node node(Page p, Map<String, List<String>> headerLinks) {
        Map<String, Object> fm = p.frontMatter();
        Map<String, List<String>> props = new LinkedHashMap<>();
        fm.forEach((key, value) -> {
            if (!ontology.predicates().containsKey(key)) {
                props.put(key, leaves(value));
                return;
            }
            List<String> targets = new ArrayList<>();
            List<String> rest = new ArrayList<>();
            split(value, 0, targets, rest);
            if (!targets.isEmpty()) {
                headerLinks.put(key, targets);
            }
            if (!rest.isEmpty()) {
                props.put(key, rest);
            }
        });
        String title = scalar(fm.get("title"));
        Object tags = fm.get("tags");
        return new Node(p.path(), p.stem(), scalar(fm.get("type")), title.isEmpty() ? p.stem() : title,
                scalar(fm.get("summary")), scalar(fm.get("lang")), leaves(fm.get("aliases")),
                tags instanceof String s ? Arrays.stream(s.split(",")).map(String::strip).filter(t -> !t.isEmpty()).toList()
                        : leaves(tags),
                Collections.unmodifiableMap(props), p.content(), p.sections());
    }

    // a leaf inside a nested list is YAML's reading of an unquoted [[X]]
    private static void split(Object value, int depth, List<String> targets, List<String> rest) {
        if (value instanceof List<?> list) {
            list.forEach(e -> split(e, depth + 1, targets, rest));
        } else if (value instanceof Map<?, ?> map) {
            map.values().forEach(e -> split(e, depth + 1, targets, rest));
        } else if (value != null && !value.toString().isBlank()) {
            String s = value.toString();
            if (depth >= 2) {
                addTarget(targets, PageParser.wikiLink(s, 0, s.length()).target());
            } else if (s.contains("[[")) {
                PageParser.wikiLinks(s).forEach(w -> addTarget(targets, w.target()));
            } else {
                rest.add(s.strip());
            }
        }
    }

    private static void addTarget(List<String> targets, String target) {
        if (!target.isEmpty()) {
            targets.add(target);
        }
    }

    private void link(Node node, String predicate, String target, String trailing, int section, boolean header) {
        link(node.path(), node.type(), predicate, target, trailing, section, header, (name, types) -> {
            Resolution r = resolver.resolve(name, types);
            return new Target(r.path(), r.path() == null ? null : nodes.get(r.path()).type(), !r.candidates().isEmpty());
        });
    }

    private void link(String path, String type, String predicate, String target, String trailing, int section, boolean header, Lookup lookup) {
        Predicate p = ontology.predicates().get(predicate);
        if (p != null && p.navigation()) {
            return;
        }
        Target r = lookup.find(target, p == null ? Set.of() : p.to());
        if (r.path() == null) {
            finding(!r.matched() ? "dangling_link" : "ambiguous_link", path, predicate + " -> " + target);
            return;
        }
        if (r.path().equals(path)) {
            return;
        }
        if (p != null) {
            String detail = predicate + " -> " + target + " (" + type + " -> " + r.type() + ")";
            if (!p.from().isEmpty() && !p.from().contains(type)) {
                finding("from_violation", path, detail);
            }
            if (!p.to().isEmpty() && !p.to().contains(r.type())) {
                finding("to_violation", path, detail);
            }
            if (p.sameType() && !type.equals(r.type())) {
                finding("same_type_violation", path, detail);
            }
        }
        String locator = p != null && p.locator() ? trailing : null;
        String a = path;
        String b = r.path();
        if (p != null && p.symmetric() && a.compareTo(b) > 0) {
            a = r.path();
            b = path;
        }
        edges.putIfAbsent(new EdgeKey(a, b, predicate, header, locator), new Edge(a, b, predicate, locator, section, header));
    }

    private void checkSchema(Node n, Map<String, Object> fm) {
        String type = n.type();
        if (!type.isEmpty() && !ontology.types().containsKey(type)) {
            finding("undeclared_type", n.path(), type);
        }
        for (String key : ontology.requiredFor(type)) {
            if (leaves(fm.get(key)).isEmpty()) {
                finding("missing_required", n.path(), fm.containsKey(key) ? key + " (empty)" : key);
            }
        }
        for (String key : fm.keySet()) {
            if (!ontology.allowsKey(type, key)) {
                finding("undeclared_key", n.path(), key);
            }
        }
        ontology.enums().forEach((key, allowed) -> {
            for (String v : leaves(fm.get(key))) {
                if (!allowed.contains(v)) {
                    finding("invalid_enum", n.path(), key + "=" + v);
                }
            }
        });
        // a predicate key's props are the values that were not links
        for (String key : fm.keySet()) {
            Predicate p = ontology.predicates().get(key);
            if (p != null && !p.text() && !p.navigation()) {
                n.props().getOrDefault(key, List.of()).forEach(v -> finding("text_relation", n.path(), key + "=" + v));
            }
        }
    }

    private void duplicates() {
        Map<String, List<Node>> byTitle = new LinkedHashMap<>();
        Map<String, List<Node>> byStem = new LinkedHashMap<>();
        for (Node n : nodes.values()) {
            byTitle.computeIfAbsent(LinkResolver.normalize(n.title()), k -> new ArrayList<>()).add(n);
            byStem.computeIfAbsent(n.stem(), k -> new ArrayList<>()).add(n);
        }
        byTitle.values().stream().filter(l -> l.size() > 1).flatMap(List::stream)
                .forEach(n -> finding("duplicate_title", n.path(), n.title()));
        byStem.values().stream().filter(l -> l.size() > 1).flatMap(List::stream)
                .forEach(n -> finding("duplicate_stem", n.path(), n.stem()));

        // name -> page -> whether the name is that page's title; title pairs are duplicate_title already
        Map<String, Map<String, Boolean>> byName = new LinkedHashMap<>();
        for (Node n : nodes.values()) {
            byName.computeIfAbsent(LinkResolver.normalize(n.title()), k -> new LinkedHashMap<>()).put(n.path(), true);
            for (String a : n.aliases()) {
                String k = LinkResolver.normalize(a);
                if (!k.isEmpty()) {
                    byName.computeIfAbsent(k, x -> new LinkedHashMap<>()).putIfAbsent(n.path(), false);
                }
            }
        }
        byName.forEach((name, carriers) -> carriers.forEach((path, title) -> {
            if (carriers.entrySet().stream().anyMatch(o -> !o.getKey().equals(path) && !(title && o.getValue()))) {
                finding("duplicate_name", path, name);
            }
        }));
    }

    private void orphans() {
        Set<String> linked = new HashSet<>();
        for (Edge e : edges.values()) {
            linked.add(e.dst());
            Predicate p = ontology.predicates().get(e.predicate());
            if (p != null && p.symmetric()) {
                linked.add(e.src());
            }
        }
        nodes.values().stream().filter(n -> !n.type().equals("meta") && !linked.contains(n.path()))
                .forEach(n -> finding("orphan", n.path(), ""));
    }

    private void finding(String kind, String path, String detail) {
        findings.add(new Finding(kind, path, detail));
    }

    private static String scalar(Object value) {
        return String.join(", ", leaves(value));
    }

    private static List<String> leaves(Object value) {
        List<String> out = new ArrayList<>();
        collect(value, out);
        return List.copyOf(out);
    }

    private static void collect(Object value, List<String> out) {
        if (value instanceof List<?> list) {
            list.forEach(e -> collect(e, out));
        } else if (value instanceof Map<?, ?> map) {
            map.values().forEach(e -> collect(e, out));
        } else if (value != null && !value.toString().isBlank()) {
            out.add(value.toString().strip());
        }
    }
}
