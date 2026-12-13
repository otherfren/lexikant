// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ApiKeyTest {

    private static final Pattern GENERATED = Pattern.compile("[A-Za-z0-9_-]{43}");

    @TempDir
    Path tmp;

    private static String perms(Path p) throws IOException {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS));
    }

    private static String content(Path p) throws IOException {
        return Files.readString(p, StandardCharsets.ISO_8859_1);
    }

    private static List<String> bearer(String key) {
        return List.of("Bearer " + key);
    }

    private void refused(Path file, String message) {
        assertThatThrownBy(() -> ApiKey.load(file)).isInstanceOf(Main.Refusal.class)
                .hasMessageStartingWith("--key-file " + file + ": " + message)
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("\n"));
    }

    @Test
    void aMissingFileIsCreatedOwnerOnlyWithAGeneratedKey() throws IOException {
        Path file = tmp.resolve("a/b/wiki.lexikant.key");
        ApiKey k = ApiKey.load(file);
        assertThat(k.state()).isEqualTo(ApiKey.State.CREATED);
        assertThat(k.file()).isEqualTo(file);
        assertThat(perms(file)).isEqualTo("rw-------");
        assertThat(perms(file.getParent())).isEqualTo("rwx------");
        String text = content(file);
        assertThat(text).endsWith("\n");
        String key = text.strip();
        assertThat(key).matches(GENERATED);
        assertThat(k.permits(bearer(key))).isTrue();
        assertThat(k.exposed()).isNull();
    }

    @Test
    void generatedKeysHaveTheShapeAndDiffer() {
        String a = ApiKey.generate();
        assertThat(a).matches(GENERATED);
        assertThat(ApiKey.generate()).matches(GENERATED).isNotEqualTo(a);
    }

    @Test
    void anExistingStrongKeyIsReusedAndNeverRewritten() throws IOException {
        String key = ApiKey.generate();
        Path file = Files.writeString(tmp.resolve("k"), "\n  " + key + " \n\n");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        FileTime past = FileTime.fromMillis(1_000_000_000_000L);
        Files.setLastModifiedTime(file, past);
        byte[] before = Files.readAllBytes(file);

        ApiKey k = ApiKey.load(file);
        assertThat(k.state()).isEqualTo(ApiKey.State.LOADED);
        assertThat(k.exposed()).isNull();
        assertThat(k.permits(bearer(key))).isTrue();
        assertThat(Files.readAllBytes(file)).isEqualTo(before);
        assertThat(Files.getLastModifiedTime(file)).isEqualTo(past);
    }

    @Test
    void anOwnKeyOfExactly32CharactersIsAccepted() throws IOException {
        String key = ApiKey.generate().substring(0, 30) + "+/";
        Path file = Files.writeString(tmp.resolve("k"), key);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        ApiKey k = ApiKey.load(file);
        assertThat(k.state()).isEqualTo(ApiKey.State.LOADED);
        assertThat(k.permits(bearer(key))).isTrue();
        assertThat(content(file)).isEqualTo(key);
    }

    @ParameterizedTest
    @CsvSource(quoteCharacter = '\'', value = {
            "'', empty",
            "'  \n\t\n', empty",
            "'0123456789012345678901234567890', too_short",
            "'0123456789012345678901234567890123\n0123456789012345678901234567890123\n', malformed",
            "'01234567890123456 789012345678901234', malformed",
            "'01234567890123456\t789012345678901234', malformed",
            "'01234567890123456\u0001789012345678901234', malformed",
            "'0123456789012345678901234567890123ä', malformed",
            "'0123456789012345678901234567890123\"', malformed",
            "'abc=============================', too_short",
            "'\u001f0123456789012345678901234567890123', malformed",
            "'0123456789012345678901234567890123\u000b', malformed",
            "'0123456789012345678901234567890123\f\n', malformed",
    })
    void aWeakKeyIsReplacedOwnerOnly(String old, String reason) throws IOException {
        Path file = Files.writeString(tmp.resolve("k"), old, StandardCharsets.UTF_8);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));

        ApiKey k = ApiKey.load(file);
        assertThat(k.state()).isEqualTo(ApiKey.State.REPLACED);
        assertThat(k.reason()).isEqualTo(reason);
        assertThat(k.exposed()).isNull();
        assertThat(perms(file)).isEqualTo("rw-------");
        String key = content(file).strip();
        assertThat(key).matches(GENERATED).isNotEqualTo(old.strip());
        assertThat(k.permits(bearer(key))).isTrue();
        if (!old.isBlank()) {
            assertThat(k.permits(bearer(old.strip()))).isFalse();
        }
        try (var s = Files.list(tmp)) {
            assertThat(s.toList()).containsExactly(file);
        }
    }

    // a mistyped path must not cost the user a file
    @Test
    void anOversizedFileIsRefusedAndKept() throws IOException {
        Path file = Files.writeString(tmp.resolve("k"), "a".repeat(5000));
        refused(file, "too large");
        assertThat(content(file)).isEqualTo("a".repeat(5000));
    }

    @Test
    void aGroupOrOtherReadableFileIsUsedButReported() throws IOException {
        String key = ApiKey.generate();
        Path file = Files.writeString(tmp.resolve("k"), key + "\n");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r-----"));
        ApiKey k = ApiKey.load(file);
        assertThat(k.state()).isEqualTo(ApiKey.State.LOADED);
        assertThat(k.exposed()).isEqualTo("rw-r-----");
        assertThat(perms(file)).isEqualTo("rw-r-----");
        assertThat(k.permits(bearer(key))).isTrue();
    }

    @Test
    void aSymlinkIsRefused() throws IOException {
        Path target = Files.writeString(tmp.resolve("target"), ApiKey.generate());
        Path link = Files.createSymbolicLink(tmp.resolve("k"), target);
        refused(link, "symbolic link");
        Path dangling = Files.createSymbolicLink(tmp.resolve("d"), tmp.resolve("nowhere"));
        refused(dangling, "symbolic link");
        assertThat(Files.exists(tmp.resolve("nowhere"))).isFalse();
    }

    @Test
    void aDirectoryIsRefused() throws IOException {
        refused(Files.createDirectory(tmp.resolve("k")), "not a regular file");
    }

    @Test
    void anUnreadableFileIsRefused() throws IOException {
        Path file = Files.writeString(tmp.resolve("k"), ApiKey.generate());
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("-w-------"));
        assumeFalse(Files.isReadable(file), "running as root");
        refused(file, "not readable");
    }

    @Test
    void aFileThatCannotBeCreatedIsRefused() throws IOException {
        Path dir = Files.createDirectory(tmp.resolve("ro"));
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("r-x------"));
        assumeFalse(Files.isWritable(dir), "running as root");
        refused(dir.resolve("k"), "cannot write");
        Path file = Files.writeString(tmp.resolve("file"), "x");
        refused(file.resolve("k"), "cannot write");
    }

    @Test
    void aWeakKeyThatCannotBeReplacedIsRefusedAndKept() throws IOException {
        Path dir = Files.createDirectory(tmp.resolve("ro"));
        Path file = Files.writeString(dir.resolve("k"), "short");
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("r-x------"));
        assumeFalse(Files.isWritable(dir), "running as root");
        try {
            refused(file, "cannot write");
            assertThat(Files.readString(file)).isEqualTo("short");
        } finally {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void onlyTheExactBearerKeyIsPermitted() {
        String key = ApiKey.generate();
        ApiKey k = ApiKey.of(key);
        assertThat(k.permits(bearer(key))).isTrue();
        assertThat(k.permits(List.of("bearer " + key))).isTrue();
        assertThat(k.permits(List.of("BEARER " + key))).isTrue();
        assertThat(k.permits(List.of())).isFalse();
        assertThat(k.permits(List.of(""))).isFalse();
        assertThat(k.permits(List.of("Bearer"))).isFalse();
        assertThat(k.permits(List.of("Bearer "))).isFalse();
        assertThat(k.permits(List.of(key))).isFalse();
        assertThat(k.permits(List.of("Basic " + key))).isFalse();
        assertThat(k.permits(List.of("Bearer\t" + key))).isFalse();
        assertThat(k.permits(bearer(ApiKey.generate()))).isFalse();
        assertThat(k.permits(bearer(swapCase(key)))).isFalse();
        assertThat(k.permits(bearer(key + "x"))).isFalse();
        assertThat(k.permits(bearer(key + " x"))).isFalse();
        assertThat(k.permits(bearer(key.substring(1)))).isFalse();
        assertThat(k.permits(List.of("Bearer " + key, "Bearer " + key))).isFalse();
    }

    @Test
    void toStringDoesNotShowTheKey() {
        String key = ApiKey.generate();
        assertThat(ApiKey.of(key).toString()).doesNotContain(key);
    }

    static String swapCase(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (char c : s.toCharArray()) {
            b.append(Character.isUpperCase(c) ? Character.toLowerCase(c) : Character.toUpperCase(c));
        }
        return b.toString();
    }
}
