package io.github.otherfren.lexikant;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WikiWatcherTest {

    private static final Duration DEBOUNCE = Duration.ofMillis(150);

    @TempDir
    Path wiki;

    private final AtomicInteger calls = new AtomicInteger();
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
        watcher = new WikiWatcher(wiki, null, DEBOUNCE, action);
        watcher.start();
    }

    private void awaitCalls(int n) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (calls.get() < n && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        Thread.sleep(DEBOUNCE.toMillis() * 4);
    }

    @Test
    void aBurstOfChangesFiresOnce() throws Exception {
        start(calls::incrementAndGet);
        for (int i = 0; i < 5; i++) {
            Files.writeString(wiki.resolve("begriffe/neu" + i + ".md"), "# Neu " + i);
            Files.writeString(wiki.resolve("begriffe/norm.md"), "# Norm " + i);
            Thread.sleep(20);
        }
        awaitCalls(1);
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
        watcher = new WikiWatcher(wiki, data, DEBOUNCE, calls::incrementAndGet);
        watcher.start();
        Files.writeString(data.resolve("x.md"), "x");
        Thread.sleep(DEBOUNCE.toMillis() * 5);
        assertThat(calls.get()).isZero();
    }

    @Test
    void changesDuringARebuildTriggerExactlyOneMore() throws Exception {
        start(() -> {
            if (calls.incrementAndGet() == 1) {
                try {
                    Thread.sleep(DEBOUNCE.toMillis() * 3);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        Files.writeString(wiki.resolve("begriffe/norm.md"), "# eins");
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (calls.get() < 1 && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        for (int i = 0; i < 3; i++) {
            Files.writeString(wiki.resolve("begriffe/norm.md"), "# zwei " + i);
            Thread.sleep(20);
        }
        awaitCalls(2);
        assertThat(calls.get()).isEqualTo(2);
    }
}
