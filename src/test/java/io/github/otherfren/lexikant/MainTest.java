// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MainTest {

    private static final String ONTOLOGY = Path.of("src/test/resources/ontology.yaml").toAbsolutePath().toString();

    @TempDir
    Path tmp;

    private Path wiki;

    @BeforeEach
    void setUp() throws IOException {
        wiki = tmp.resolve("wiki");
        FixtureWiki.writeTo(wiki);
    }

    private void refused(String message, String... args) {
        assertThatThrownBy(() -> Main.parse(args)).isInstanceOf(Main.Refusal.class).hasMessageContaining(message)
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("\n"));
    }

    @Test
    void snapshotsRequireSeparateStorageAndStrictModeIsExplicit() {
        Main.Config c = Main.parse(new String[]{wiki.toString(), "--ontology", ONTOLOGY, "--snapshots", "--strict"});
        assertThat(c.snapshots()).isTrue();
        assertThat(c.strict()).isTrue();
        refused("--snapshots", wiki.toString(), "--ontology", ONTOLOGY, "--strict");
        refused("outside", wiki.toString(), "--ontology", ONTOLOGY, "--snapshots", "--data", wiki.resolve("bad").toString());
        assertThat(wiki.resolve("bad")).doesNotExist();
    }

    @Test
    void defaults() {
        Main.Config c = Main.parse(new String[] {wiki.toString(), "--ontology", ONTOLOGY});
        assertThat(c.wikiDir()).isEqualTo(wiki.toAbsolutePath().normalize());
        assertThat(c.dataDir()).isEqualTo(tmp.resolve("wiki.lexikant").toAbsolutePath().normalize());
        assertThat(Files.isDirectory(c.dataDir())).isTrue();
        assertThat(c.logDir()).isEqualTo(tmp.resolve("wiki.lexikant.log").toAbsolutePath().normalize());
        assertThat(Files.isDirectory(c.logDir())).isTrue();
        assertThat(c.bind()).isEqualTo("127.0.0.1");
        assertThat(c.port()).isEqualTo(8765);
        assertThat(c.lang()).isNull();
        assertThat(c.ontology().types()).containsKey("concept");
        assertThat(c.ontologyFile()).isEqualTo(Path.of(ONTOLOGY).toAbsolutePath().normalize());
        assertThat(c.key().file()).isEqualTo(tmp.resolve("wiki.lexikant.key").toAbsolutePath().normalize());
        assertThat(c.key().state()).isEqualTo(ApiKey.State.CREATED);
        assertThat(Files.isRegularFile(c.key().file())).isTrue();
    }

    @Test
    void aSecondParseLoadsTheKeyCreatedByTheFirst() throws IOException {
        Main.Config first = Main.parse(new String[] {wiki.toString(), "--ontology", ONTOLOGY});
        String key = Files.readString(first.key().file()).strip();
        Main.Config second = Main.parse(new String[] {wiki.toString(), "--ontology", ONTOLOGY});
        assertThat(second.key().state()).isEqualTo(ApiKey.State.LOADED);
        assertThat(second.key().permits(java.util.List.of("Bearer " + key))).isTrue();
    }

    @Test
    void everyOption() {
        Path data = tmp.resolve("d");
        Main.Config c = Main.parse(new String[] {"--port=9000", "--ontology", ONTOLOGY, wiki + "/./", "--bind", "0.0.0.0",
                "--data", data.toString(), "--lang", "en", "--log", tmp.resolve("l/../logs").toString(),
                "--key-file", tmp.resolve("k/../keys/my.key").toString()});
        assertThat(c.key().file()).isEqualTo(tmp.resolve("keys/my.key").toAbsolutePath().normalize());
        assertThat(c.logDir()).isEqualTo(tmp.resolve("logs").toAbsolutePath().normalize());
        assertThat(c.wikiDir()).isEqualTo(wiki.toAbsolutePath().normalize());
        assertThat(c.port()).isEqualTo(9000);
        assertThat(c.bind()).isEqualTo("0.0.0.0");
        assertThat(c.dataDir()).isEqualTo(data.toAbsolutePath().normalize());
        assertThat(c.lang()).isEqualTo("en");
    }

    @Test
    void refusals() throws IOException {
        refused("wiki directory not found", tmp.resolve("nope").toString(), "--ontology", ONTOLOGY);
        refused("not a directory", wiki.resolve("begriffe/norm.md").toString(), "--ontology", ONTOLOGY);
        refused("--ontology", wiki.toString());
        Path bad = Files.writeString(tmp.resolve("bad.yaml"), "version: 2\ntypes: {a: {}}\n");
        refused("ontology version must be 1", wiki.toString(), "--ontology", bad.toString());
        refused("--lang", wiki.toString(), "--ontology", ONTOLOGY, "--lang", "fr");
        refused("--port", wiki.toString(), "--ontology", ONTOLOGY, "--port", "achtzig");
        refused("--port", wiki.toString(), "--ontology", ONTOLOGY, "--port", "70000");
        Path file = Files.writeString(tmp.resolve("file"), "x");
        refused("--data", wiki.toString(), "--ontology", ONTOLOGY, "--data", file.resolve("sub").toString());
        refused("--log not writable: " + file.resolve("sub"), wiki.toString(), "--ontology", ONTOLOGY,
                "--log", file.resolve("sub").toString());
        refused("--log needs a value", wiki.toString(), "--ontology", ONTOLOGY, "--log");
        refused("unknown option --verbose, see --help", wiki.toString(), "--ontology", ONTOLOGY, "--verbose");
        refused("--ontology " + tmp.resolve("nope.yaml") + ": cannot read (NoSuchFileException)", wiki.toString(),
                "--ontology", tmp.resolve("nope.yaml").toString());
        refused("--port needs a value", wiki.toString(), "--ontology", ONTOLOGY, "--port");
        refused("wiki directory", "--ontology", ONTOLOGY);
        refused("--key-file needs a value", wiki.toString(), "--ontology", ONTOLOGY, "--key-file");
        refused("--key-file " + tmp.resolve("wiki") + ": not a regular file", wiki.toString(), "--ontology", ONTOLOGY,
                "--key-file", wiki.toString());
        refused("--key-file " + file.resolve("k") + ": cannot write", wiki.toString(), "--ontology", ONTOLOGY,
                "--key-file", file.resolve("k").toString());
        refused("one wiki directory", wiki.toString(), wiki.toString(), "--ontology", ONTOLOGY);
    }

    private record Run(int code, String out, String err) {}

    private static Run run(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(args, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        return new Run(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void aRefusalExitsWithTwoAndOneLine() {
        Run r = run(wiki.toString(), "--ontology", ONTOLOGY, "--lang", "fr");
        assertThat(r.code()).isEqualTo(2);
        assertThat(r.err().strip()).doesNotContain("\n").contains("--lang");
    }

    @Test
    void anUnwritableLogDirectoryExitsWithTwoNamingLog() throws IOException {
        Path file = Files.writeString(tmp.resolve("file"), "x");
        Run r = run(wiki.toString(), "--ontology", ONTOLOGY, "--data", tmp.resolve("data").toString(),
                "--log", file.toString());
        assertThat(r.code()).isEqualTo(2);
        assertThat(r.err().strip()).doesNotContain("\n").isEqualTo("lexikant: --log not writable: " + file);
    }

    @Test
    void anUnusableKeyFileExitsWithTwoNamingKeyFile() throws IOException {
        Path dir = Files.createDirectory(tmp.resolve("keydir"));
        Run r = run(wiki.toString(), "--ontology", ONTOLOGY, "--data", tmp.resolve("data").toString(),
                "--log", tmp.resolve("log").toString(), "--key-file", dir.toString());
        assertThat(r.code()).isEqualTo(2);
        assertThat(r.err().strip()).doesNotContain("\n").startsWith("lexikant: --key-file " + dir + ": ");
        assertThat(r.out()).isEmpty();
    }

    @Test
    void helpPrintsUsage() {
        Run r = run("--help");
        assertThat(r.code()).isZero();
        assertThat(r.out()).contains("--ontology").contains("--port").contains("--data").contains("--lang").contains("--log")
                .contains("--key-file");
        assertThat(r.out().lines().count()).isBetween(3L, 12L);
    }

    @Test
    void aTakenPortExitsWithOne() throws Exception {
        Engine other = Engine.open(wiki, OntologyTest.fixture(), tmp.resolve("other"), null);
        try (AccessLog otherLog = new AccessLog(tmp.resolve("otherlog"), AccessLog.LIMIT, AccessLog.COUNT, p -> {});
             HttpService taken = HttpService.start("127.0.0.1", 0, new Tools(other), otherLog, ApiKey.of(ApiKey.generate()))) {
            Run r = run(wiki.toString(), "--ontology", ONTOLOGY, "--port", String.valueOf(taken.uri().getPort()),
                    "--data", tmp.resolve("data").toString());
            assertThat(r.code()).isEqualTo(1);
            assertThat(r.err()).contains(String.valueOf(taken.uri().getPort())).contains("--port");
        } finally {
            other.close();
        }
    }

    @Test
    void aNonLoopbackBindSaysTrafficIsNotEncrypted() {
        assertThat(Main.exposure("0.0.0.0"))
                .isEqualTo("listening on 0.0.0.0 without TLS: the API key and all traffic go unencrypted");
        assertThat(Main.exposure("127.0.0.1")).isNull();
        assertThat(Main.exposure("::1")).isNull();
        assertThat(Main.exposure("localhost")).isNull();
    }

    @Test
    void theStartedLineNamesTheKeyFileAndItsState() throws IOException {
        Path keyFile = tmp.resolve("my keys/k");
        Main.Config c = Main.parse(new String[] {wiki.toString(), "--ontology", ONTOLOGY, "--key-file", keyFile.toString()});
        String key = Files.readString(keyFile).strip();
        String line = Main.startedLine(URI.create("http://127.0.0.1:1/mcp"), c);
        assertThat(AccessLogTest.parse(line)).containsEntry("event", "started").containsEntry("uri", "http://127.0.0.1:1/mcp")
                .containsEntry("data", c.dataDir().toString()).containsEntry("log", c.logDir().toString())
                .containsEntry("key_file", keyFile.toString()).containsEntry("key_state", "created");
        assertThat(line).doesNotContain(key);

        Main.Config again = Main.parse(new String[] {wiki.toString(), "--ontology", ONTOLOGY, "--key-file", keyFile.toString()});
        assertThat(AccessLogTest.parse(Main.startedLine(URI.create("http://127.0.0.1:1/mcp"), again)))
                .containsEntry("key_state", "loaded");
        assertThat(Main.keyNotices(again.key())).isEmpty();
    }

    @Test
    void aReplacedKeyIsReportedOnceWithoutAnyKey() throws IOException {
        Path keyFile = Files.writeString(tmp.resolve("k"), "too-short-to-keep");
        Files.setPosixFilePermissions(keyFile, PosixFilePermissions.fromString("rw-------"));
        Main.Config c = Main.parse(new String[] {wiki.toString(), "--ontology", ONTOLOGY, "--key-file", keyFile.toString()});
        String key = Files.readString(keyFile).strip();
        assertThat(AccessLogTest.parse(Main.startedLine(URI.create("http://127.0.0.1:1/mcp"), c)))
                .containsEntry("key_state", "replaced");
        List<String> notices = Main.keyNotices(c.key());
        assertThat(notices).hasSize(1);
        assertThat(AccessLogTest.parse(notices.get(0))).containsExactlyInAnyOrderEntriesOf(Map.of(
                "event", "key_replaced", "key_file", keyFile.toString(), "reason", "too_short"));
        assertThat(notices.get(0)).doesNotContain(key).doesNotContain("too-short-to-keep");
    }

    @Test
    void aKeyReadableByOthersIsReportedOnce() throws IOException {
        String key = ApiKey.generate();
        Path keyFile = Files.writeString(tmp.resolve("k"), key + "\n");
        Files.setPosixFilePermissions(keyFile, PosixFilePermissions.fromString("rw-r--r--"));
        Main.Config c = Main.parse(new String[] {wiki.toString(), "--ontology", ONTOLOGY, "--key-file", keyFile.toString()});
        List<String> notices = Main.keyNotices(c.key());
        assertThat(notices).hasSize(1);
        assertThat(AccessLogTest.parse(notices.get(0))).containsExactlyInAnyOrderEntriesOf(Map.of(
                "event", "key_exposed", "key_file", keyFile.toString(), "perms", "rw-r--r--"));
        assertThat(notices.get(0)).doesNotContain(key);
    }

    @Test
    void keyFileParsesInBothForms() {
        Path k = tmp.resolve("a.key");
        assertThat(Main.parse(new String[] {wiki.toString(), "--ontology", ONTOLOGY, "--key-file=" + k}).key().file())
                .isEqualTo(k.toAbsolutePath().normalize());
        assertThat(Main.parse(new String[] {wiki.toString(), "--ontology", ONTOLOGY, "--key-file", k.toString()}).key().state())
                .isEqualTo(ApiKey.State.LOADED);
    }

    @Test
    void anOntologyWithoutPredicateFlagsIsReportedOnceAtStart() throws IOException {
        Path file = Files.writeString(tmp.resolve("o.yaml"), OntologyTest.UNFLAGGED);
        Main.Config c = Main.parse(new String[] {wiki.toString(), "--ontology", file.toString()});
        List<String> notices = Main.notices(c);
        assertThat(notices).hasSize(1);
        assertThat(AccessLogTest.parse(notices.get(0))).containsExactlyInAnyOrderEntriesOf(Map.of(
                "event", "ontology_warning", "file", file.toAbsolutePath().toString(),
                "warning", OntologyTest.UNFLAGGED_WARNING));
        assertThat(Main.notices(Main.parse(new String[] {wiki.toString(), "--ontology", ONTOLOGY}))).isEmpty();
    }
}
