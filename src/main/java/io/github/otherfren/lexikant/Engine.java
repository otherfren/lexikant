// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import io.github.otherfren.lexikant.Model.Graph;
import io.github.otherfren.lexikant.Model.Node;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Engine implements AutoCloseable {

    public static final class Building extends RuntimeException {
        Building() {
            super("index building", null, false, false);
        }
    }

    public static final class Locked extends RuntimeException {
        Locked(Path dataDir) {
            super("data directory in use by another lexikant: " + dataDir + ", pass another --data");
        }
    }

    public record Stores(H2Store store, SearchIndex index) {}

    // state: building, ready, or failed when no build has succeeded yet; watchError: what file watching misses;
    // ontologyError: why the ontology file was last refused, null once a valid one is loaded;
    // ontologyWarning: Ontology.warning() of the latest valid ontology
    public record Status(String state, int pages, int edges, int findings, String lang, String pagesLang,
                         Instant builtAt, long buildMs, String error, String watchError, String ontologyError,
                         String ontologyWarning) {}

    private static final Logger LOG = LoggerFactory.getLogger(Engine.class);
    private static final String LOCK_FILE = "lock";

    private final Path wikiDir;
    private final Path dataDir;
    private final String langOverride;
    private final FileChannel lockChannel;
    private final Stores stores;
    private final ReadWriteLock lock = new ReentrantReadWriteLock(true);
    private final Object rebuildLock = new Object();

    // test hook: runs under the write lock after both stores are prepared, before the swap
    Consumer<Graph> beforeSwap = g -> {};

    private volatile boolean serving;
    private boolean closed;
    private volatile boolean closing;
    private volatile boolean building = true;
    private volatile Status last = new Status("building", 0, 0, 0, null, null, null, 0, null, null, null, null);
    private volatile String watchError = "not started";
    // served: the ontology of the swapped-in state; next: the latest valid file, used by the next rebuild
    private volatile Ontology served;
    private volatile Ontology next;
    private volatile String ontologyError;

    private Engine(Path wikiDir, Ontology ontology, Path dataDir, String langOverride, FileChannel lockChannel,
                   Stores stores) {
        this.wikiDir = wikiDir;
        this.served = ontology;
        this.next = ontology;
        this.dataDir = dataDir;
        this.langOverride = langOverride;
        this.lockChannel = lockChannel;
        this.stores = stores;
    }

    public static Engine open(Path wikiDir, Ontology ontology, Path dataDir, String langOverride) {
        Path data = dataDir.toAbsolutePath().normalize();
        FileChannel channel = lock(data);
        try {
            Stores stores;
            try {
                stores = openStores(data, ontology);
            } catch (RuntimeException e) {
                LOG.warn("event=store_open_failed data={} error=\"{}\" action=wipe", data, oneLine(e));
                wipe(data);
                stores = openStores(data, ontology);
            }
            return new Engine(wikiDir.toAbsolutePath().normalize(), ontology, data, langOverride, channel, stores);
        } catch (RuntimeException e) {
            closeQuietly(channel);
            throw e;
        }
    }

    private static FileChannel lock(Path data) {
        try {
            Files.createDirectories(data);
            FileChannel channel = FileChannel.open(data.resolve(LOCK_FILE), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            FileLock l;
            try {
                l = channel.tryLock();
            } catch (IOException | RuntimeException e) {
                channel.close();
                throw e;
            }
            if (l == null) {
                channel.close();
                throw new Locked(data);
            }
            return channel;
        } catch (java.nio.channels.OverlappingFileLockException e) {
            throw new Locked(data);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot lock data directory " + data, e);
        }
    }

    private static Stores openStores(Path data, Ontology ontology) {
        H2Store store = H2Store.open(data, ontology);
        try {
            return new Stores(store, SearchIndex.open(data));
        } catch (RuntimeException e) {
            store.close();
            throw e;
        }
    }

    private static void wipe(Path data) {
        try (Stream<Path> children = Files.list(data)) {
            for (Path p : children.filter(p -> !p.getFileName().toString().equals(LOCK_FILE)).toList()) {
                try (Stream<Path> tree = Files.walk(p)) {
                    for (Path q : tree.sorted(Comparator.reverseOrder()).toList()) {
                        Files.delete(q);
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot clear data directory " + data, e);
        }
    }

    private OntologyMonitor monitor;

    void monitorOntology(Path logDir, boolean accept) {
        monitor = new OntologyMonitor(wikiDir, logDir, accept);
    }

    List<OntologyMonitor.Warning> warnings() {
        return monitor == null ? List.of() : monitor.warnings();
    }

    List<OntologyMonitor.Warning> hints() {
        return monitor == null ? List.of() : monitor.hints();
    }

    public Path wikiDir() {
        return wikiDir;
    }

    public Path dataDir() {
        return dataDir;
    }

    public Ontology ontology() {
        return served;
    }

    public boolean closing() {
        return closing;
    }

    public Status status() {
        Status s = last;
        String state = building ? "building" : serving ? "ready" : "failed";
        return new Status(state, s.pages(), s.edges(), s.findings(), s.lang(), s.pagesLang(), s.builtAt(), s.buildMs(),
                s.error(), watchError, ontologyError, next.warning());
    }

    // An invalid or missing file keeps the previous ontology; true when the next rebuild uses the new one.
    public boolean loadOntology(Path file) {
        try {
            next = Ontology.load(file);
        } catch (Ontology.Invalid e) {
            ontologyError = e.getMessage();
            LOG.error("event=ontology_invalid file={} error=\"{}\" action=keep_previous", file, e.getMessage());
            return false;
        }
        ontologyError = null;
        LOG.info("event=ontology_loaded file={}", file);
        String warning = ontologyWarning(file, next);
        if (warning != null) {
            LOG.warn(warning);
        }
        return true;
    }

    static String ontologyWarning(Path file, Ontology ontology) {
        return ontology.warning() == null ? null : new AccessLog.Line().add("event", "ontology_warning")
                .add("file", file.toString()).add("warning", ontology.warning()).toString();
    }

    public void watchProblem(String problem) {
        watchError = problem;
    }

    public <T> T read(Function<Stores, T> query) {
        lock.readLock().lock();
        try {
            if (!serving) {
                throw new Building();
            }
            return query.apply(stores);
        } finally {
            lock.readLock().unlock();
        }
    }

    // Both stores are filled beside the served state; only the swap takes the write lock.
    public boolean rebuild() {
        synchronized (rebuildLock) {
            if (closed) {
                return false;
            }
            building = true;
            long start = System.nanoTime();
            Ontology ontology = next;
            try {
                Graph graph = GraphBuilder.build(VaultReader.read(wikiDir), ontology);
                String pagesLang = pagesLang(graph.nodes());
                String lang = langOverride != null ? langOverride
                        : "de".equals(pagesLang) || "en".equals(pagesLang) ? pagesLang : "de";
                stores.store().prepare(graph, ontology);
                SearchIndex.Pending pending = stores.index().prepare(graph, lang);
                try {
                    swap(graph, pending, ontology);
                } catch (RuntimeException e) {
                    try {
                        pending.rollback();
                    } catch (RuntimeException r) {
                        e.addSuppressed(r);
                    }
                    throw e;
                }
                if (monitor != null) monitor.published(ontology, graph);
                long ms = (System.nanoTime() - start) / 1_000_000;
                last = new Status("ready", graph.nodes().size(), graph.edges().size(), graph.findings().size(), lang,
                        pagesLang, Instant.now(), ms, null, null, null, null);
                LOG.info("event=build pages={} edges={} findings={} lang={} ms={}", graph.nodes().size(),
                        graph.edges().size(), graph.findings().size(), lang, ms);
                return true;
            } catch (IOException | RuntimeException e) {
                if (closing) {
                    LOG.info("event=build_aborted reason=shutdown");
                    return false;
                }
                Status s = last;
                last = new Status(s.state(), s.pages(), s.edges(), s.findings(), s.lang(), s.pagesLang(), s.builtAt(),
                        s.buildMs(), oneLine(e), null, null, null);
                LOG.error("event=build_failed", e);
                return false;
            } finally {
                building = false;
            }
        }
    }

    // A failed index commit flips the graph back, so both stores keep serving the old state.
    private void swap(Graph graph, SearchIndex.Pending pending, Ontology ontology) {
        lock.writeLock().lock();
        try {
            beforeSwap.accept(graph);
            stores.store().activate();
            try {
                pending.commit();
            } catch (RuntimeException e) {
                try {
                    stores.store().revert();
                } catch (RuntimeException r) {
                    serving = false;
                    e.addSuppressed(r);
                }
                throw e;
            }
            serving = true;
            served = ontology;
        } finally {
            lock.writeLock().unlock();
        }
    }

    // most frequent non-empty lang, ties to the alphabetically first; null when no page says
    static String pagesLang(List<Node> nodes) {
        Map<String, Integer> counts = new TreeMap<>();
        for (Node n : nodes) {
            if (n.lang() != null && !n.lang().isBlank()) {
                counts.merge(n.lang().strip(), 1, Integer::sum);
            }
        }
        return counts.entrySet().stream().max(Map.Entry.<String, Integer>comparingByValue()
                .thenComparing(Map.Entry.comparingByKey(Comparator.reverseOrder()))).map(Map.Entry::getKey).orElse(null);
    }

    static String oneLine(Throwable e) {
        String m = e.getMessage() == null ? "" : e.getMessage().lines().findFirst().orElse("");
        return e.getClass().getSimpleName() + (m.isEmpty() ? "" : ": " + m);
    }

    @Override
    public void close() {
        closing = true;
        synchronized (rebuildLock) {
            if (!closed) {
                closed = true;
                closeStores();
            }
        }
    }

    private void closeStores() {
        lock.writeLock().lock();
        try {
            serving = false;
            try {
                stores.index().close();
            } finally {
                stores.store().close();
            }
        } finally {
            lock.writeLock().unlock();
            closeQuietly(lockChannel);
        }
    }

    private static void closeQuietly(FileChannel c) {
        try {
            c.close();
        } catch (IOException e) {
            LOG.warn("event=unlock_failed error=\"{}\"", oneLine(e));
        }
    }
}
