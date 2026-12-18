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
import java.util.Set;
import java.sql.SQLException;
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

    public record Stores(H2Store store, SearchIndex index) implements AutoCloseable {
        public void close() {
            try {
                index.close();
            } finally {
                store.close();
            }
        }
    }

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
    private Stores stores;
    private boolean snapshots;
    private String rootKey;
    private ChangeQueue queue;
    private volatile long verifiedSequence;
    private volatile long barrierWaitUs;
    private volatile long barrierHeldUs;
    private volatile long fallbackCount;
    private volatile long fallbackMs;
    private volatile String fallbackReason;
    private boolean checkMetadata;
    private volatile PublishedBuild current;
    private volatile boolean reconciling;
    private volatile Instant verified;
    private volatile int pendingCount;
    Consumer<String> checkpoint = phase -> {};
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
            if (Files.exists(data.resolve("CURRENT")) || Files.exists(data.resolve("PREVIOUS"))
                    || Files.exists(data.resolve("STAGING"))) {
                throw new IllegalStateException("Snapshot data directory requires --snapshots");
            }
            Stores stores;
            try {
                stores = openStores(data, ontology, false);
            } catch (H2Store.StoreException e) {
                Path graph = data.resolve("graph.mv.db");
                try {
                    if (!(e.getCause() instanceof SQLException sql) || !Files.isRegularFile(graph)
                            || (sql.getErrorCode() != org.h2.api.ErrorCode.FILE_CORRUPTED_1
                            && Files.size(graph) >= 8192)) throw e;
                    Path quarantined = graph.resolveSibling("graph.corrupt-" + java.util.UUID.randomUUID());
                    Files.move(graph, quarantined);
                    LOG.warn("event=graph_quarantined path={}", quarantined);
                } catch (IOException failure) {
                    e.addSuppressed(failure);
                    throw e;
                }
                stores = openStores(data, ontology, false);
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

    static Stores openStores(Path data, Ontology ontology, boolean durable) {
        H2Store store = H2Store.open(data, ontology, durable);
        try {
            return new Stores(store, SearchIndex.open(data));
        } catch (RuntimeException e) {
            store.close();
            throw e;
        }
    }

    public static Engine openSnapshots(Path wikiDir, Ontology ontology, Path dataDir, String langOverride) {
        Path data = dataDir.toAbsolutePath().normalize();
        Path wiki = wikiDir.toAbsolutePath().normalize();
        if (data.startsWith(wiki)) throw new IllegalArgumentException("Use a snapshot directory outside the wiki");
        FileChannel channel = lock(data);
        Engine engine = new Engine(wiki, ontology, data, langOverride, channel, null);
        engine.snapshots = true;
        engine.queue = new ChangeQueue(engine::change);
        engine.reconciling = true;
        try {
            if (Files.isSymbolicLink(data.resolve("builds")))
                throw new IllegalArgumentException("Expected a local snapshot builds directory");
            if (Files.exists(data.resolve("graph.mv.db")) || Files.exists(data.resolve("index"))) {
                throw new IllegalArgumentException("Use a separate data directory for --snapshots");
            }
            engine.rootKey = PublishedBuild.rootKey(wiki);
            if (data.toRealPath().startsWith(wiki.toRealPath()))
                throw new IllegalArgumentException("Use a snapshot directory outside the wiki");
        } catch (IOException | RuntimeException e) {
            closeQuietly(channel);
            throw new IllegalArgumentException(e.getMessage(), e);
        }
        try {
            PublishedBuild saved = PublishedBuild.reopen(data, wiki, ontology, langOverride);
            if (saved != null) {
                engine.install(saved, ontology, 0);
                engine.checkMetadata = true;
                engine.building = false;
            }
        } catch (IOException | SQLException | RuntimeException e) {
            LOG.warn("event=snapshot_rejected error=\"{}\"", oneLine(e));
        }
        return engine;
    }

    private void install(PublishedBuild build, Ontology ontology, long elapsed) {
        current = build;
        stores = build.stores();
        served = ontology;
        var s = build.summary();
        last = new Status("ready", s.pages(), s.edges(), s.findings(), s.language(), s.pageLanguage(), s.published(),
                elapsed, null, null, null, null);
        serving = true;
        if (!monitorPending) publishMonitor();
    }

    private void publishMonitor() {
        if (monitor == null || current == null) return;
        var s = current.summary();
        monitor.published(served, s.pages(), s.edges(), s.counts(), s.hints());
    }

    String revision() {
        PublishedBuild build = current;
        return build == null ? null : build.summary().revision();
    }

    void scheduleVerification(Path ontology) {
        queue.periodic(() -> {
            try {
                if (watchError != null && ontology != null) loadOntology(ontology);
            } finally {
                enqueue(null);
            }
        });
    }

    void enqueue(Set<String> changes) {
        queue.offer(changes);
    }

    void freshness(Map<String, Object> status) {
        if (!snapshots) return;
        PublishedBuild build = current;
        status.put("revision", build == null ? null : build.summary().revision());
        status.put("published_at", build == null ? null : build.summary().published().toString());
        status.put("reconciling", reconciling);
        status.put("last_verified_at", verified == null ? null : verified.toString());
        status.put("pending_count", queue.pending(pendingCount));
        status.put("event_sequence", queue.sequence());
        status.put("verified_sequence", verifiedSequence);
        status.put("publication_wait_us", barrierWaitUs);
        status.put("publication_held_us", barrierHeldUs);
        status.put("fallback_count", fallbackCount);
        status.put("last_fallback_ms", fallbackMs);
        status.put("last_fallback_reason", fallbackReason);
        Instant oldest = queue.oldest();
        status.put("oldest_pending_at", oldest == null ? null : oldest.toString());
    }

    private String effective(String language) {
        return langOverride != null ? langOverride : "en".equals(language) ? "en" : "de";
    }

    private static long elapsed(long start) {
        return (System.nanoTime() - start) / 1_000_000;
    }

    private long enterPublication() {
        long before = System.nanoTime();
        lock.writeLock().lock();
        long acquired = System.nanoTime();
        barrierWaitUs = (acquired - before) / 1000;
        return acquired;
    }

    private void exitPublication(long acquired) {
        barrierHeldUs = (System.nanoTime() - acquired) / 1000;
        lock.writeLock().unlock();
    }

    private void stage(Ontology ontology, long start) throws IOException, SQLException {
        Path resume = PublishedBuild.interrupted(dataDir, wikiDir, ontology, langOverride);
        if (resume != null) {
            try {
                stage(ontology, start, resume, true);
                return;
            } catch (SnapshotGraph.Rebuild | H2Store.StoreException | SQLException e) {
                LOG.warn("event=discard_checkpoint reason={}", oneLine(e));
            }
        }
        Path dir = PublishedBuild.staging(dataDir, wikiDir, ontology, langOverride, current);
        stage(ontology, start, dir, false);
    }

    private void stage(Ontology ontology, long start, Path dir, boolean resume) throws IOException, SQLException {
        Stores fresh = openStores(dir, ontology, true);
        boolean installed = false;
        try {
            SnapshotGraph.Summary summary;
            try (var graph = new SnapshotGraph(wikiDir, ontology, fresh.store(), this::closing)) {
                graph.load(dir, resume, checkpoint);
                String lang = effective(graph.language());
                Set<String> words = lang.equals("de") ? graph.dictionary(Set.of(), Set.of()) : Set.of();
                checkpoint.accept("analyze");
                String revision = dir.getFileName() + "/1";
                fresh.index().prepare(graph.nodes(Set.of()), lang, words, null, revision, List.of()).commit();
                checkpoint.accept("verify");
                graph.publish(revision, lang, Instant.now().toString(), fresh.index().dictionaryDigest());
                graph.commit();
                graph.durable();
                summary = graph.summary();
                fresh.index().verify(summary);
                if (summary.pages() != graph.count("SELECT COUNT(*) FROM inventory"))
                    throw new IOException("Incomplete import");
            }
            if (summary.pages() == 0 && current == null && PublishedBuild.rootReplaced(dataDir, wikiDir))
                throw new IOException("Empty replacement wiki root, check the source mount");
            checkpoint.accept("beforeReplay");
            long through = queue.sequence();
            PublishedBuild build = update(new PublishedBuild(dir, fresh, summary), ontology, null, start, false);
            if (!next.digest.equals(ontology.digest)) throw new IOException("Ontology changed during import");
            Path obsolete = current == null ? null : PublishedBuild.prior(dataDir);
            checkRoot();
            Stores old;
            long acquired = enterPublication();
            try {
                checkpoint.accept("beforePointer");
                build.publish(dataDir, wikiDir, ontology, langOverride, current);
                old = stores;
                install(build, ontology, elapsed(start));
                installed = true;
                verifiedSequence = through;
                verified = Instant.now();
                checkpoint.accept("afterPointer");
            } finally {
                exitPublication(acquired);
            }
            checkpoint.accept("beforeCleanup");
            if (old != null) old.close();
            try {
                PublishedBuild.retire(dataDir, obsolete);
                checkpoint.accept("afterCleanup");
            } catch (IOException | RuntimeException e) {
                LOG.warn("event=rollback_cleanup_failed error={}", oneLine(e));
            }
        } finally {
            if (!installed) fresh.close();
        }
    }

    private PublishedBuild update(PublishedBuild base, Ontology ontology, Set<String> dirty, long start, boolean live)
            throws IOException, SQLException {
        Stores selected = base.stores();
        try (var graph = new SnapshotGraph(wikiDir, ontology, selected.store(), this::closing)) {
            var old = base.summary();
            Set<String> keys = dirty == null ? graph.changes(false) : dirty;
            pendingCount = keys.size();
            Set<String> changed = graph.edit(keys, old.language().equals("de"));
            if (changed.isEmpty()) return base;
            String lang = effective(graph.language());
            if (!lang.equals(old.language())) throw new SnapshotGraph.Rebuild("language changed");
            Set<String> words = lang.equals("de") ? graph.dictionary(changed, selected.index().words()) : Set.of();
            String previous = old.revision();
            long sequence = Long.parseLong(previous.substring(previous.indexOf('/') + 1)) + 1;
            String revision = base.directory().getFileName() + "/" + sequence;
            graph.publish(revision, lang, Instant.now().toString(), old.dictionaryDigest());
            var summary = graph.summary();
            var pending = selected.index().prepare(graph.nodes(changed), lang, words, previous, revision, changed);
            try {
                checkpoint.accept("beforeLucene");
                pending.commitDisk();
                pending.verifyDocuments(summary.documents());
                checkpoint.accept("afterLucene");
                checkRoot();
                long acquired = live ? enterPublication() : 0;
                try {
                    checkpoint.accept("beforeSql");
                    graph.commit();
                    graph.sync();
                    checkpoint.accept("afterSql");
                    pending.refresh();
                    PublishedBuild nextBuild = new PublishedBuild(base.directory(), selected, summary);
                    if (live) install(nextBuild, ontology, elapsed(start));
                    checkpoint.accept("afterSwap");
                    return nextBuild;
                } catch (SQLException | RuntimeException e) {
                    if (live) serving = false;
                    throw e;
                } finally {
                    if (live) exitPublication(acquired);
                }
            } finally {
                pending.rollback();
            }
        }
    }

    private void checkRoot() throws IOException {
        if (!rootKey.equals(PublishedBuild.rootKey(wikiDir))) throw new IOException("Wiki root replaced");
    }

    boolean change(Set<String> dirty) {
        if (!snapshots) return rebuild();
        synchronized (rebuildLock) {
            if (closing || closed) return false;
            long start = System.nanoTime();
            Ontology ontology = next;
            // A failed batch may contain changes absent from the next watcher notification.
            if (last.error() != null) dirty = null;
            reconciling = dirty == null;
            building = !serving;
            try {
                checkRoot();
                if (!serving || !served.digest.equals(ontology.digest)) {
                    stage(ontology, start);
                } else {
                    try {
                        if (dirty == null && checkMetadata) {
                            Set<String> initial;
                            try (var graph = new SnapshotGraph(wikiDir, ontology, current.stores().store(), this::closing)) {
                                initial = graph.changes(true);
                            }
                            if (!initial.isEmpty()) update(current, ontology, initial, start, true);
                            checkMetadata = false;
                            checkpoint.accept("metadataChecked");
                        }
                        long through = queue.sequence();
                        update(current, ontology, dirty, start, true);
                        if (dirty == null) verifiedSequence = through;
                    } catch (SnapshotGraph.Rebuild e) {
                        LOG.info("event=staged_fallback reason={}", e.getMessage());
                        fallbackCount++;
                        fallbackReason = e.getMessage();
                        long before = System.nanoTime();
                        try {
                            stage(ontology, start);
                            checkMetadata = false;
                        } finally {
                            fallbackMs = elapsed(before);
                        }
                    }
                }
                if (dirty == null) verified = Instant.now();
                if (monitorPending && verified != null) {
                    lock.writeLock().lock();
                    try {
                        monitorPending = false;
                        publishMonitor();
                    } finally {
                        lock.writeLock().unlock();
                    }
                }
                if (last.error() != null && current != null) {
                    Status s = last;
                    last = new Status("ready", s.pages(), s.edges(), s.findings(), s.lang(), s.pagesLang(),
                            s.builtAt(), s.buildMs(), null, null, null, null);
                }
                return true;
            } catch (IOException | SQLException | RuntimeException e) {
                Status s = last;
                last = new Status(s.state(), s.pages(), s.edges(), s.findings(), s.lang(), s.pagesLang(), s.builtAt(),
                        s.buildMs(), oneLine(e), null, null, null);
                LOG.error("event=snapshot_failed error={}", oneLine(e));
                return false;
            } finally {
                building = false;
                pendingCount = 0;
                reconciling = false;
            }
        }
    }

    private OntologyMonitor monitor;
    private boolean monitorPending;

    void monitorOntology(Path logDir, boolean accept) {
        monitor = new OntologyMonitor(wikiDir, logDir, accept);
        // An offline edit can make a reopened snapshot unsuitable as an accepted baseline.
        monitorPending = snapshots && current != null && verified == null;
        if (!monitorPending) publishMonitor();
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

    <T> T consistent(java.util.function.Supplier<T> query) {
        lock.readLock().lock();
        try {
            return query.get();
        } finally {
            lock.readLock().unlock();
        }
    }

    public <T> T read(Function<Stores, T> query) {
        lock.readLock().lock();
        try {
            if (!serving) {
                throw new Building();
            }
            Stores selected = stores;
            if (!snapshots) return query.apply(selected);
            return selected.store().withReader(reader -> query.apply(new Stores(reader, selected.index())));
        } finally {
            lock.readLock().unlock();
        }
    }

    // Both stores are filled beside the served state; only the swap takes the write lock.
    public boolean rebuild() {
        if (snapshots) return change(null);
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
                String lang = effective(pagesLang);
                stores.store().prepare(graph, ontology);
                SearchIndex.Pending pending = stores.index().prepare(graph, lang);
                try {
                    swap(graph, pending, ontology, lang, pagesLang, start);
                } catch (RuntimeException e) {
                    try {
                        pending.rollback();
                    } catch (RuntimeException r) {
                        e.addSuppressed(r);
                    }
                    throw e;
                }
                LOG.info("event=build pages={} edges={} findings={} lang={} ms={}", graph.nodes().size(),
                        graph.edges().size(), graph.findings().size(), lang, last.buildMs());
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
    private void swap(Graph graph, SearchIndex.Pending pending, Ontology ontology, String lang,
                      String pagesLang, long start) {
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
            if (monitor != null) monitor.published(ontology, graph);
            last = new Status("ready", graph.nodes().size(), graph.edges().size(), graph.findings().size(), lang,
                    pagesLang, Instant.now(), elapsed(start), null, null, null, null);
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
        if (queue != null) queue.close();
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
            if (stores != null) stores.close();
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
