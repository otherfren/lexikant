// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import static io.github.otherfren.lexikant.StateFile.JSON;

import io.github.otherfren.lexikant.GraphBuilder.Parsed;
import io.github.otherfren.lexikant.GraphBuilder.Reference;
import io.github.otherfren.lexikant.GraphBuilder.Target;
import io.github.otherfren.lexikant.Model.Edge;
import io.github.otherfren.lexikant.Model.Finding;
import io.github.otherfren.lexikant.Model.Graph;
import io.github.otherfren.lexikant.Model.Node;
import io.github.otherfren.lexikant.Model.Section;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;

// Only the serialized writer uses this connection. All full-import commits are in an unpublished directory.
final class SnapshotGraph implements AutoCloseable {
    static final class Rebuild extends RuntimeException {
        Rebuild(String reason) { super(reason); }
    }

    private static final long PAGE_LIMIT = 8L << 20;
    private static final long DELTA_LIMIT = 64L << 20;
    private static final int FANOUT = 10_000;
    private final Path root;
    private final Ontology ontology;
    private final H2Store store;
    private final Connection db;
    private final Map<String, PreparedStatement> statements = new HashMap<>();
    private final Set<String> affected = new TreeSet<>();
    private final Set<String> endpoints = new TreeSet<>();
    private final Map<String, Integer> wordDelta = new HashMap<>();
    private long work;
    private long inFlight;
    private int rows;
    private boolean full;
    private String phase;
    private String through = "";
    private Path directory;
    private java.nio.file.FileStore volume;
    private final java.util.function.BooleanSupplier stopping;
    private final Map<String, Integer> danglingDelta = new HashMap<>();
    private final Map<String, Integer> findingDelta = new HashMap<>();
    private final Map<String, long[]> pairs = new HashMap<>();

    SnapshotGraph(Path root, Ontology ontology, H2Store store) throws SQLException {
        this(root, ontology, store, () -> false);
    }

    SnapshotGraph(Path root, Ontology ontology, H2Store store, java.util.function.BooleanSupplier stopping)
            throws SQLException {
        this.stopping = stopping;
        this.root = root;
        this.ontology = ontology;
        this.store = store;
        db = store.writer();
        db.setAutoCommit(false);
    }

    private PreparedStatement bind(String sql, Object... args) throws SQLException {
        PreparedStatement ps = statements.get(sql);
        if (ps == null) {
            ps = db.prepareStatement(sql);
            statements.put(sql, ps);
        }
        for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
        return ps;
    }

    private void write(String sql, Object... args) {
        try {
            long started = ImportTiming.start();
            bind(sql, args).executeUpdate();
            ImportTiming.WRITE_SQL.finish(started);
        } catch (SQLException e) {
            throw new H2Store.StoreException("Snapshot write failed", e);
        }
    }

    private interface Row { void read(ResultSet rs) throws SQLException; }

    private void scan(String sql, Row row, Object... args) {
        try (ResultSet rs = bind(sql, args).executeQuery()) {
            while (rs.next()) row.read(rs);
        } catch (SQLException e) {
            throw new H2Store.StoreException("Snapshot query failed", e);
        }
    }

    String value(String sql, Object... args) {
        try (ResultSet rs = bind(sql, args).executeQuery()) {
            return rs.next() ? rs.getString(1) : null;
        } catch (SQLException e) {
            throw new H2Store.StoreException("Snapshot lookup failed", e);
        }
    }

    int count(String sql, Object... args) {
        String n = value(sql, args);
        return n == null ? 0 : Integer.parseInt(n);
    }

    void commit() throws SQLException {
        if (phase != null) {
            flushMetrics();
            write("UPDATE progress SET phase=?, through_path=?", phase, through);
        }
        db.commit();
    }

    @Override
    public void close() throws SQLException {
        try {
            db.rollback();
            db.setAutoCommit(true);
        } finally {
            for (PreparedStatement ps : statements.values()) ps.close();
        }
    }

    private void checkpoint(long bytes, int records) {
        if (!full) {
            work += bytes + 256L * records;
            if (work > DELTA_LIMIT) throw new Rebuild("delta exceeds 64 MiB");
            return;
        }
        inFlight += bytes;
        rows += records;
        if (rows >= 5000 || inFlight >= (8L << 20)) {
            try {
                if (stopping.getAsBoolean()) throw new IllegalStateException("shutdown");
                if (volume != null) PublishedBuild.checkSpace(volume, 0);
                commit();
            } catch (SQLException | IOException e) {
                throw new H2Store.StoreException("Checkpoint failed", e);
            }
            rows = 0;
            inFlight = 0;
        }
    }

