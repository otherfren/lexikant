// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AccessLogTest {

    @TempDir
    Path tmp;

    // Inverse of AccessLog.Line: bare values end at a space, quoted ones undo the escapes.
    static Map<String, String> parse(String line) {
        Map<String, String> m = new LinkedHashMap<>();
        int i = 0;
        while (i < line.length()) {
            int eq = line.indexOf('=', i);
            String key = line.substring(i, eq);
            StringBuilder v = new StringBuilder();
            i = eq + 1;
            if (i < line.length() && line.charAt(i) == '"') {
                i++;
                while (line.charAt(i) != '"') {
                    char c = line.charAt(i++);
                    if (c != '\\') {
                        v.append(c);
                        continue;
                    }
                    char e = line.charAt(i++);
                    switch (e) {
                        case 'n' -> v.append('\n');
                        case 'r' -> v.append('\r');
                        case 't' -> v.append('\t');
                        case 'u' -> {
                            v.append((char) Integer.parseInt(line.substring(i, i + 4), 16));
                            i += 4;
                        }
                        default -> v.append(e);
                    }
                }
                i++;
            } else {
                int end = line.indexOf(' ', i);
                end = end < 0 ? line.length() : end;
                v.append(line, i, end);
                i = end;
            }
            m.put(key, v.toString());
            if (i < line.length()) {
                assertThat(line.charAt(i)).isEqualTo(' ');
                i++;
            }
        }
        return m;
    }

    @Test
    void valuesThatCouldForgeFieldsOrLinesAreQuotedAndEscaped() {
        String query = "Recht\nts=2000-01-01 ip=6.6.6.6 \"zitat\" a=b \\   \u0007";
        String line = new AccessLog.Line().add("tool", "wiki_search").add("arg.query", query)
                .add("empty", "").add("skipped", null).add("ip", "[::1]").toString();
        assertThat(line).doesNotContain("\n").doesNotContain("\r").doesNotContain(" ").doesNotContain("\u0007");
        assertThat(line).startsWith("tool=wiki_search arg.query=\"Recht\\nts=2000-01-01 ip=6.6.6.6 \\\"zitat\\\" a=b ");
        assertThat(line).endsWith(" empty=\"\" ip=[::1]");
        assertThat(parse(line)).containsExactly(Map.entry("tool", "wiki_search"), Map.entry("arg.query", query),
                Map.entry("empty", ""), Map.entry("ip", "[::1]"));
    }

    @Test
    void keysAreReducedToSafeCharacters() {
        String line = new AccessLog.Line().add("arg.a b=\"c\"\n", "x").toString();
        assertThat(line).isEqualTo("arg.a_b__c__=x");
    }

    @Test
    void aLongValueIsCutAndNamedInTruncated() {
        String line = new AccessLog.Line().add("arg.query", "x".repeat(1000)).add("ua", "y".repeat(10)).toString();
        Map<String, String> f = parse(line);
        assertThat(f.get("arg.query")).hasSize(AccessLog.MAX_VALUE + 3).endsWith("...");
        assertThat(f).containsEntry("ua", "y".repeat(10)).containsEntry("truncated", "arg.query");
    }

    private static long logBytes(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(p -> p.getFileName().toString().endsWith(".log")).mapToLong(p -> p.toFile().length()).sum();
        }
    }

    private static List<String> logFiles(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".log")).sorted().toList();
        }
    }

    private static String line(int i) {
        return new AccessLog.Line().add("n", Integer.toString(i)).add("pad", "p".repeat(80)).toString();
    }

    @Test
    void rotationKeepsTheDirectoryUnderTheCapAcrossRestarts() throws IOException {
        Path dir = tmp.resolve("log");
        long limit = 2_000;
        int count = 3;
        int lineBytes = line(0).length() + 1;
        for (int restart = 0; restart < 4; restart++) {
            try (AccessLog log = new AccessLog(dir, limit, count, problem -> {})) {
                for (int i = 0; i < 200; i++) {
                    log.write(line(i));
                }
            }
            assertThat(logFiles(dir)).containsExactly("access.0.log", "access.1.log", "access.2.log");
            // FileHandler rotates after the record that reaches the limit
            assertThat(logBytes(dir)).isLessThanOrEqualTo(count * (limit + lineBytes));
        }
    }

    @Test
    void aRestartAppendsToTheNewestFile() throws IOException {
        Path dir = tmp.resolve("log");
        try (AccessLog log = new AccessLog(dir, 10_000, 2, problem -> {})) {
            log.write("a=1");
            log.write("a=2");
        }
        try (AccessLog log = new AccessLog(dir, 10_000, 2, problem -> {})) {
            log.write("a=3");
        }
        assertThat(Files.readString(dir.resolve("access.0.log"), StandardCharsets.UTF_8)).isEqualTo("a=1\na=2\na=3\n");
    }

    @Test
    void aLineIsOnDiskBeforeWriteReturns() throws IOException {
        Path dir = tmp.resolve("log");
        try (AccessLog log = new AccessLog(dir, 10_000, 2, problem -> {})) {
            log.write("a=\"ü\"");
            assertThat(Files.readString(dir.resolve("access.0.log"), StandardCharsets.UTF_8)).isEqualTo("a=\"ü\"\n");
        }
    }

    @Test
    void aFailedWriteIsReportedOnceAndNeverThrows() throws IOException {
        Path dir = tmp.resolve("log");
        List<String> problems = new ArrayList<>();
        try (AccessLog log = new AccessLog(dir, 500, 2, problems::add)) {
            log.write(line(0));
            try (Stream<Path> s = Files.list(dir)) {
                for (Path p : s.toList()) {
                    Files.delete(p);
                }
            }
            Files.delete(dir);
            for (int i = 0; i < 20; i++) {
                log.write(line(i));
            }
        }
        assertThat(problems).hasSize(1);
        assertThat(problems.get(0)).startsWith("event=access_log_failed ").doesNotContain("\n");
    }
}
