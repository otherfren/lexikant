// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ScalingBenchmarkTest {

    @Test
    void fingerprintPreservesMultiplicityAndIgnoresTraversalOrder() throws Exception {
        String digest = ScalingBenchmark.fingerprint(Stream.of("Αθηνά", "東京", "Αθηνά"));
        assertThat(digest).isEqualTo(ScalingBenchmark.fingerprint(Stream.of("東京", "Αθηνά", "Αθηνά")))
                .isNotEqualTo(ScalingBenchmark.fingerprint(Stream.of("東京", "Αθηνά")));
    }

    @Test
    void refusesExistingOutputAndNestedOutput(@TempDir Path root) throws Exception {
        Path wiki = Files.createDirectory(root.resolve("wiki"));
        Path data = Files.createDirectory(root.resolve("data"));
        Path marker = Files.writeString(data.resolve("graph.mv.db"), "keep");
        assertThatThrownBy(() -> ScalingBenchmark.main(new String[]{wiki.toString(), data.toString(), "test"}))
                .isInstanceOf(FileAlreadyExistsException.class);
        assertThat(Files.readString(marker)).isEqualTo("keep");
        Path nested = wiki.resolve("nested");
        assertThatThrownBy(() -> ScalingBenchmark.main(new String[]{wiki.toString(), nested.toString(), "test"}))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(nested).doesNotExist();
    }

    @Test
    void multilingualNamesRemainDistinctAndAmbiguitiesCanBeNarrowed(@TempDir Path wiki) throws Exception {
        Files.writeString(wiki.resolve("a.md"), """
                ---
                type: person
                title: Αθηνά
                aliases: [Athena, Athéna, أثينا, אתנה]
                ---
                [[東京]]
                """);
        Files.writeString(wiki.resolve("b.md"), """
                ---
                type: concept
                title: 東京
                aliases: [Athena]
                ---
                [[Athena]]
                """);
        Ontology ontology = OntologyTest.fixture();
        var graph = GraphBuilder.build(VaultReader.read(wiki), ontology);
        var resolver = new LinkResolver(graph.nodes(), ontology.linkKeys());
        for (String name : java.util.List.of("Αθηνά", "Athe\u0301na", "أثينا", "אתנה")) {
            assertThat(resolver.resolve(name).path()).isEqualTo("a.md");
        }
        assertThat(resolver.resolve("Athena").candidates()).hasSize(2);
        assertThat(resolver.resolve("Athena").path()).isNull();
        assertThat(resolver.resolve("Athena", java.util.Set.of("person")).path()).isEqualTo("a.md");
        assertThat(graph.edges()).extracting(Model.Edge::dst).containsExactly("b.md");
        assertThat(graph.findings()).extracting(Model.Finding::kind).contains("ambiguous_link");
    }
}
