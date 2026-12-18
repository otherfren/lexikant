// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

class StatisticsTest {
    @TempDir Path dir;
    private static final ZoneId BERLIN = ZoneId.of("Europe/Berlin");
    private static final Statistics.Event VIEW = new Statistics.Event(false, "wiki_get", "a.md",
            false, false, false, false, 23, 100);

    private Statistics at(String time) {
        return new Statistics(dir, Clock.fixed(Instant.parse(time), BERLIN), AccessLog.LIMIT);
    }

    @Test
    void parallelViewsSurviveRestartAndAllBoundaries() throws Exception {
        try (var stats = at("2023-12-31T22:15:00Z")) {
            IntStream.range(0, 1000).parallel().forEach(i -> stats.record(VIEW));
        }
        try (var stats = at("2023-12-31T22:56:00Z")) {
            stats.record(VIEW);
        }
        try (var ignored = at("2023-12-31T23:01:00Z")) {}
        var log = dir.resolve("statistics.0.log");
        var rows = Files.readAllLines(log);
        assertThat(rows).hasSize(4);
        for (String row : rows) {
            assertThat(row).contains("\"views\":1001,", "\"unique_pages\":1", "\"p95_duration_ms\":23", "\"bytes_served\":100100");
        }
        // Simulate a crash after the append but before recording its acknowledgement.
        var file = dir.resolve("statistics.state");
        var state = StateFile.JSON.readValue(Files.readAllBytes(file), Statistics.State.class);
        state.pending().add(StateFile.JSON.readValue(rows.getFirst(), new tools.jackson.core.type.TypeReference<>() {}));
        StateFile.save(file, state);
        try (var ignored = at("2023-12-31T23:02:00Z")) {}
        assertThat(Files.readAllLines(log)).isEqualTo(rows);
    }

    @Test
    void dstHoursAreConsecutiveAndDistinct() {
        for (String instant : List.of("2026-03-29T00:15:00Z", "2026-10-25T00:15:00Z")) {
            ZonedDateTime local = Instant.parse(instant).atZone(BERLIN);
            var first = Statistics.Window.at("hour", local);
            var next = Statistics.Window.at("hour", local.plusHours(1));
            assertThat(first.end()).isEqualTo(next.start());
            assertThat(first.start()).isNotEqualTo(next.start());
            assertThat(Statistics.Window.at("day", local)).isEqualTo(Statistics.Window.at("day", local.plusHours(1)));
        }
    }

    @Test
    void emptyHourAndFailedWriteAreRecovered() throws Exception {
        Files.writeString(dir.resolve("statistics.state"), "broken");
        try (var ignored = at("2026-01-02T03:00:00Z")) {}
        Files.delete(dir.resolve("statistics.0.log"));
        Path blocked = Files.createDirectory(dir.resolve("statistics.0.log"));
        try (var stats = at("2026-01-02T04:00:00Z")) {
            stats.record(VIEW);
            Files.delete(blocked);
            stats.checkpoint();
        }
        assertThat(Files.readAllLines(blocked)).singleElement().asString().contains("\"views\":0");
    }

    @Test
    void bothNewLogsRotateAndAppend() throws Exception {
        for (String name : List.of("application", "statistics")) {
            var file = new RollingLog(dir, name, 110);
            if (name.equals("application")) {
                try (var ignored = new ApplicationLog(file)) {
                    for (int i = 0; i < 10; i++) LoggerFactory.getLogger(getClass()).info("message number {}", i);
                }
            } else {
                for (int i = 0; i < 10; i++) file.append(("record " + i + " ".repeat(80) + "\n").getBytes());
            }
            assertThat(file.file(4)).exists();
            assertThat(file.file(5)).doesNotExist();
            assertThat(Files.readString(file.file(0))).contains("9");
            assertThat(Files.readString(file.file(1))).contains("8");
            String previous = Files.readString(file.file(0));
            new RollingLog(dir, name, 1024).append("next".getBytes());
            assertThat(Files.readString(file.file(0))).isEqualTo(previous + "next");
        }
    }

    @Test
    void spilledCountsCombineRepeatedPathsAndSurviveRestart() throws Exception {
        try (var stats = at("2023-12-31T22:15:00Z")) {
            for (int i = 0; i < PageCounts.LIMIT * 2; i++) {
                stats.record(new Statistics.Event(false, "wiki_get", i + ".md", false, false, false, false, 1, 1));
            }
            stats.record(VIEW);
        }
        try (var stats = at("2023-12-31T22:30:00Z")) {
            stats.record(VIEW);
        }
        try (var ignored = at("2023-12-31T23:01:00Z")) {}
        for (String line : Files.readAllLines(dir.resolve("statistics.0.log"))) {
            var json = StateFile.JSON.readTree(line);
            assertThat(json.get("unique_pages").asInt()).isEqualTo(PageCounts.LIMIT * 2 + 1);
            assertThat(json.get("top_pages").get(0).get("views").asInt()).isEqualTo(2);
        }
        try (var files = Files.list(dir)) {
            assertThat(files.noneMatch(f -> f.toString().endsWith(".counts"))).isTrue();
        }
    }
}
