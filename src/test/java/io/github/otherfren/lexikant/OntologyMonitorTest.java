// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.otherfren.lexikant.OntologyMonitor.Snapshot;
import io.github.otherfren.lexikant.OntologyMonitor.Warning;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OntologyMonitorTest {
    @TempDir Path dir;

    @Test
    void baselineSurvivesFailedSwapRestartAndRepeatedWarnings() throws Exception {
        Path wiki = dir.resolve("wiki");
        FixtureWiki.writeTo(wiki);
        String original = Files.readString(Path.of("src/test/resources/ontology.yaml"));
        Path file = dir.resolve("ontology.yaml");
        Path reference = dir.resolve("ontology-baseline.json");
        try (var engine = Engine.open(wiki, OntologyTest.fixture(), dir.resolve("db"), null)) {
            engine.monitorOntology(dir, false);
            assertThat(engine.rebuild()).isTrue();
            String saved = Files.readString(reference);
            Files.writeString(file, original.replace("locator: true", "locator: false"));
            assertThat(engine.loadOntology(file)).isTrue();
            engine.beforeSwap = graph -> { throw new IllegalStateException("test"); };
            assertThat(engine.rebuild()).isFalse();
            assertThat(engine.warnings()).isEmpty();
            engine.beforeSwap = graph -> {};
            for (int i = 0; i < 2; i++) {
                assertThat(engine.rebuild()).isTrue();
                assertThat(engine.warnings()).extracting(Warning::field).contains("source.locator");
                assertThat(Files.readString(reference)).isEqualTo(saved);
            }
            assertThat(StateFile.JSON.writeValueAsString(new Tools(engine).health(Map.of())))
                    .contains("ontology_warnings", "source.locator", "ontology_flag_lost");
        }
        var changed = Ontology.load(file);
        var monitor = new OntologyMonitor(wiki, dir, false);
        monitor.published(changed, FixtureWiki.graph());
        assertThat(monitor.warnings()).extracting(Warning::field).contains("source.locator");
        monitor.published(Ontology.parse("# comment\n" + original.replace("to: [work], locator: true",
                "locator: true, to: [work]")), FixtureWiki.graph());
        assertThat(monitor.warnings()).isEmpty();
        new OntologyMonitor(wiki, dir, true).published(changed, FixtureWiki.graph());
        var accepted = new OntologyMonitor(wiki, dir, false);
        accepted.published(changed, FixtureWiki.graph());
        assertThat(accepted.warnings()).isEmpty();
    }

    private Snapshot snapshot(int edges, int count) {
        return new Snapshot("wiki", Map.of(), Map.of(), List.of("title"), "links", 40, edges,
                Map.of("unknown", count));
    }

    @Test
    void thresholdsRequireBothRelativeAndAbsoluteChanges() {
        var warnings = new ArrayList<Warning>();
        OntologyMonitor.compare(snapshot(200, 0), snapshot(181, 9), warnings);
        OntologyMonitor.compare(snapshot(201, 11), snapshot(181, 21), warnings);
        assertThat(warnings).isEmpty();
        OntologyMonitor.compare(snapshot(200, 0), snapshot(180, 10), warnings);
        assertThat(warnings).extracting(Warning::rule).containsExactly("edge_count_drop", "finding_increase");
    }

    @Test
    void schemaChecksAndSymmetryHintsAreSeparate() {
        String header = "version: 1\ntypes: {a: {}, b: {}}\n";
        assertThatThrownBy(() -> Ontology.parse(header + "version: 1")).isInstanceOf(Ontology.Invalid.class);
        assertThatThrownBy(() -> Ontology.parse(header + "predicates: {p: {text: 'true'}}"))
                .isInstanceOf(Ontology.Invalid.class);
        var ontology = Ontology.parse(header + "predicates: {p: {from: [a], to: [b], same_type: true, symetric: true}}");
        var edges = new ArrayList<Model.Edge>();
        for (int i = 1; i <= 10; i++) {
            edges.add(new Model.Edge("root", "p" + i, "p", null, 0, false));
            edges.add(new Model.Edge("p" + i, "root", "p", null, 0, false));
        }
        var monitor = new OntologyMonitor(dir, dir, false);
        monitor.published(ontology, new Model.Graph(List.of(), edges, List.of()));
        assertThat(monitor.warnings()).extracting(Warning::rule).containsExactly("unknown_field", "disjoint_same_type");
        assertThat(monitor.hints()).extracting(Warning::rule).containsExactly("possible_symmetry");
    }
}
