// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import io.github.otherfren.lexikant.Model.Graph;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class OntologyMonitor {
    private static final Logger LOG = LoggerFactory.getLogger(OntologyMonitor.class);
    record Snapshot(String wiki, Map<String, Ontology.Type> types, Map<String, Ontology.Predicate> predicates,
                    List<String> linkKeys, String plainLink, int pages, int edges, Map<String, Integer> findings) {}
    record Warning(String rule, String field, Object previous, Object current) {}
    private record Pair(String from, String to) {}

    private final String wiki;
    private final Path file;
    private boolean accept;
    private Snapshot baseline;
    private volatile List<Warning> warnings = List.of();
    private volatile List<Warning> hints = List.of();

    OntologyMonitor(Path wiki, Path dir, boolean accept) {
        this.wiki = wiki.toString();
        this.file = dir.resolve("ontology-baseline.json");
        this.accept = accept;
        if (!accept && Files.exists(file)) {
            try {
                Snapshot prior = StateFile.JSON.readValue(Files.readAllBytes(file), Snapshot.class);
                if (this.wiki.equals(prior.wiki)) baseline = prior;
                else LOG.warn("event=baseline_wiki_changed wiki={}", wiki);
            } catch (IOException | RuntimeException e) {
                LOG.warn("event=baseline_invalid file={}", file);
            }
        }
    }

    List<Warning> warnings() { return warnings; }
    List<Warning> hints() { return hints; }

    void published(Ontology ontology, Graph graph) {
        Map<String, Integer> counts = new TreeMap<>();
        graph.findings().forEach(f -> counts.merge(f.kind(), 1, Integer::sum));
        published(ontology, graph.nodes().size(), graph.edges().size(), counts, reciprocity(ontology, graph));
    }

    void published(Ontology ontology, int pages, int edges, Map<String, Integer> counts, List<Warning> suggestions) {
        try {
            Snapshot now = new Snapshot(wiki, ontology.types(), ontology.predicates(), ontology.linkKeys(),
                    ontology.plainLink(), pages, edges, counts);
            List<Warning> next = new ArrayList<>();
            for (String field : ontology.unknownFields()) {
                next.add(new Warning("unknown_field", field, null, "unrecognized"));
            }
            for (var p : ontology.predicates().values()) {
                if (p.sameType() && !p.from().isEmpty() && !p.to().isEmpty() && Collections.disjoint(p.from(), p.to())) {
                    next.add(new Warning("disjoint_same_type", p.name(), null, Map.of("from", p.from(), "to", p.to())));
                }
            }
            if (baseline != null) compare(baseline, now, next);
            report(next, warnings);
            report(suggestions, hints);
            warnings = List.copyOf(next);
            hints = List.copyOf(suggestions);
            if (accept || baseline == null || (next.isEmpty() && ontology.warning() == null)) {
                if (!now.equals(baseline)) StateFile.save(file, now);
                baseline = now;
                accept = false;
            }
        } catch (IOException | RuntimeException e) {
            LOG.error("event=baseline_failed file={}", file, e);
        }
    }

    private static void report(List<Warning> current, List<Warning> previous) {
        for (Warning w : current) {
            if (!previous.contains(w)) LOG.warn("event={} detail={}", w.rule, StateFile.JSON.writeValueAsString(w));
        }
    }

    static void compare(Snapshot old, Snapshot now, List<Warning> out) {
        old.types.keySet().stream().filter(k -> !now.types.containsKey(k))
                .forEach(k -> out.add(new Warning("type_removed", k, true, false)));
        changed(out, "link_keys", old.linkKeys, now.linkKeys);
        changed(out, "plain_link", old.plainLink, now.plainLink);
        old.predicates.forEach((name, p) -> {
            var n = now.predicates.get(name);
            if (n == null) {
                out.add(new Warning("predicate_removed", name, true, false));
                return;
            }
            changed(out, name + ".from", p.from(), n.from());
            changed(out, name + ".to", p.to(), n.to());
            lost(out, name + ".symmetric", p.symmetric(), n.symmetric());
            lost(out, name + ".same_type", p.sameType(), n.sameType());
            lost(out, name + ".locator", p.locator(), n.locator());
            lost(out, name + ".navigation", p.navigation(), n.navigation());
            lost(out, name + ".text", p.text(), n.text());
            lost(out, name + ".transitive", p.transitive(), n.transitive());
        });
        int drop = old.edges - now.edges;
        if (drop >= 20 && drop * 10L >= old.edges) {
            out.add(new Warning("edge_count_drop", "graph", Map.of("edges", old.edges, "pages", old.pages),
                    Map.of("edges", now.edges, "pages", now.pages)));
        }
        now.findings.forEach((kind, count) -> {
            int before = old.findings.getOrDefault(kind, 0);
            if (count - before >= 10 && count >= 2L * before) {
                out.add(new Warning("finding_increase", kind, before, count));
            }
        });
    }

    private static void changed(List<Warning> out, String field, Object before, Object after) {
        if (!before.equals(after)) out.add(new Warning("resolution_changed", field, before, after));
    }

    private static void lost(List<Warning> out, String field, boolean before, boolean after) {
        if (before && !after) out.add(new Warning("ontology_flag_lost", field, true, false));
    }

    private static List<Warning> reciprocity(Ontology ontology, Graph graph) {
        Map<String, Set<Pair>> pairs = new HashMap<>();
        for (var e : graph.edges()) {
            var p = ontology.predicates().get(e.predicate());
            if (p != null && !p.symmetric() && !e.src().equals(e.dst())) {
                pairs.computeIfAbsent(p.name(), k -> new HashSet<>()).add(new Pair(e.src(), e.dst()));
            }
        }
        List<Warning> hints = new ArrayList<>();
        pairs.forEach((name, links) -> {
            if (links.size() < 20) return;
            long both = links.stream().filter(p -> links.contains(new Pair(p.to, p.from))).count();
            if (both * 5 >= links.size() * 4L) {
                hints.add(new Warning("possible_symmetry", name, null, Map.of("reciprocal", both, "links", links.size())));
            }
        });
        return hints;
    }
}
