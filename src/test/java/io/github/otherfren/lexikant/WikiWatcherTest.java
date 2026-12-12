// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import static org.assertj.core.api.Assertions.assertThat;

import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WikiWatcherTest {

    private static final Duration DEBOUNCE = Duration.ofMillis(150);

    @TempDir
    Path wiki;

    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicReference<String> problem = new AtomicReference<>();
    private WikiWatcher watcher;

    @BeforeEach
    void setUp() throws IOException {
        FixtureWiki.writeTo(wiki);
    }

    @AfterEach
    void tearDown() {
        if (watcher != null) {
            watcher.close();
        }
    }

    private void start(Runnable action) throws IOException {
        start(action, DEBOUNCE);
    }

    private void start(Runnable action, Duration debounce) throws IOException {
        watcher = new WikiWatcher(wiki, null, debounce, action, problem::set);
        watcher.start();
    }

    // waits generously for n calls, then a quiet period in which no further call may come
    private void awaitCalls(int n, Duration debounce) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (calls.get() < n && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        Thread.sleep(debounce.toMillis() * 4);
    }

    private void awaitCalls(int n) throws InterruptedException {
        awaitCalls(n, DEBOUNCE);
    }

    @Test
    void aBurstOfChangesFiresOnce() throws Exception {
        Duration debounce = Duration.ofSeconds(1);
        start(calls::incrementAndGet, debounce);
        for (int i = 0; i < 5; i++) {
            Files.writeString(wiki.resolve("begriffe/neu" + i + ".md"), "# Neu " + i);
            Files.writeString(wiki.resolve("begriffe/norm.md"), "# Norm " + i);
        }
        awaitCalls(1, debounce);
        assertThat(calls.get()).isEqualTo(1);
    }

    @Test
    void aFileInANewSubdirectoryFires() throws Exception {
        start(calls::incrementAndGet);
        Files.createDirectories(wiki.resolve("neu/tief"));
        awaitCalls(1);
        int afterDir = calls.get();
        assertThat(afterDir).isPositive();

        Files.writeString(wiki.resolve("neu/tief/seite.md"), "# Seite");
        awaitCalls(afterDir + 1);
        assertThat(calls.get()).isEqualTo(afterDir + 1);
    }

    @Test
    void hiddenDirectoriesAndOtherFilesAreIgnored() throws Exception {
        Files.createDirectories(wiki.resolve(".obsidian"));
        start(calls::incrementAndGet);
        Files.writeString(wiki.resolve(".obsidian/workspace.md"), "x");
        Files.createDirectories(wiki.resolve(".trash/sub"));
        Files.writeString(wiki.resolve(".trash/sub/alt.md"), "x");
        Files.writeString(wiki.resolve("begriffe/.norm.md.swp"), "x");
        Files.writeString(wiki.resolve("begriffe/bild.png"), "x");
        Thread.sleep(DEBOUNCE.toMillis() * 5);
        assertThat(calls.get()).isZero();
    }

    @Test
    void anExcludedDirectoryIsIgnored() throws Exception {
        Path data = Files.createDirectories(wiki.resolve("data"));
        watcher = new WikiWatcher(wiki, data, DEBOUNCE, calls::incrementAndGet, problem::set);
        watcher.start();
        Files.writeString(data.resolve("x.md"), "x");
        Thread.sleep(DEBOUNCE.toMillis() * 5);
        assertThat(calls.get()).isZero();
    }

    @Test
    void changesDuringARebuildTriggerExactlyOneMore() throws Exception {
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        start(() -> {
            if (calls.incrementAndGet() == 1) {
                running.countDown();
                try {
                    release.await(20, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        Files.writeString(wiki.resolve("begriffe/norm.md"), "# eins");
        assertThat(running.await(20, TimeUnit.SECONDS)).isTrue();
        for (int i = 0; i < 3; i++) {
            Files.writeString(wiki.resolve("begriffe/norm.md"), "# zwei " + i);
        }
        release.countDown();
        awaitCalls(2);
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void anUnwatchableDirectoryIsReportedAndTheRestStillFires() throws Exception {
        Path closed = Files.createDirectories(wiki.resolve("zu"));
        Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("---------"));
        try {
            assumeFalse(Files.isReadable(closed), "running as root");
            start(calls::incrementAndGet);
            assertThat(problem.get()).isEqualTo("not watching 1 directories, first zu: AccessDeniedException: " + closed);
            Files.writeString(wiki.resolve("begriffe/norm.md"), "# Norm neu");
            awaitCalls(1);
            assertThat(calls.get()).isEqualTo(1);
        } finally {
            Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void aDeletedWikiDirectoryIsReported() throws Exception {
        start(calls::incrementAndGet);
        try (var tree = Files.walk(wiki)) {
            for (Path p : tree.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (problem.get() == null && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertThat(problem.get()).isEqualTo("wiki directory gone");
    }
}