    private void checkRoot() throws IOException {
        if (!Files.isDirectory(root)) throw new IOException("Wiki unavailable: " + root);
    }

    private String relative(Path file) {
        return root.relativize(file).toString().replace(file.getFileSystem().getSeparator(), "/");
    }

    private record Source(byte[] bytes, long modified) {}

    private Source stable(String key) throws IOException {
        long started = ImportTiming.start();
        try {
            return readStable(key);
        } finally {
            ImportTiming.READ.finish(started);
        }
    }

    private Source readStable(String key) throws IOException {
        if (stopping.getAsBoolean()) throw new IOException("shutdown");
        Path file = root.resolve(key);
        if (!file.normalize().startsWith(root) || !file.toRealPath().startsWith(root.toRealPath())) {
            throw new IOException("Path outside wiki: " + key);
        }
        for (int attempt = 0; attempt < 3; attempt++) {
            var before = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!before.isRegularFile() || before.size() > PAGE_LIMIT) {
                throw new IOException("Expected regular Markdown file up to 8 MiB: " + key);
            }
            byte[] data;
            try (var stream = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                data = stream.readNBytes((int) before.size() + 1);
            }
            var after = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (data.length == before.size() && after.size() == before.size()
                    && before.lastModifiedTime().equals(after.lastModifiedTime())
                    && java.util.Objects.equals(before.fileKey(), after.fileKey())) return new Source(data, after.lastModifiedTime().toMillis());
        }
        throw new IOException("Unstable input: " + key);
    }

    private Iterable<String> paths() {
        return paths("");
    }

    private Iterable<String> paths(String after) {
        return () -> new Iterator<>() {
            Iterator<String> batch = List.<String>of().iterator();
            boolean exhausted;
            String last = after;
            public boolean hasNext() {
                if (!batch.hasNext() && !exhausted) {
                    List<String> next = new ArrayList<>();
                    scan("SELECT path FROM inventory WHERE path > ? ORDER BY path LIMIT 128",
                            rs -> next.add(rs.getString(1)), last);
                    batch = next.iterator();
                    exhausted = next.size() < 128;
                }
                return batch.hasNext();
            }
            public String next() {
                if (!hasNext()) throw new java.util.NoSuchElementException();
                return last = batch.next();
            }
        };
    }

    void load(Path directory, boolean resume, Consumer<String> hook) throws IOException, SQLException {
        full = true;
        this.directory = directory;
        volume = Files.getFileStore(directory);
        checkRoot();
        if (resume) {
            phase = value("SELECT phase FROM progress");
            through = value("SELECT through_path FROM progress");
            if (phase == null || through == null || !List.of("parse", "resolve", "audit", "index").contains(phase))
                throw new Rebuild("unknown checkpoint");
            verifyInput();
        } else {
            inventory();
            hook.accept("parse");
        }
        if (phase.equals("parse")) {
            parseInventory();
            advance("resolve", hook);
        }
        if (phase.equals("resolve")) {
            write("CREATE INDEX IF NOT EXISTS name_resolution ON name(k,kind,path,node_type)");
            write("CREATE INDEX IF NOT EXISTS dependency_key ON dependency(k,path)");
            write("CREATE INDEX IF NOT EXISTS edge_pair ON edge(src,dst,predicate)");
            for (String path : paths(through)) {
                through = path;
                resolve(path);
            }
            advance("audit", hook);
        }
        if (phase.equals("audit")) {
            write("CREATE INDEX IF NOT EXISTS edge_dst ON edge(dst,predicate)");
            for (String path : paths(through)) {
                through = path;
                audit(path);
            }
            advance("index", hook);
        }
        // Dictionary and Lucene construction restart as a unit.
        if (resume) write("TRUNCATE TABLE frequency");
        phase = null;
    }

    private void verifyInput() throws IOException {
        long[] count = {0};
        try {
            VaultReader.discover(root, file -> {
                String path = relative(file);
                count[0]++;
                String expected = value("SELECT COALESCE(digest,'') FROM inventory WHERE path=?", path);
                try {
                    if (expected == null || (!expected.isEmpty() && !expected.equals(VaultReader.digest(stable(path).bytes()))))
                        throw new Rebuild("input changed during interruption");
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        if (count[0] != count("SELECT COUNT(*) FROM inventory")) throw new Rebuild("input files removed");
    }

    private void advance(String next, Consumer<String> hook) throws SQLException {
        write("SET WRITE_DELAY 0");
        phase = next;
        through = "";
        commit();
        write("CHECKPOINT");
        write("CHECKPOINT SYNC");
        hook.accept(next);
        write("SET WRITE_DELAY 500");
    }

    private void inventory() throws IOException, SQLException {
        // Bulk loading does not need the durability policy of a published transaction.
        write("SET WRITE_DELAY 500");
        write("DROP INDEX name_k");
        write("ALTER TABLE name ADD COLUMN node_type VARCHAR");
        write("DROP INDEX edge_dst");
        write("CREATE TABLE inventory(path VARCHAR PRIMARY KEY, digest VARCHAR, refs VARCHAR, words VARCHAR, input_bytes BIGINT, ref_count INT, section_count INT, modified BIGINT)");
        write("CREATE TABLE dependency(k VARCHAR, path VARCHAR)");
        write("CREATE INDEX dep_path ON dependency(path)");
        write("CREATE INDEX name_path ON name(path)");
        write("CREATE INDEX node_stem ON node(stem)");
        write("CREATE INDEX finding_path ON finding(path,kind)");
        write("CREATE INDEX finding_order ON finding(kind,path,ord)");
        write("CREATE TABLE finding_counts(kind VARCHAR PRIMARY KEY, n BIGINT)");
        write("CREATE TABLE dangling_source(target VARCHAR, path VARCHAR, PRIMARY KEY(target,path))");
        write("CREATE INDEX dangling_path ON dangling_source(path)");
        write("CREATE TABLE dangling_counts(target VARCHAR PRIMARY KEY, n BIGINT)");
        write("CREATE INDEX dangling_order ON dangling_counts(n DESC,target)");
        write("CREATE TABLE assertion(owner VARCHAR, src VARCHAR, dst VARCHAR, predicate VARCHAR,"
                + " locator VARCHAR, section INT, header BOOLEAN)");
        write("CREATE INDEX assertion_owner ON assertion(owner)");
        write("CREATE INDEX assertion_pair ON assertion(src,dst,predicate)");

        write("CREATE TABLE frequency(word VARCHAR PRIMARY KEY, n BIGINT)");
        write("CREATE TABLE languages(lang VARCHAR PRIMARY KEY, n BIGINT)");
        write("CREATE TABLE pairs(predicate VARCHAR PRIMARY KEY, links BIGINT, reciprocal BIGINT)");
        write("CREATE TABLE publication(revision VARCHAR, lang VARCHAR, published VARCHAR, dictionary_digest VARCHAR, documents BIGINT)");
        VaultReader.discover(root, file -> {
            write("INSERT INTO inventory(path) VALUES(?)", relative(file));
            checkpoint(0, 1);
        });
        write("CREATE TABLE progress(phase VARCHAR, through_path VARCHAR)");
        write("INSERT INTO progress VALUES('parse','')");
        phase = "parse";
        commit();
    }

    private long documentDelta;

    private record ParsedFile(Parsed page, String digest, int size, long modified) {}

    private ParsedFile parse(String path, Source source) {
        byte[] bytes = source.bytes();
        Parsed parsed = GraphBuilder.parse(VaultReader.parse(root, root.resolve(path), bytes), ontology);
        return new ParsedFile(parsed, VaultReader.digest(bytes), bytes.length, source.modified());
    }

    private void parseInventory() throws IOException, SQLException {
        // Reserve room for the next maximum-size input before reading it. Consume futures in path order.
        var queue = new ArrayDeque<java.util.concurrent.Future<ParsedFile>>();
        long pending = 0;
        var paths = paths(through).iterator();
        try (var workers = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            while (paths.hasNext() || !queue.isEmpty()) {
                while (queue.size() < 128 && pending <= (16L << 20) - PAGE_LIMIT && paths.hasNext()) {
                    String path = paths.next();
                    Source data = stable(path);
                    pending += data.bytes().length;
                    queue.add(workers.submit(() -> parse(path, data)));
                }
                ParsedFile file = queue.removeFirst().get();
                through = file.page().node().path();
                install(file);
                pending -= file.size();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Parser interrupted", e);
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IOException("Parser failed", e.getCause());
        }
    }

    private void install(ParsedFile file) throws SQLException {
        Parsed parsed = file.page();
        String path = parsed.node().path();
        Node n = parsed.node();
        long started = ImportTiming.start();
        store.insert(new Graph(List.of(n), List.of(), List.of()));
        ImportTiming.PAGE_SQL.finish(started);
        var targets = new LinkedHashSet<String>();
        for (Reference r : parsed.references()) targets.add(LinkResolver.normalize(r.target()));
        for (String target : targets) write("INSERT INTO dependency VALUES(?, ?)", target, path);
        documentDelta += Math.max(1, n.sections().size());
        write("MERGE INTO inventory(path,digest,refs,input_bytes,ref_count,section_count,modified) KEY(path) VALUES(?,?,?,?,?,?,?)",
                path, file.digest(), JSON.writeValueAsString(parsed.references()), file.size(),
                parsed.references().size(), n.sections().size(), file.modified());
        if (!n.lang().isBlank()) {
            write("MERGE INTO languages KEY(lang) VALUES(?,?)", n.lang().strip(),
                    1 + count("SELECT n FROM languages WHERE lang=?", n.lang().strip()));
        }
        findings(parsed.findings());
        checkpoint(file.size() * 3L, targets.size() + n.sections().size() + n.props().size() + 6);
    }

    String language() {
        return value("SELECT lang FROM languages WHERE n>0 ORDER BY n DESC,lang LIMIT 1");
    }

    private Target lookup(String name, Set<String> allowed) {
        String key = LinkResolver.normalize(name);
        Target path = candidate(key, "path", allowed);
        if (path.matched()) return path;
        for (String kind : ontology.linkKeys()) {
            Target result = candidate(key, kind, allowed);
            if (result.matched()) return result;
        }
        return path;
    }

    private Target candidate(String key, String kind, Set<String> allowed) {
        String sql = "SELECT path,node_type FROM name WHERE k=? AND kind=? ORDER BY path";
        try (ResultSet rs = bind(sql, key, kind).executeQuery()) {
            Target first = null;
            Target narrowed = null;
            int matches = 0;
            String prior = null;
            while (rs.next()) {
                if (rs.getString(1).equals(prior)) continue;
                prior = rs.getString(1);
                Target hit = new Target(rs.getString(1), rs.getString(2), true);
                if (kind.equals("path")) return hit;
                if (++matches == 1) first = hit;
                if (allowed.contains(hit.type())) {
                    if (narrowed != null) return new Target(null, null, true);
                    narrowed = hit;
                }
            }
            if (matches == 1) return first;
            return narrowed == null ? new Target(null, null, matches > 0) : narrowed;
        } catch (SQLException e) {
            throw new H2Store.StoreException("Name lookup failed", e);
        }
    }

    private void findings(List<Finding> list) {
        Set<String> seen = new HashSet<>();
        int ord = 0;
        for (Finding f : list) {
            addFinding(ord++, f.kind(), f.path(), f.detail());
            if (f.kind().equals("dangling_link")) {
                int at = f.detail().indexOf(" -> ");
                String name = at < 0 ? f.detail() : f.detail().substring(at + 4);
                if (seen.add(name)) {
                    write("INSERT INTO dangling_source VALUES(?,?)", name, f.path());
                    danglingDelta.merge(name, 1, Integer::sum);
                }
            }
        }
    }

    private void addFinding(int ord, String kind, String path, String detail) {
        write("INSERT INTO finding VALUES(?,?,?,?)", ord, kind, path, detail);
        findingDelta.merge(kind, 1, Integer::sum);
    }

    private void deleteFindings(String path, String condition) {
        String where = " WHERE path=?" + condition;
        scan("SELECT kind,COUNT(*) FROM finding" + where + " GROUP BY kind", rs ->
                findingDelta.merge(rs.getString(1), -rs.getInt(2), Integer::sum), path);
        write("DELETE FROM finding" + where, path);
    }

    private boolean symmetric(String predicate) {
        var p = ontology.predicates().get(predicate);
        return p != null && p.symmetric();
    }

    private static final String KEY = "src=? AND dst=? AND predicate=? AND header=? AND locator IS NOT DISTINCT FROM ?";

    private void refresh(Edge edge) {
        Object[] args = {edge.src(), edge.dst(), edge.predicate(), edge.header(), edge.locator()};
        write("DELETE FROM edge WHERE " + KEY, args);
        write("INSERT INTO edge SELECT src,dst,predicate,locator,section,header FROM assertion WHERE "
                + KEY + " ORDER BY owner LIMIT 1", args);
    }

    private void resolve(String path) throws SQLException {
        String raw = value("SELECT refs FROM inventory WHERE path=?", path);
        if (raw == null) return;
        List<Reference> refs = List.of(JSON.readValue(raw, Reference[].class));
        String type = value("SELECT type FROM node WHERE path=?", path);
        Graph resolved = GraphBuilder.resolved(ontology, path, type, refs, this::lookup);
        List<Edge> directed = new ArrayList<>();
        for (Edge e : resolved.edges()) {
            if (!full) {
                endpoints.add(e.dst());
                endpoints.add(e.src());
            }
            if (symmetric(e.predicate())) {
                write("INSERT INTO assertion VALUES(?,?,?,?,?,?,?)", path, e.src(), e.dst(), e.predicate(),
                        e.locator(), e.section(), e.header());
                refresh(e);
            } else {
                directed.add(e);
            }
        }
        adjustPairs(directed, 1);
        if (!directed.isEmpty()) store.insert(new Graph(List.of(), directed, List.of()));
        findings(resolved.findings());
        checkpoint(raw.length() * 2L, refs.size() + 1);
    }

    private void audit(String path) {
        String stem = value("SELECT stem FROM node WHERE path=?", path);
        if (stem == null) return;
        String title = value("SELECT title FROM node WHERE path=?", path);
        String normalized = LinkResolver.normalize(title);
        if (value("SELECT 1 FROM node WHERE stem=? AND path<>? LIMIT 1", stem, path) != null)
            addFinding(0, "duplicate_stem", path, stem);
        if (value("SELECT 1 FROM name WHERE k=? AND kind='title' AND path<>? LIMIT 1", normalized, path) != null)
            addFinding(0, "duplicate_title", path, title);
        Set<String> names = new LinkedHashSet<>();
        names.add(normalized);
        scan("SELECT v FROM node_list WHERE path=? AND kind='alias' ORDER BY ord",
                rs -> names.add(LinkResolver.normalize(rs.getString(1))), path);
        int ord = 0;
        for (String name : names) {
            if (value("SELECT 1 FROM name m WHERE m.k=? AND m.path<>? AND m.kind IN ('title','alias')"
                    + " AND (? OR NOT EXISTS(SELECT 1 FROM name x WHERE x.path=m.path AND x.k=m.k AND x.kind='title'))"
                    + " LIMIT 1", name, path, !normalized.equals(name)) != null) {
                addFinding(ord++, "duplicate_name", path, name);
            }
        }
        orphan(path);
        checkpoint(0, 1 + ord);
    }

    private void orphan(String path) {
        if (value("SELECT 1 FROM node WHERE path=? AND type<>'meta'", path) == null) return;
        if (value("SELECT 1 FROM edge WHERE dst=? LIMIT 1", path) != null) return;
        if (value("SELECT 1 FROM assertion WHERE src=? LIMIT 1", path) == null)
            addFinding(0, "orphan", path, "");
    }

    private void dependents(String key) {
        scan("SELECT path FROM dependency WHERE k=? LIMIT 10001", rs -> depend(rs.getString(1)), key);
        scan("SELECT path FROM name WHERE k=? LIMIT 10001", rs -> depend(rs.getString(1)), key);
    }

    private void depend(String path) {
        affected.add(path);
        if (affected.size() > FANOUT) throw new Rebuild("more than 10000 dependents");
    }

    private Set<String> bindings(String path) {
        Set<String> names = new HashSet<>();
        scan("SELECT k,kind FROM name WHERE path=?", rs -> names.add(rs.getString(2) + ":" + rs.getString(1)), path);
        return names;
    }

    private void remove(String path, boolean german) {
        documentDelta -= count("SELECT GREATEST(1,section_count) FROM inventory WHERE path=?", path);
        String lang = value("SELECT lang FROM node WHERE path=?", path);
        if (lang != null && !lang.isBlank()) write("UPDATE languages SET n=n-1 WHERE lang=?", lang.strip());
        if (german) {
            String words = value("SELECT words FROM inventory WHERE path=?", path);
            if (words != null) {
                Map<?, ?> counts = JSON.readValue(words, Map.class);
                counts.forEach((word, n) -> wordDelta.merge((String) word, -((Number) n).intValue(), Integer::sum));
            }
        }
        for (String table : List.of("node", "name", "node_prop", "node_list", "section", "inventory",
                "dependency")) write("DELETE FROM " + table + " WHERE path=?", path);
        deleteFindings(path, "");
    }

    private void clearLinks(String path) {
        List<Edge> removed = new ArrayList<>();
        scan("SELECT dst,predicate FROM edge WHERE src=?", rs -> {
            String dst = rs.getString(1);
            if (!symmetric(rs.getString(2))) {
                endpoints.add(dst);
                removed.add(new Edge(path, dst, rs.getString(2), null, 0, false));
            }
            checkpoint(0, 1);
        }, path);
        adjustPairs(removed, -1);
        if (ontology.predicates().values().stream().noneMatch(Ontology.Predicate::symmetric)) {
            write("DELETE FROM edge WHERE src=?", path);
        } else {
            List<String> predicates = new ArrayList<>();
            scan("SELECT DISTINCT predicate FROM edge WHERE src=?", rs -> predicates.add(rs.getString(1)), path);
            for (String p : predicates) {
                if (!symmetric(p)) write("DELETE FROM edge WHERE src=? AND predicate=?", path, p);
            }
            List<Edge> old = new ArrayList<>();
            scan("SELECT src,dst,predicate,locator,section,header FROM assertion WHERE owner=?", rs ->
                    old.add(edge(rs)), path);
            write("DELETE FROM assertion WHERE owner=?", path);
            for (Edge e : old) {
                endpoints.add(e.src());
                endpoints.add(e.dst());
                refresh(e);
            }
        }
        scan("SELECT target FROM dangling_source WHERE path=?", rs ->
                danglingDelta.merge(rs.getString(1), -1, Integer::sum), path);
        write("DELETE FROM dangling_source WHERE path=?", path);
        deleteFindings(path, " AND kind IN ('orphan','duplicate_name','duplicate_title',"
                + "'duplicate_stem','dangling_link','ambiguous_link','from_violation','to_violation','same_type_violation')");
    }

    private static Edge edge(ResultSet rs) throws SQLException {
        return new Edge(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getInt(5), rs.getBoolean(6));
    }

    // Read every file for an offline/overflow audit. An incomplete traversal never produces a delete set.
    Set<String> changes(boolean metadataOnly) throws IOException {
        checkRoot();
        Set<String> changed = new TreeSet<>();
        try {
            VaultReader.discoverWithAttributes(root, (file, attrs) -> {
                String path = relative(file);
                try {
                    if (stopping.getAsBoolean()) throw new IOException("shutdown");
                    if (metadataOnly && value("SELECT path FROM inventory WHERE path=? AND modified=? AND input_bytes=?",
                            path, attrs.lastModifiedTime().toMillis(), attrs.size()) != null) return;
                    // A checkout can change every timestamp without changing any content.
                    if (!VaultReader.digest(stable(path).bytes()).equals(value("SELECT digest FROM inventory WHERE path=?", path))) {
                        changed.add(path);
                        if (changed.size() > FANOUT) throw new Rebuild("bulk import");
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        for (String path : paths()) {
            if (stopping.getAsBoolean()) throw new IOException("shutdown");
            if (Files.notExists(root.resolve(path), LinkOption.NOFOLLOW_LINKS)) {
                changed.add(path);
                if (changed.size() > FANOUT) throw new Rebuild("bulk deletion");
            }
        }
        checkRoot();
        return changed;
    }

    Set<String> edit(Set<String> dirty, boolean german) throws IOException, SQLException {
        checkRoot();
        Set<String> changed = new TreeSet<>();
        for (String path : dirty) {
            Path file = root.resolve(path);
            String digest = value("SELECT digest FROM inventory WHERE path=?", path);
            Source data = Files.notExists(file, LinkOption.NOFOLLOW_LINKS) ? null : stable(path);
            if (data == null ? digest == null : VaultReader.digest(data.bytes()).equals(digest)) continue;
            changed.add(path);
            depend(path);
            Set<String> old = bindings(path);
            String type = value("SELECT type FROM node WHERE path=?", path);
            remove(path, german);
            if (data != null) install(parse(path, data));
            Set<String> current = bindings(path);
            if (!old.equals(current) || !java.util.Objects.equals(type, value("SELECT type FROM node WHERE path=?", path))) {
                old.addAll(current);
                for (String binding : old) dependents(binding.substring(binding.indexOf(':') + 1));
            }
        }
        checkRoot();
        for (String path : affected) clearLinks(path);
        for (String path : affected) resolve(path);
        for (String path : affected) audit(path);
        endpoints.removeAll(affected);
        for (String path : endpoints) {
            deleteFindings(path, " AND kind='orphan'");
            orphan(path);
        }
        return changed;
    }

    // The writer must also see its own uncommitted changes. Read only one node and its sections at a time.
    private Node node(String path) {
        if (stopping.getAsBoolean()) throw new IllegalStateException("shutdown");
        List<String> aliases = new ArrayList<>(), tags = new ArrayList<>();
        Map<String, List<String>> props = new java.util.LinkedHashMap<>();
        List<Section> sections = new ArrayList<>();
        scan("SELECT kind,v FROM node_list WHERE path=? ORDER BY ord",
                rs -> (rs.getString(1).equals("tag") ? tags : aliases).add(rs.getString(2)), path);
        scan("SELECT k,v FROM node_prop WHERE path=? ORDER BY ord", rs -> {
            var values = props.computeIfAbsent(rs.getString(1), k -> new ArrayList<>());
            if (rs.getString(2) != null) values.add(rs.getString(2));
        }, path);
        scan("SELECT ord,heading,text FROM section WHERE path=? ORDER BY ord", rs ->
                sections.add(new Section(rs.getInt(1), rs.getString(2), rs.getString(3))), path);
        try (ResultSet rs = bind("SELECT stem,type,title,summary,lang FROM node WHERE path=?", path).executeQuery()) {
            if (!rs.next()) return null;
            return new Node(path, rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                    aliases, tags, props, "", sections);
        } catch (SQLException e) {
            throw new H2Store.StoreException("Reading page for indexing", e);
        }
    }

    Iterable<Node> nodes(Set<String> changed) {
        Iterable<String> keys = full ? paths() : changed;
        return () -> java.util.stream.StreamSupport.stream(keys.spliterator(), false)
                .map(this::node).filter(java.util.Objects::nonNull).iterator();
    }

    Set<String> dictionary(Set<String> changed, Set<String> previous) throws SQLException, IOException {
        for (Node node : nodes(changed)) {
            Map<String, Integer> words = SearchIndex.words(node);
            write("UPDATE inventory SET words=? WHERE path=?", JSON.writeValueAsString(words), node.path());
            words.forEach((word, n) -> wordDelta.merge(word, n, Integer::sum));
            if (full && wordDelta.size() >= 5000) flushWords();
        }
        flushWords();
        if (!full) return previous;
        commit();
        return DiskDictionary.create(directory, bind("SELECT word FROM frequency WHERE n>=? ORDER BY word",
                SearchIndex.MIN_WORD_COUNT));
    }

    private void flushWords() {
        for (var entry : wordDelta.entrySet()) {
            if (entry.getValue() == 0) continue;
            String word = entry.getKey();
            long old = Long.parseLong(java.util.Objects.requireNonNullElse(value("SELECT n FROM frequency WHERE word=?", word), "0"));
            long next = old + entry.getValue();
            if (!full && (old >= SearchIndex.MIN_WORD_COUNT) != (next >= SearchIndex.MIN_WORD_COUNT)) {
                throw new Rebuild("German dictionary changed");
            }
            if (next == 0) write("DELETE FROM frequency WHERE word=?", word);
            else write("MERGE INTO frequency KEY(word) VALUES(?,?)", word, next);
            checkpoint(0, 1);
        }
        wordDelta.clear();
    }

    private void adjustPairs(List<Edge> directed, int sign) {
        Set<List<String>> seen = new HashSet<>();
        for (Edge e : directed) {
            if (!ontology.predicates().containsKey(e.predicate()) || !seen.add(List.of(e.predicate(), e.dst()))) continue;
            long[] totals = pairs.computeIfAbsent(e.predicate(), k -> new long[2]);
            totals[0] += sign;
            if (value("SELECT 1 FROM edge WHERE src=? AND dst=? AND predicate=? LIMIT 1",
                    e.dst(), e.src(), e.predicate()) != null) totals[1] += 2L * sign;
        }
    }

    record Summary(int pages, int edges, int findings, Map<String, Integer> counts,
                   List<OntologyMonitor.Warning> hints, String language, String pageLanguage,
                   String revision, java.time.Instant published, String dictionaryDigest, long documents) {}

    Summary summary() {
        Map<String, Integer> counts = new java.util.TreeMap<>();
        scan("SELECT kind,n FROM finding_counts WHERE n>0", rs -> counts.put(rs.getString(1), rs.getInt(2)));
        List<OntologyMonitor.Warning> hints = new ArrayList<>();
        scan("SELECT predicate,links,reciprocal FROM pairs WHERE links>=20 AND reciprocal*5>=links*4", rs ->
                hints.add(new OntologyMonitor.Warning("possible_symmetry", rs.getString(1), null,
                        Map.of("links", rs.getInt(2), "reciprocal", rs.getLong(3)))));
        return new Summary(count("SELECT COUNT(*) FROM node"), count("SELECT COUNT(*) FROM edge"),
                count("SELECT COUNT(*) FROM finding"), counts, hints, value("SELECT lang FROM publication"), language(),
                value("SELECT revision FROM publication"), java.time.Instant.parse(value("SELECT published FROM publication")),
                value("SELECT dictionary_digest FROM publication"), Long.parseLong(value("SELECT documents FROM publication")));
    }

    void durable() {
        write("SET RETENTION_TIME 45000");
        write("SET WRITE_DELAY 0");
        sync();
    }

    void sync() {
        write("CHECKPOINT SYNC");
    }

    private void flushMetrics() {
        danglingDelta.forEach((key, delta) -> {
            if (delta == 0) return;
            int n = count("SELECT n FROM dangling_counts WHERE target=?", key) + delta;
            if (n == 0) write("DELETE FROM dangling_counts WHERE target=?", key);
            else write("MERGE INTO dangling_counts KEY(target) VALUES(?,?)", key, n);
        });
        danglingDelta.clear();
        findingDelta.forEach((kind, delta) -> write("MERGE INTO finding_counts KEY(kind) VALUES(?,?)",
                kind, count("SELECT n FROM finding_counts WHERE kind=?", kind) + delta));
        pairs.forEach((key, delta) -> {
            scan("SELECT links, reciprocal FROM pairs WHERE predicate=?", rs -> {
                delta[0] += rs.getLong(1);
                delta[1] += rs.getLong(2);
            }, key);
            write("MERGE INTO pairs KEY(predicate) VALUES(?,?,?)", key, delta[0], delta[1]);
        });
        findingDelta.clear();
        pairs.clear();
    }

    void publish(String revision, String lang, String timestamp, String dictionaryDigest) {
        flushMetrics();
        // Resumed imports may have written sections in a different process.
        long documents = full
                ? Long.parseLong(value("SELECT COALESCE(SUM(GREATEST(1,section_count)),0) FROM inventory"))
                : Long.parseLong(value("SELECT documents FROM publication")) + documentDelta;
        write("DELETE FROM publication");
        write("INSERT INTO publication VALUES(?,?,?,?,?)", revision, lang, timestamp, dictionaryDigest, documents);
    }

    Map<String, Long> volumeMetrics() {
        Map<String, Long> result = new HashMap<>();
        scan("SELECT SUM(input_bytes),SUM(ref_count),SUM(section_count) FROM inventory", rs -> {
            result.put("bytes", rs.getLong(1));
            result.put("rawReferences", rs.getLong(2));
            result.put("sections", rs.getLong(3));
        });
        return result;
    }

    void export(Consumer<Edge> edges, Consumer<Finding> findings) {
        scan("SELECT src,dst,predicate,locator,section,header FROM edge", rs -> edges.accept(edge(rs)));
        scan("SELECT kind,path,detail FROM finding", rs ->
                findings.accept(new Finding(rs.getString(1), rs.getString(2), rs.getString(3))));
    }
}
