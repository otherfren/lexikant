// SPDX-License-Identifier: GPL-3.0-or-later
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.HashSet;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// The action runs on the watcher thread, so events during it queue up and cause one more run afterwards.
public final class WikiWatcher implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(WikiWatcher.class);

    private final Path root;
    private final Path excluded;
    private final long debounceNanos;
    private final Runnable action;
    private final Consumer<String> onProblem;
    private final WatchService service;
    private final Map<WatchKey, Path> dirs = new HashMap<>();
    private final Thread thread;
    private final Path ontologyFile;
    private final BooleanSupplier reloadOntology;
    private WatchKey ontologyKey;
    private final Set<String> dirty = new HashSet<>();
    private boolean reconcile;
    private Consumer<Set<String>> changes;
    private boolean wikiChanged;
    private boolean ontologyChanged;

    public WikiWatcher(Path root, Path excluded, Duration debounce, Runnable action, Consumer<String> onProblem)
            throws IOException {
        this(root, excluded, null, debounce, action, () -> false, onProblem);
    }

    // onProblem gets what the watcher cannot see, null once it sees everything again. A change of ontologyFile
    // calls reloadOntology first; the action follows if it returns true or the wiki changed too.
    public WikiWatcher(Path root, Path excluded, Path ontologyFile, Duration debounce, Runnable action,
                       BooleanSupplier reloadOntology, Consumer<String> onProblem) throws IOException {
        this.root = root.toAbsolutePath().normalize();
        this.ontologyFile = ontologyFile == null ? null : ontologyFile.toAbsolutePath().normalize();
        this.reloadOntology = reloadOntology;
        this.excluded = excluded == null ? null : excluded.toAbsolutePath().normalize();
        this.debounceNanos = debounce.toNanos();
        this.action = action;
        this.onProblem = onProblem;
        this.service = this.root.getFileSystem().newWatchService();
        try {
            this.root.register(service, ENTRY_CREATE, ENTRY_DELETE, ENTRY_MODIFY);
        } catch (IOException e) {
            service.close();
            throw e;
        }
        registerTree(this.root);
        // the directory, not the file: editors replace the file by rename
        if (this.ontologyFile != null) {
            try {
                ontologyKey = this.ontologyFile.getParent().register(service, ENTRY_CREATE, ENTRY_DELETE, ENTRY_MODIFY);
            } catch (IOException e) {
                service.close();
                throw e;
            }
        }
        this.thread = new Thread(this::loop, "wiki-watcher");
        thread.setDaemon(true);
        thread.setUncaughtExceptionHandler((t, e) -> {
            LOG.error("event=watcher_died error=\"{}\"", Engine.oneLine(e));
            onProblem.accept("watcher stopped: " + Engine.oneLine(e));
        });
    }

    WikiWatcher changes(Consumer<Set<String>> consumer) {
        changes = consumer;
        return this;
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

    // A directory that cannot be watched (no permission, inotify watch limit) is skipped and reported.
    private void registerTree(Path start) {
        List<String> skipped = new ArrayList<>();
        String[] firstError = {null};
        try {
            Files.walkFileTree(start, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (ignored(dir)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    try {
                        dirs.put(dir.register(service, ENTRY_CREATE, ENTRY_DELETE, ENTRY_MODIFY), dir);
                        return FileVisitResult.CONTINUE;
                    } catch (IOException e) {
                        return skip(dir, e);
                    }
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException e) {
                    return Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS) ? skip(file, e) : FileVisitResult.CONTINUE;
                }

                private FileVisitResult skip(Path dir, IOException e) {
                    skipped.add(shown(dir));
                    if (firstError[0] == null) {
                        firstError[0] = Engine.oneLine(e);
                    }
                    return FileVisitResult.SKIP_SUBTREE;
                }
            });
        } catch (IOException e) {
            skipped.add(shown(start));
            firstError[0] = Engine.oneLine(e);
        }
        if (skipped.isEmpty()) {
            if (start.equals(root)) {
                onProblem.accept(null);
            }
            return;
        }
        LOG.warn("event=watch_incomplete skipped={} first={} error=\"{}\"", skipped.size(), skipped.get(0), firstError[0]);
        onProblem.accept("not watching " + skipped.size() + " directories, first " + skipped.get(0) + ": " + firstError[0]);
    }

    private String shown(Path dir) {
        return dir.equals(root) ? "." : root.relativize(dir).toString();
    }

    private void loop() {
        boolean pending = false;
        long lastEvent = 0;
        long deadline = 0;
        try {
            while (true) {
                WatchKey key;
                if (!pending) {
                    key = service.take();
                } else {
                    long quiet = lastEvent + debounceNanos;
                    long wait = (changes == null ? quiet : Math.min(deadline, quiet)) - System.nanoTime();
                    key = wait > 0 ? service.poll(wait, TimeUnit.NANOSECONDS) : null;
                    if (key == null) {
                        pending = false;
                        run();
                        continue;
                    }
                }
                if (handle(key)) {
                    if (!pending) deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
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
        boolean inWiki = dir != null;
        if (dir == null && key.equals(ontologyKey)) {
            dir = ontologyFile.getParent();
        }
        boolean relevant = false;
        for (WatchEvent<?> event : key.pollEvents()) {
            if (event.kind() == OVERFLOW) {
                reconcile = true;
                rescan();
                wikiChanged = true;
                ontologyChanged = ontologyFile != null;
                relevant = true;
                continue;
            }
            if (dir == null) {
                continue;
            }
            Path p = dir.resolve((Path) event.context());
            if (p.equals(ontologyFile)) {
                ontologyChanged = true;
                relevant = true;
                continue;
            }
            if (!inWiki || ignored(p)) {
                continue;
            }
            if (event.kind() == ENTRY_CREATE && Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                reconcile = true;
                registerTree(p);
                wikiChanged = true;
                relevant = true;
            } else if (p.getFileName().toString().endsWith(".md") || dirs.containsValue(p)) {
                if (changes != null && !reconcile) {
                    if (dirty.size() >= 10000 || dirs.containsValue(p)) reconcile = true;
                    else dirty.add(root.relativize(p).toString().replace(p.getFileSystem().getSeparator(), "/"));
                }
                wikiChanged = true;
                relevant = true;
            }
        }
        if (!key.reset()) {
            dirs.remove(key);
            if (inWiki && changes != null) {
                reconcile = true;
                wikiChanged = true;
                relevant = true;
            }
            if (root.equals(dir)) {
                LOG.error("event=watch_lost path={}", root);
                onProblem.accept("wiki directory gone");
            }
            if (key.equals(ontologyKey)) {
                LOG.error("event=watch_lost path={}", ontologyFile.getParent());
                ontologyKey = null;
                ontologyChanged = true;
                relevant = true;
            }
        }
        return relevant;
    }

    private void rescan() {
        registerTree(root);
    }

    private void run() {
        boolean ontology = ontologyChanged;
        boolean wiki = wikiChanged;
        ontologyChanged = false;
        wikiChanged = false;
        try {
            boolean reloaded = ontology && reloadOntology.getAsBoolean();
            if (reloaded || wiki) {
                if (changes == null) action.run();
                else changes.accept(reconcile || reloaded ? null : Set.copyOf(dirty));
            }
            dirty.clear();
            reconcile = false;
        } catch (RuntimeException e) {
            reconcile = true;
            LOG.error("event=rebuild_failed error=\"{}\"", Engine.oneLine(e));
        }
    }
}
