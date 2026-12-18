// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import io.github.otherfren.lexikant.SearchIndex.Filter;
import io.github.otherfren.lexikant.SearchIndex.Hit;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EngineTest {

    @TempDir
    Path tmp;

    private Path wiki;
    private Path data;
    private Engine engine;

    @BeforeEach
    void setUp() throws IOException {
        wiki = tmp.resolve("wiki");
        data = tmp.resolve("data");
        FixtureWiki.writeTo(wiki);
        engine = Engine.open(wiki, OntologyTest.fixture(), data, null);
    }

    @AfterEach
    void tearDown() throws IOException {
        Files.setPosixFilePermissions(wiki.resolve("begriffe"), PosixFilePermissions.fromString("rwx------"));
        engine.close();
    }

    private List<String> search(String query) {
        return engine.read(s -> s.index().search(query, Filter.NONE, 0, 10)).hits().stream().map(Hit::path).toList();
    }

    private String content(String path) {
        return engine.read(s -> s.store().get(path).map(H2Store.PageView::content).orElse(null));
    }

    @Test
    void answersOnlyAfterTheFirstBuild() {
        assertThat(engine.status().state()).isEqualTo("building");
        assertThatThrownBy(() -> search("Datenbank")).isInstanceOf(Engine.Building.class);

        assertThat(engine.rebuild()).isTrue();

        assertThat(search("Datenbank")).first().isEqualTo("begriffe/norm.md");
        assertThat(content("begriffe/norm.md")).contains("Regel des Handelns");
        Engine.Status st = engine.status();
        assertThat(st.state()).isEqualTo("ready");
        assertThat(st.pages()).isEqualTo(9);
        assertThat(st.edges()).isPositive();
        assertThat(st.findings()).isNotNegative();
        assertThat(st.lang()).isEqualTo("de");
        assertThat(st.pagesLang()).isEqualTo("de");
        assertThat(st.builtAt()).isNotNull();
        assertThat(st.buildMs()).isNotNegative();
        assertThat(st.error()).isNull();
    }

    @Test
    void aChangedFileChangesBothStores() throws IOException {
        engine.rebuild();
        Path besitz = wiki.resolve("begriffe/besitz.md");
        Files.writeString(besitz, Files.readString(besitz).replace("tatsächliche Herrschaft", "Zauberwort"));
        Files.delete(wiki.resolve("begriffe/norm.md"));

        assertThat(engine.rebuild()).isTrue();

        assertThat(search("Zauberwort")).containsExactly("begriffe/besitz.md");
        assertThat(content("begriffe/besitz.md")).contains("Zauberwort");
        assertThat(search("Datenbank")).doesNotContain("begriffe/norm.md");
        assertThat(content("begriffe/norm.md")).isNull();
        assertThat(engine.status().pages()).isEqualTo(8);
    }

    @Test
    void anUnreadableWikiKeepsTheOldAnswers() throws IOException {
        engine.rebuild();
        Files.setPosixFilePermissions(wiki.resolve("begriffe"), PosixFilePermissions.fromString("---------"));
        assumeFalse(Files.isReadable(wiki.resolve("begriffe")), "running as root");

        assertThat(engine.rebuild()).isFalse();

        assertThat(search("Datenbank")).first().isEqualTo("begriffe/norm.md");
        Engine.Status st = engine.status();
        assertThat(st.state()).isEqualTo("ready");
        assertThat(st.pages()).isEqualTo(9);
        assertThat(st.error()).contains("begriffe");
    }

    @Test
    void aFailureAfterBothStoresArePreparedKeepsBothOld() throws IOException {
        engine.rebuild();
        Path besitz = wiki.resolve("begriffe/besitz.md");
        Files.writeString(besitz, Files.readString(besitz).replace("tatsächliche Herrschaft", "Zauberwort"));
        engine.beforeSwap = g -> {
            throw new IllegalStateException("injected");
        };

        assertThat(engine.rebuild()).isFalse();

        assertThat(search("Zauberwort")).isEmpty();
        assertThat(content("begriffe/besitz.md")).doesNotContain("Zauberwort");
        assertThat(engine.status().error()).contains("injected");

        engine.beforeSwap = g -> {};
        assertThat(engine.rebuild()).isTrue();
        assertThat(search("Zauberwort")).containsExactly("begriffe/besitz.md");
        assertThat(content("begriffe/besitz.md")).contains("Zauberwort");
        assertThat(engine.status().error()).isNull();
    }

    @Test
    void aFailedIndexCommitAfterTheGraphSwapKeepsBothOld() throws IOException {
        engine.rebuild();
        Path besitz = wiki.resolve("begriffe/besitz.md");
        Files.writeString(besitz, Files.readString(besitz).replace("tatsächliche Herrschaft", "Zauberwort"));
        Path index = data.resolve("index");
        engine.beforeSwap = g -> {
            try {
                Files.setPosixFilePermissions(index, PosixFilePermissions.fromString("r-x------"));
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        };
        boolean rebuilt;
        try {
            rebuilt = engine.rebuild();
        } finally {
            Files.setPosixFilePermissions(index, PosixFilePermissions.fromString("rwx------"));
        }
        assumeFalse(rebuilt && System.getProperty("user.name").equals("root"), "running as root");

        assertThat(rebuilt).isFalse();
        assertThat(engine.status().state()).isEqualTo("ready");
        assertThat(engine.status().error()).contains("index commit failed");
        assertThat(search("Zauberwort")).isEmpty();
        assertThat(content("begriffe/besitz.md")).doesNotContain("Zauberwort");
        assertThat(search("Datenbank")).first().isEqualTo("begriffe/norm.md");

        engine.beforeSwap = g -> {};
        assertThat(engine.rebuild()).isTrue();
        assertThat(search("Zauberwort")).containsExactly("begriffe/besitz.md");
        assertThat(content("begriffe/besitz.md")).contains("Zauberwort");
    }

    @Test
    void aFailureInsideTheSwapReleasesThePreparedIndex() throws IOException {
        engine.rebuild();
        engine.beforeSwap = g -> {
            throw new IllegalStateException("injected");
        };
        assertThat(engine.rebuild()).isFalse();
        engine.beforeSwap = g -> {};
        assertThat(engine.rebuild()).isTrue();
        assertThat(engine.status().error()).isNull();
    }

    @Test
    void languageComesFromTheFlagElseThePages() throws IOException {
        engine.close();
        engine = Engine.open(wiki, OntologyTest.fixture(), data, "en");
        engine.rebuild();
        assertThat(engine.status().lang()).isEqualTo("en");
        engine.close();

        for (var e : FixtureWiki.PAGES.entrySet()) {
            Files.writeString(wiki.resolve(e.getKey()), e.getValue().replace("lang: de", "lang: fr"));
        }
        engine = Engine.open(wiki, OntologyTest.fixture(), data, null);
        engine.rebuild();
        assertThat(engine.status().lang()).isEqualTo("de");
        assertThat(engine.status().pagesLang()).isEqualTo("fr");
    }

    @Test
    void aBrokenGraphIsQuarantinedAndRebuilt() throws IOException {
        engine.rebuild();
        engine.close();
        Files.writeString(data.resolve("keep.txt"), "preserve");
        Files.write(data.resolve("graph.mv.db"), new byte[] {1, 2, 3, 4, 5, 6, 7, 8});

        engine = Engine.open(wiki, OntologyTest.fixture(), data, null);
        assertThat(Files.readString(data.resolve("keep.txt"))).isEqualTo("preserve");
        try (var files = Files.list(data)) {
            assertThat(files.anyMatch(f -> f.getFileName().toString().startsWith("graph.corrupt-"))).isTrue();
        }

        assertThat(engine.rebuild()).isTrue();
        assertThat(search("Datenbank")).first().isEqualTo("begriffe/norm.md");
    }

    private String boundTo(String name) {
        return engine.read(s -> s.store().resolve(name).path());
    }

    private List<String> findingPaths(String kind) {
        return engine.read(s -> s.store().findings(kind, 100)).stream()
                .flatMap(g -> g.items().stream()).map(i -> i.path() + " " + i.detail()).toList();
    }

    @Test
    void aReloadedOntologyTakesEffectWithTheNextRebuildAndABadOneIsReportedAndSurvived() throws IOException {
        Path original = Path.of("src/test/resources/ontology.yaml");
        Path file = Files.copy(original, tmp.resolve("ontology.yaml"));
        engine.rebuild();
        assertThat(findingPaths("undeclared_key")).isEmpty();
        assertThat(boundTo("Property")).isEqualTo("begriffe/eigentum.md");

        Files.writeString(file, Files.readString(original).replace("properties: [born, died]", "properties: [died]")
                .replace("link_keys: [title, alias, stem]", "link_keys: [title, stem]"));
        assertThat(engine.loadOntology(file)).isTrue();
        assertThat(engine.status().ontologyError()).isNull();
        assertThat(engine.rebuild()).isTrue();
        assertThat(findingPaths("undeclared_key")).containsExactly("personen/rothbard.md born");
        assertThat(boundTo("Property")).isNull();
        assertThat(engine.ontology().types().get("person").properties()).containsExactly("died");

        Files.writeString(file, "version: 2\ntypes: {a: {}}\n");
        assertThat(engine.loadOntology(file)).isFalse();
        assertThat(engine.status().ontologyError()).contains("version");
        assertThat(engine.rebuild()).isTrue();
        assertThat(findingPaths("undeclared_key")).containsExactly("personen/rothbard.md born");

        Files.delete(file);
        assertThat(engine.loadOntology(file)).isFalse();
        assertThat(engine.status().ontologyError()).contains("NoSuchFileException");

        Files.copy(original, file);
        assertThat(engine.loadOntology(file)).isTrue();
        assertThat(engine.status().ontologyError()).isNull();
        assertThat(engine.rebuild()).isTrue();
        assertThat(findingPaths("undeclared_key")).isEmpty();
        assertThat(boundTo("Property")).isEqualTo("begriffe/eigentum.md");
    }

    private static List<String> loggedLines(Runnable action) {
        java.io.PrintStream err = System.err;
        java.io.ByteArrayOutputStream captured = new java.io.ByteArrayOutputStream();
        System.setErr(new java.io.PrintStream(captured, true, java.nio.charset.StandardCharsets.UTF_8));
        try {
            action.run();
        } finally {
            System.setErr(err);
        }
        return captured.toString(java.nio.charset.StandardCharsets.UTF_8).lines().toList();
    }

    @Test
    void anOntologyWithoutPredicateFlagsWarnsOnEachLoadUntilACorrectedOneIsLoaded() throws IOException {
        assertThat(engine.status().ontologyWarning()).isNull();
        Path file = Files.writeString(tmp.resolve("ontology.yaml"), OntologyTest.UNFLAGGED);

        List<String> lines = loggedLines(() -> assertThat(engine.loadOntology(file)).isTrue());
        assertThat(lines.stream().filter(l -> l.contains("event=ontology_warning")))
                .singleElement().satisfies(l -> assertThat(l).contains(" WARN ")
                        .endsWith("event=ontology_warning file=" + file
                                + " warning=\"" + OntologyTest.UNFLAGGED_WARNING + "\""));
        assertThat(engine.status().ontologyWarning()).isEqualTo(OntologyTest.UNFLAGGED_WARNING);
        assertThat(engine.status().ontologyError()).isNull();

        Files.writeString(file, "version: 2\ntypes: {a: {}}\n");
        assertThat(loggedLines(() -> engine.loadOntology(file))).noneMatch(l -> l.contains("event=ontology_warning"));
        assertThat(engine.status().ontologyWarning()).isEqualTo(OntologyTest.UNFLAGGED_WARNING);
        assertThat(engine.status().ontologyError()).contains("version");

        Files.copy(Path.of("src/test/resources/ontology.yaml"), file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        assertThat(loggedLines(() -> engine.loadOntology(file))).noneMatch(l -> l.contains("event=ontology_warning"));
        assertThat(engine.status().ontologyWarning()).isNull();
        assertThat(engine.status().ontologyError()).isNull();
    }

    @Test
    void anEngineOpenedWithAnUnflaggedOntologyShowsTheWarning() {
        engine.close();
        engine = Engine.open(wiki, Ontology.parse(OntologyTest.UNFLAGGED), data, null);
        assertThat(engine.status().ontologyWarning()).isEqualTo(OntologyTest.UNFLAGGED_WARNING);
    }

    @Test
    void aSecondEngineOnTheSameDataDirectoryIsRefused() {
        assertThatThrownBy(() -> Engine.open(wiki, OntologyTest.fixture(), data, null))
                .isInstanceOf(Engine.Locked.class).hasMessageContaining(data.toString()).hasMessageContaining("--data");
    }
}
