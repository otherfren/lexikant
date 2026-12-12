package io.github.otherfren.lexikant;

import static java.nio.file.StandardWatchEventKinds.ENTRY_CREATE;
import static java.nio.file.StandardWatchEventKinds.ENTRY_DELETE;
import static java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY;
import static java.nio.file.StandardWatchEventKinds.OVERFLOW;

import java.io.IOException;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// The action runs on the watcher thread, so events during it queue up and cause one more run afterwards.
public final class WikiWatcher implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(WikiWatcher.class);

    private final Path root;
    private final Path excluded;
    private final long debounceNanos;
    private final Runnable action;
    private final WatchService service;
    private final Map<WatchKey, Path> dirs = new HashMap<>();
    private final Thread thread;

    public WikiWatcher(Path root, Path excluded, Duration debounce, Runnable action) throws IOException {
        this.root = root.toAbsolutePath().normalize();
        this.excluded = excluded == null ? null : excluded.toAbsolutePath().normalize();
        this.debounceNanos = debounce.toNanos();
        this.action = action;
        this.service = this.root.getFileSystem().newWatchService();
        try {
            registerTree(this.root);
        } catch (IOException e) {
            service.close();
            throw e;
        }
        this.thread = new Thread(this::loop, "wiki-watcher");
        thread.setDaemon(true);
    }

    public void start() {
        thread.start();
    }

    // No interrupt: it would close the stores' file channels under a running rebuild.
    @Override
    public void close() {
        try {
            service.close();
        } catch (IOException e) {
            LOG.warn("event=watcher_close_failed error=\"{}\"", Engine.oneLine(e));
        }
    }

    private boolean ignored(Path p) {
        return (!p.equals(root) && p.getFileName().toString().startsWith("."))
                || (excluded != null && p.startsWith(excluded));
    }

    private void registerTree(Path start) throws IOException {
        Files.walkFileTree(start, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (ignored(dir)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                dirs.put(dir.register(service, ENTRY_CREATE, ENTRY_DELETE, ENTRY_MODIFY), dir);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException e) {
                LOG.warn("event=watch_skipped path={} error=\"{}\"", file, Engine.oneLine(e));
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private void loop() {
        boolean pending = false;
        long lastEvent = 0;
        try {
            while (true) {
                WatchKey key;
                if (!pending) {
                    key = service.take();
                } else {
                    long wait = lastEvent + debounceNanos - System.nanoTime();
                    key = wait > 0 ? service.poll(wait, TimeUnit.NANOSECONDS) : null;
                    if (key == null) {
                        pending = false;
                        run();
                        continue;
                    }
                }
                if (handle(key)) {
                    pending = true;
                    lastEvent = System.nanoTime();
                }
            }
        } catch (ClosedWatchServiceException | InterruptedException e) {
            // closed
        }
    }

    private boolean handle(WatchKey key) {
        Path dir = dirs.get(key);
        boolean relevant = false;
        for (WatchEvent<?> event : key.pollEvents()) {
            if (event.kind() == OVERFLOW) {
                rescan();
                relevant = true;
                continue;
            }
            if (dir == null) {
                continue;
            }
            Path p = dir.resolve((Path) event.context());
            if (ignored(p)) {
                continue;
            }
            if (event.kind() == ENTRY_CREATE && Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    registerTree(p);
                } catch (IOException e) {
                    LOG.warn("event=watch_failed path={} error=\"{}\"", p, Engine.oneLine(e));
                }
                relevant = true;
            } else if (p.getFileName().toString().endsWith(".md") || dirs.containsValue(p)) {
                relevant = true;
            }
        }
        if (!key.reset()) {
            dirs.remove(key);
        }
        return relevant;
    }

    private void rescan() {
        try {
            registerTree(root);
        } catch (IOException e) {
            LOG.warn("event=watch_failed path={} error=\"{}\"", root, Engine.oneLine(e));
        }
    }

    private void run() {
        try {
            action.run();
        } catch (RuntimeException e) {
            LOG.error("event=rebuild_failed error=\"{}\"", Engine.oneLine(e));
        }
    }
}
