// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import io.github.otherfren.lexikant.Model.Edge;
import io.github.otherfren.lexikant.Model.Finding;
import io.github.otherfren.lexikant.Model.Graph;
import io.github.otherfren.lexikant.Model.Node;
import io.github.otherfren.lexikant.Model.Section;
import io.github.otherfren.lexikant.Ontology.Predicate;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

// Readers share one connection under this monitor; prepare() fills the inactive schema on its own connection.
public final class H2Store implements AutoCloseable {

    public static final class StoreException extends RuntimeException {
        StoreException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public record PageView(String path, String stem, String type, String title, String summary, String lang, int bytes,
                           List<String> aliases, List<String> tags, Map<String, List<String>> props, String content) {}

    public record Entry(String path, int bytes, String title) {}

    public record Listing(int total, List<Entry> items) {}

    // direction is out or in as seen from the queried page; section -1 = front matter
    public record Link(String path, String title, String type, String predicate, String direction, String locator,
                       int section, boolean header) {}

    public record Links(int total, List<Link> items) {}

    public record Neighbor(String path, String title, String type, int distance, String predicate, String direction,
                           List<String> via) {}

    public record Neighbors(List<Neighbor> items, boolean capped) {}

    public record Candidate(String path, String title, String type, String key) {}

    // narrowed: path is the one candidate of the predicate's to types among several
    public record Resolved(String path, List<Candidate> candidates, boolean narrowed) {
        public Resolved(String path, List<Candidate> candidates) {
            this(path, candidates, false);
        }
    }

    // values is null when the key has more than MAX_VALUES distinct values
    public record KeyUse(String key, int pages, int distinct, Map<String, Integer> values, boolean declared) {}

    public record PredicateUse(String predicate, int edges, boolean declared) {}

    public record Props(List<KeyUse> keys, List<PredicateUse> predicates) {}

    public record FindingItem(String path, String detail) {}

    public record FindingGroup(String kind, int total, List<FindingItem> items) {}

    public record Stats(int nodes, int edges, int findings, Map<String, Integer> types) {}

    public static final int NEIGHBOR_CAP = 500;
    public static final int MAX_VALUES = 50;

    private static final String[] SCHEMA = {
        "CREATE TABLE IF NOT EXISTS node (path VARCHAR PRIMARY KEY, stem VARCHAR, type VARCHAR, title VARCHAR,"
                + " summary VARCHAR, lang VARCHAR, bytes INT, content VARCHAR)",
        "CREATE INDEX IF NOT EXISTS node_type ON node(type)",
        "CREATE TABLE IF NOT EXISTS node_prop (path VARCHAR, ord INT, k VARCHAR, v VARCHAR)",
        "CREATE INDEX IF NOT EXISTS node_prop_path ON node_prop(path)",
        "CREATE INDEX IF NOT EXISTS node_prop_k ON node_prop(k, v)",
        "CREATE TABLE IF NOT EXISTS node_list (path VARCHAR, kind VARCHAR, ord INT, v VARCHAR)",
        "CREATE INDEX IF NOT EXISTS node_list_path ON node_list(path)",
        "CREATE TABLE IF NOT EXISTS name (k VARCHAR, kind VARCHAR, path VARCHAR)",
        "CREATE INDEX IF NOT EXISTS name_k ON name(k, kind)",
        "CREATE TABLE IF NOT EXISTS section (path VARCHAR, ord INT, heading VARCHAR, text VARCHAR)",
        "CREATE INDEX IF NOT EXISTS section_path ON section(path)",
        "CREATE TABLE IF NOT EXISTS edge (src VARCHAR, dst VARCHAR, predicate VARCHAR, locator VARCHAR,"
                + " section INT, header BOOLEAN)",
        "CREATE INDEX IF NOT EXISTS edge_src ON edge(src, predicate)",
        "CREATE INDEX IF NOT EXISTS edge_dst ON edge(dst, predicate)",
        "CREATE TABLE IF NOT EXISTS finding (ord INT, kind VARCHAR, path VARCHAR, detail VARCHAR)",
        "CREATE INDEX IF NOT EXISTS finding_kind ON finding(kind, ord)",
    };

    private static final List<String> TABLES = List.of("node", "node_prop", "node_list", "name", "section", "edge", "finding");

    private static final List<String> GENERATIONS = List.of("G0", "G1");

    private final java.util.concurrent.ArrayBlockingQueue<H2Store> readers =
            new java.util.concurrent.ArrayBlockingQueue<>(4);
    private final Connection conn;
    private final Connection build;
    private final Object buildLock = new Object();
    // switched with the generation: resolve and props answer by the ontology the active graph was built with
    private volatile Ontology ontology;
    private volatile Set<String> symmetric;
    private Ontology preparedOntology;
    private Ontology previousOntology;
    private String active;
    // the generation activate() replaced, kept intact until the next prepare() so revert() can return to it
    private String previous;
    private boolean prepared;
    private boolean durable;
    private long remainingChars = Long.MAX_VALUE;
    Runnable duringPrepare = () -> {};

    private H2Store(Connection conn, Connection build, Ontology ontology, String active) {
        this.conn = conn;
        this.build = build;
        this.active = active;
        use(ontology);
    }

    private void use(Ontology o) {
        ontology = o;
        symmetric = o.predicates().values().stream().filter(Predicate::symmetric).map(Predicate::name)
                .collect(Collectors.toUnmodifiableSet());
    }

    public static H2Store open(Path dataDir, Ontology ontology) {
        return open(dataDir, ontology, false);
    }

    static H2Store open(Path dataDir, Ontology ontology, boolean durable) {
        try {
            Files.createDirectories(dataDir);
            // RETENTION_TIME=0 lets a rebuild reuse the space just freed; it trades crash safety, the store is disposable
            String url = "jdbc:h2:file:" + dataDir.toAbsolutePath().resolve("graph") + ";COMPRESS=TRUE"
                    + (durable ? ";WRITE_DELAY=0;MAX_MEMORY_ROWS=4096;CACHE_SIZE=65536" : ";RETENTION_TIME=0");
            boolean reopen = durable && Files.isRegularFile(dataDir.resolve("graph.mv.db"));
            Connection c = DriverManager.getConnection(url, "sa", "");
            Connection b = null;
            try (Statement s = c.createStatement()) {
                if (!reopen) for (String g : GENERATIONS) {
                    s.execute("CREATE SCHEMA IF NOT EXISTS " + g);
                    s.execute("SET SCHEMA " + g);
                    for (String ddl : SCHEMA) {
                        s.execute(ddl);
                    }
                }
                if (!reopen) s.execute("CREATE TABLE IF NOT EXISTS PUBLIC.meta (active VARCHAR)");
                String active;
                try (ResultSet rs = s.executeQuery("SELECT active FROM PUBLIC.meta")) {
                    active = rs.next() ? rs.getString(1) : null;
                }
                if (reopen && !GENERATIONS.contains(active)) throw new SQLException("Invalid active schema");
                if (active == null) {
                    active = GENERATIONS.get(0);
                    s.execute("INSERT INTO PUBLIC.meta VALUES ('" + active + "')");
                }
                s.execute("SET SCHEMA " + active);
                b = DriverManager.getConnection(url, "sa", "");
                H2Store store = new H2Store(c, b, ontology, active);
                store.durable = durable;
                if (durable) {
                    try {
                        for (int i = 0; i < 4; i++) {
                            Connection read = DriverManager.getConnection(url, "sa", "");
                            H2Store reader = new H2Store(read, b, ontology, active);
                            reader.durable = true;
                            store.readers.add(reader);
                            read.setSchema(active);
                            read.setReadOnly(true);
                        }
                    } catch (SQLException e) {
                        for (H2Store reader : store.readers) reader.conn.close();
                        throw e;
                    }
                }
                return store;
            } catch (SQLException e) {
                if (b != null) {
                    b.close();
                }
                c.close();
                throw e;
            }
        } catch (SQLException | IOException e) {
            throw new StoreException("cannot open graph store in " + dataDir, e);
        }
    }

    <T> T withReader(java.util.function.Function<H2Store, T> action) {
        try {
            H2Store reader = readers.poll(2, java.util.concurrent.TimeUnit.SECONDS);
            if (reader == null) throw new Tools.Failure("read capacity exhausted");
            Long previous = ReadBudget.begin();
            try {
                reader.remainingChars = 32L << 20;
                return action.apply(reader);
            } finally {
                ReadBudget.end(previous);
                reader.remainingChars = Long.MAX_VALUE;
                readers.add(reader);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Tools.Failure("read interrupted");
        }
    }

    @Override
    public void close() {
        synchronized (buildLock) {
            synchronized (this) {
                try {
                    try {
                        for (H2Store reader : readers) reader.conn.close();
                        build.close();
                    } finally {
                        conn.close();
                    }
                } catch (SQLException e) {
                    throw new StoreException("cannot close graph store", e);
                }
            }
        }
    }

    public void replace(Graph graph) {
        synchronized (buildLock) {
            prepare(graph);
            activate();
        }
    }

    // Fills the inactive schema; readers keep the active one until activate(). DELETE of the old rows
    // instead would keep them in H2's undo log and more than double the file per rebuild.
    public void prepare(Graph graph) {
        prepare(graph, ontology);
    }

    public void prepare(Graph graph, Ontology graphOntology) {
        synchronized (buildLock) {
            String target = inactive();
            prepared = false;
            previous = null;
            try (Statement s = build.createStatement()) {
                truncate(s, target);
                s.execute("SET SCHEMA " + target);
                build.setAutoCommit(false);
                try {
                    insert(graph);
                    duringPrepare.run();
                    build.commit();
                } catch (SQLException | RuntimeException e) {
                    build.rollback();
                    throw e;
                } finally {
                    build.setAutoCommit(true);
                }
                prepared = true;
                preparedOntology = graphOntology;
            } catch (SQLException e) {
                throw new StoreException("replace failed", e);
            }
        }
    }

    public void activate() {
        synchronized (buildLock) {
            if (!prepared) {
                throw new IllegalStateException("nothing prepared");
            }
            String old = active;
            Ontology oldOntology = ontology;
            point(inactive(), preparedOntology);
            previous = old;
            previousOntology = oldOntology;
            prepared = false;
        }
    }

    public void revert() {
        synchronized (buildLock) {
            if (previous == null) {
                throw new IllegalStateException("nothing to revert");
            }
            point(previous, previousOntology);
            previous = null;
        }
    }

    private synchronized void point(String target, Ontology o) {
        try (PreparedStatement ps = conn.prepareStatement("UPDATE PUBLIC.meta SET active = ?");
             Statement s = conn.createStatement()) {
            ps.setString(1, target);
            ps.executeUpdate();
            s.execute("SET SCHEMA " + target);
            active = target;
            use(o);
        } catch (SQLException e) {
            throw new StoreException("cannot switch generation", e);
        }
    }

    private String inactive() {
        return GENERATIONS.get(1 - GENERATIONS.indexOf(active));
    }

    private static void truncate(Statement s, String schema) throws SQLException {
        for (String t : TABLES) {
            s.execute("TRUNCATE TABLE " + schema + "." + t);
        }
    }

    Connection writer() throws SQLException {
        build.setSchema(active);
        return build;
    }

    private static final class Batch {
        private final PreparedStatement[] statements;
        private int rows;
        private long bytes;

        Batch(PreparedStatement... statements) { this.statements = statements; }

        void add(PreparedStatement statement, int chars) throws SQLException {
            statement.addBatch();
            rows++;
            bytes += chars * 2L;
            if (rows >= 5000 || bytes >= (8L << 20)) flush();
        }

        void flush() throws SQLException {
            if (rows == 0) return;
            for (var statement : statements) {
                statement.executeBatch();
                statement.clearBatch();
            }
            rows = 0;
            bytes = 0;
        }
    }

    void insert(Graph graph) throws SQLException {
        try (PreparedStatement node = build.prepareStatement("INSERT INTO node VALUES (?, ?, ?, ?, ?, ?, ?, ?)");
             PreparedStatement prop = build.prepareStatement("INSERT INTO node_prop VALUES (?, ?, ?, ?)");
             PreparedStatement list = build.prepareStatement("INSERT INTO node_list VALUES (?, ?, ?, ?)");
             PreparedStatement name = build.prepareStatement(durable
                     ? "INSERT INTO name VALUES (?, ?, ?, ?)" : "INSERT INTO name VALUES (?, ?, ?)");
             PreparedStatement section = build.prepareStatement("INSERT INTO section VALUES (?, ?, ?, ?)")) {
            Batch batch = new Batch(node, prop, list, name, section);
            for (Node n : graph.nodes()) {
                String p = n.path();
                node.setString(1, p);
                node.setString(2, n.stem());
                node.setString(3, n.type());
                node.setString(4, n.title());
                node.setString(5, n.summary());
                node.setString(6, n.lang());
                node.setInt(7, n.content().getBytes(StandardCharsets.UTF_8).length);
                node.setString(8, n.content());
                batch.add(node, n.content().length() + n.summary().length());
                int ord = 0;
                for (var e : n.props().entrySet()) {
                    List<String> values = e.getValue();
                    if (durable && values.isEmpty()) values = java.util.Collections.singletonList(null);
                    for (String v : values) {
                        prop.setString(1, p);
                        prop.setInt(2, ord++);
                        prop.setString(3, e.getKey());
                        prop.setString(4, v);
                        batch.add(prop, p.length() + (v == null ? 0 : v.length()));
                    }
                }
                addList(batch, list, p, "alias", n.aliases());
                addList(batch, list, p, "tag", n.tags());
                Set<List<String>> names = new LinkedHashSet<>();
                names.add(List.of(p, "path"));
                if (p.endsWith(".md")) {
                    names.add(List.of(p.substring(0, p.length() - 3), "path"));
                }
                names.add(List.of(n.title(), "title"));
                n.aliases().forEach(a -> names.add(List.of(a, "alias")));
                names.add(List.of(n.stem(), "stem"));
                for (List<String> kv : names) {
                    String key = LinkResolver.normalize(kv.get(0));
                    if (!key.isEmpty()) {
                        name.setString(1, key);
                        name.setString(2, kv.get(1));
                        name.setString(3, p);
                        if (durable) name.setString(4, n.type());
                        batch.add(name, key.length() + p.length());
                    }
                }
                for (Section s : n.sections()) {
                    section.setString(1, p);
                    section.setInt(2, s.ord());
                    section.setString(3, s.heading());
                    section.setString(4, s.text());
                    batch.add(section, s.text().length() + s.heading().length() + p.length());
                }
            }
            batch.flush();
        }
        try (PreparedStatement edge = build.prepareStatement("INSERT INTO edge VALUES (?, ?, ?, ?, ?, ?)")) {
            Batch batch = new Batch(edge);
            for (Edge e : graph.edges()) {
                edge.setString(1, e.src());
                edge.setString(2, e.dst());
                edge.setString(3, e.predicate());
                if (e.locator() == null) {
                    edge.setNull(4, Types.VARCHAR);
                } else {
                    edge.setString(4, e.locator());
                }
                edge.setInt(5, e.section());
                edge.setBoolean(6, e.header());
                batch.add(edge, e.src().length() + e.dst().length() + e.predicate().length()
                        + (e.locator() == null ? 0 : e.locator().length()));
            }
            batch.flush();
        }
        try (PreparedStatement finding = build.prepareStatement("INSERT INTO finding VALUES (?, ?, ?, ?)")) {
            Batch batch = new Batch(finding);
            int ord = 0;
            for (Finding f : graph.findings()) {
                finding.setInt(1, ord++);
                finding.setString(2, f.kind());
                finding.setString(3, f.path());
                finding.setString(4, f.detail());
                batch.add(finding, f.detail().length() + f.path().length());
            }
            batch.flush();
        }
    }

    private static void addList(Batch batch, PreparedStatement ps, String path, String kind, List<String> values) throws SQLException {
        for (int i = 0; i < values.size(); i++) {
            ps.setString(1, path);
            ps.setString(2, kind);
            ps.setInt(3, i);
            ps.setString(4, values.get(i));
            batch.add(ps, path.length() + values.get(i).length());
        }
    }

    private String column(ResultSet rs, int index) throws SQLException {
        String value = rs.getString(index);
        if (value != null && (remainingChars -= value.length()) < 0)
            throw new Tools.Failure("read budget exceeded, reduce limit or narrow filters");
        return value;
    }

    public synchronized Optional<PageView> get(String path) {
        try {
            List<String> aliases = new ArrayList<>();
            List<String> tags = new ArrayList<>();
            try (ResultSet rs = query("SELECT kind, v FROM node_list WHERE path = ? ORDER BY kind, ord", path)) {
                while (rs.next()) {
                    (column(rs, 1).equals("alias") ? aliases : tags).add(column(rs, 2));
                }
            }
            Map<String, List<String>> props = new LinkedHashMap<>();
            try (ResultSet rs = query("SELECT k, v FROM node_prop WHERE path = ? ORDER BY ord", path)) {
                while (rs.next()) {
                    var values = props.computeIfAbsent(column(rs, 1), k -> new ArrayList<>());
                    String value = column(rs, 2);
                    if (value != null) values.add(value);
                }
            }
            try (ResultSet rs = query(
                    "SELECT stem, type, title, summary, lang, bytes, content FROM node WHERE path = ?", path)) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new PageView(path, column(rs, 1), column(rs, 2), column(rs, 3),
                        column(rs, 4), column(rs, 5), rs.getInt(6), List.copyOf(aliases), List.copyOf(tags),
                        props, column(rs, 7)));
            }
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    // after: continue behind this path, null from the start
    public synchronized Listing list(String prefix, String after, int limit) {
        String folder = folderPattern(prefix);
        try {
            int total;
            try (ResultSet rs = folder.equals("%") ? query("SELECT COUNT(*) FROM node")
                    : query("SELECT COUNT(*) FROM node WHERE path LIKE ? ESCAPE '\\'", folder)) {
                rs.next();
                total = rs.getInt(1);
            }
            List<Entry> items = new ArrayList<>();
            try (ResultSet rs = query("SELECT path, bytes, title FROM node WHERE path LIKE ? ESCAPE '\\' AND path > ?"
                    + " ORDER BY path FETCH NEXT ? ROWS ONLY", folder, after == null ? "" : after, Math.max(0, limit))) {
                while (rs.next()) {
                    items.add(new Entry(column(rs, 1), rs.getInt(2), column(rs, 3)));
                }
            }
            return new Listing(total, items);
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    // "a/b", "a/b/" and "/a/b" all mean the folder a/b; empty means everything
    static String folder(String prefix) {
        String p = prefix == null ? "" : prefix.strip();
        while (p.startsWith("/")) {
            p = p.substring(1);
        }
        while (p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }

    private static String folderPattern(String prefix) {
        String p = folder(prefix);
        return p.isEmpty() ? "%" : p.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "/%";
    }

    private record Adjacency(String sql, List<Object> args) {}

    private Adjacency adjacency(String path, String direction, String predicate) {
        String dir = direction == null ? "both" : direction;
        if (!Set.of("out", "in", "both").contains(dir)) {
            throw new IllegalArgumentException("direction must be out, in or both: " + direction);
        }
        List<String> parts = new ArrayList<>();
        List<Object> args = new ArrayList<>();
        for (boolean outgoing : new boolean[]{true, false}) {
            String natural = outgoing ? "out" : "in";
            String shown = dir.equals("in") ? "in" : "out";
            boolean onlySymmetric = !dir.equals("both") && !dir.equals(natural);
            if (onlySymmetric && symmetric.isEmpty()) continue;
            String symmetricTest = symmetric.isEmpty() ? "FALSE" : "e.predicate IN ("
                    + String.join(",", java.util.Collections.nCopies(symmetric.size(), "?")) + ")";
            String label = "'" + natural + "'";
            if (!shown.equals(natural)) {
                label = "CASE WHEN " + symmetricTest + " THEN '" + shown + "' ELSE '" + natural + "' END";
                args.addAll(symmetric);
            }
            String part = "SELECT " + label + " AS direction,e." + (outgoing ? "dst" : "src")
                    + " AS path,e.predicate,e.locator,e.section,e.header FROM edge e WHERE e."
                    + (outgoing ? "src" : "dst") + "=?";
            args.add(path);
            if (predicate != null) {
                part += " AND e.predicate=?";
                args.add(predicate);
            }
            if (onlySymmetric) {
                part += " AND " + symmetricTest;
                args.addAll(symmetric);
            }
            parts.add(part);
        }
        return new Adjacency("(" + String.join(" UNION ALL ", parts) + ") a", args);
    }

    public synchronized Links links(String path, String direction, String predicate, int offset, int limit) {
        return links(path, direction, predicate, offset, limit, null);
    }

    synchronized Links links(String path, String direction, String predicate, int offset, int limit,
                             Continuation after) {
        Adjacency a = adjacency(path, direction, predicate);
        try {
            int total;
            try (ResultSet rs = query("SELECT COUNT(*) FROM " + a.sql(), a.args().toArray())) {
                rs.next();
                total = rs.getInt(1);
            }
            if (limit == 0) return new Links(total, List.of());
            if (after != null && after.path() != null) {
                if (after.predicate() == null || after.direction() == null) throw new Tools.Failure("invalid continuation");
                String sql = "(SELECT * FROM " + a.sql() + " WHERE (CASE WHEN direction='out' THEN 0 ELSE 1 END,"
                        + "predicate,path,CASE WHEN header THEN 0 ELSE 1 END,section,locator IS NOT NULL,COALESCE(locator,''))"
                        + " > (?,?,?,?,?,?,?)) a";
                a.args().addAll(List.of(after.direction().equals("out") ? 0 : 1, after.predicate(), after.path(),
                        after.header() ? 0 : 1, after.section(), after.locator() != null,
                        after.locator() == null ? "" : after.locator()));
                a = new Adjacency(sql, a.args());
            }
            return new Links(total, linksPage(a, false, offset, limit));
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    private List<Link> linksPage(Adjacency a, boolean walk, int offset, int limit) throws SQLException {
        String fields = walk ? "DISTINCT a.path,n.title,n.type,a.predicate,a.direction,NULL,0,FALSE"
                : "a.path,n.title,n.type,a.predicate,a.direction,a.locator,a.section,a.header";
        String order = walk ? "a.predicate,a.path,a.direction DESC"
                : "a.direction DESC,a.predicate,a.path,a.header DESC,a.section,a.locator NULLS FIRST";
        String sql = "SELECT " + fields + " FROM " + a.sql() + " JOIN node n ON n.path=a.path ORDER BY "
                + order + " OFFSET ? ROWS FETCH NEXT ? ROWS ONLY";
        List<Object> args = new ArrayList<>(a.args());
        args.add(Math.max(0, offset));
        args.add(Math.max(0, limit));
        List<Link> out = new ArrayList<>();
        try (ResultSet rs = query(sql, args.toArray())) {
            while (rs.next()) out.add(new Link(column(rs, 1), column(rs, 2), column(rs, 3),
                    column(rs, 4), column(rs, 5), column(rs, 6), rs.getInt(7), rs.getBoolean(8)));
        }
        return out;
    }

    public synchronized Neighbors neighbors(String path, String predicate, String direction, int depth,
                                            boolean transitive) {
        if (transitive && predicate == null) {
            throw new IllegalArgumentException("a transitive walk needs a predicate");
        }
        int maxDepth = transitive ? Integer.MAX_VALUE : depth >= 2 ? 2 : 1;
        int budget = 100_000;
        try {
            Set<String> seen = new HashSet<>(Set.of(path));
            Map<String, List<String>> viaOf = new HashMap<>(Map.of(path, List.of()));
            List<Neighbor> result = new ArrayList<>();
            List<String> frontier = List.of(path);
            boolean capped = false;
            for (int distance = 1; distance <= maxDepth && !frontier.isEmpty() && !capped; distance++) {
                List<Neighbor> level = new ArrayList<>();
                walk:
                for (String from : frontier) {
                    int cap = Math.min(4096, budget);
                    List<Link> adj = linksPage(adjacency(from, direction, predicate), true, 0, cap + 1);
                    budget -= Math.min(cap, adj.size());
                    if (adj.size() > cap) {
                        capped = true;
                        adj.removeLast();
                    }
                    for (Link l : adj) {
                        if (seen.contains(l.path())) {
                            continue;
                        }
                        if (result.size() + level.size() >= NEIGHBOR_CAP) {
                            capped = true;
                            break walk;
                        }
                        seen.add(l.path());
                        List<String> via = new ArrayList<>(viaOf.get(from));
                        if (!from.equals(path)) {
                            via.add(from);
                        }
                        viaOf.put(l.path(), List.copyOf(via));
                        level.add(new Neighbor(l.path(), l.title(), l.type(), distance, l.predicate(), l.direction(),
                                List.copyOf(via)));
                    }
                    if (capped) break;
                }
                level.sort(Comparator.comparing(Neighbor::path));
                result.addAll(level);
                frontier = level.stream().map(Neighbor::path).toList();
            }
            return new Neighbors(result, capped);
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    public synchronized Resolved resolve(String name) {
        return resolve(name, null);
    }

    // with a predicate, several candidates narrow by its to types as the graph builder does
    public synchronized Resolved resolve(String name, String predicate) {
        return resolvePage(name, predicate, null, Integer.MAX_VALUE).resolution();
    }

    record ResolutionPage(Resolved resolution, int total, String next) {}

    // Select the binding across all hits, independently of the requested candidate window.
    synchronized ResolutionPage resolvePage(String name, String predicate, String after, int limit) {
        Predicate p = predicate == null ? null : ontology.predicates().get(predicate);
        Set<String> toTypes = p == null ? Set.of() : p.to();
        String normalized = LinkResolver.normalize(name);
        List<String> kinds = new ArrayList<>();
        kinds.add("path");
        kinds.addAll(ontology.linkKeys());
        for (String kind : kinds) {
            List<Candidate> items = new ArrayList<>();
            int total = 0;
            int allowed = 0;
            String first = null;
            String narrowed = null;
            String next = null;
            try (ResultSet rs = query("SELECT DISTINCT n.path,n.title,n.type FROM name m JOIN node n ON n.path=m.path"
                    + " WHERE m.k=? AND m.kind=? ORDER BY n.path", normalized, kind)) {
                while (rs.next()) {
                    String path = rs.getString(1);
                    if (++total == 1) first = path;
                    if (toTypes.contains(rs.getString(3))) {
                        allowed++;
                        narrowed = path;
                    }
                    if (after == null || path.compareTo(after) > 0) {
                        if (items.size() < limit) items.add(new Candidate(path, column(rs, 2), column(rs, 3), kind));
                        else if (!items.isEmpty()) next = items.getLast().path();
                    }
                    if (kind.equals("path")) break;
                }
            } catch (SQLException e) {
                throw failure(e);
            }
            if (total > 0) {
                boolean uniqueType = total > 1 && allowed == 1;
                return new ResolutionPage(new Resolved(total == 1 ? first : uniqueType ? narrowed : null,
                        items, uniqueType), total, next);
            }
        }
        return new ResolutionPage(new Resolved(null, List.of()), 0, null);
    }

    public synchronized Props props() {
        try {
            Map<String, int[]> counts = new TreeMap<>();
            try (ResultSet rs = query("SELECT k, COUNT(DISTINCT path), COUNT(DISTINCT v) FROM node_prop WHERE v IS NOT NULL GROUP BY k")) {
                while (rs.next()) {
                    counts.put(column(rs, 1), new int[] {rs.getInt(2), rs.getInt(3)});
                }
            }
            Map<String, Map<String, Integer>> values = new HashMap<>();
            try (ResultSet rs = query("SELECT k, v, COUNT(DISTINCT path) c FROM node_prop WHERE v IS NOT NULL AND k IN"
                    + " (SELECT k FROM node_prop WHERE v IS NOT NULL GROUP BY k HAVING COUNT(DISTINCT v) <= ?)"
                    + " GROUP BY k, v ORDER BY k, c DESC, v", MAX_VALUES)) {
                while (rs.next()) {
                    values.computeIfAbsent(column(rs, 1), k -> new LinkedHashMap<>()).put(column(rs, 2), rs.getInt(3));
                }
            }
            List<KeyUse> keys = new ArrayList<>();
            counts.forEach((k, c) -> keys.add(new KeyUse(k, c[0], c[1], values.get(k), declaredKey(k))));
            List<PredicateUse> predicates = new ArrayList<>();
            try (ResultSet rs = query("SELECT predicate, COUNT(*) FROM edge GROUP BY predicate ORDER BY predicate")) {
                while (rs.next()) {
                    String p = column(rs, 1);
                    predicates.add(new PredicateUse(p, rs.getInt(2),
                            ontology.predicates().containsKey(p) || p.equals(ontology.plainLink())));
                }
            }
            return new Props(keys, predicates);
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    private boolean declaredKey(String key) {
        return ontology.allowsKey("", key) || ontology.types().keySet().stream().anyMatch(t -> ontology.allowsKey(t, key));
    }

    public synchronized List<FindingGroup> findings(String kind, int limit) {
        return findings(kind, 0, limit);
    }

    // offset and limit apply to each kind's items; total counts them all
    public synchronized List<FindingGroup> findings(String kind, int offset, int limit) {
        try {
            Map<String, Integer> totals = new LinkedHashMap<>();
            String all = durable ? "SELECT kind,n FROM finding_counts WHERE n>0 ORDER BY kind"
                    : "SELECT kind,COUNT(*) FROM finding GROUP BY kind ORDER BY kind";
            String one = durable ? "SELECT kind,n FROM finding_counts WHERE kind=? AND n>0"
                    : "SELECT kind,COUNT(*) FROM finding WHERE kind=? GROUP BY kind";
            try (ResultSet rs = kind == null ? query(all) : query(one, kind)) {
                while (rs.next()) {
                    totals.put(column(rs, 1), rs.getInt(2));
                }
            }
            List<FindingGroup> out = new ArrayList<>();
            for (var t : totals.entrySet()) {
                List<FindingItem> items = new ArrayList<>();
                String order = durable ? "path,ord" : "ord";
                try (ResultSet rs = query("SELECT path, detail FROM finding WHERE kind = ? ORDER BY " + order
                        + " OFFSET ? ROWS FETCH NEXT ? ROWS ONLY", t.getKey(), Math.max(0, offset), Math.max(0, limit))) {
                    while (rs.next()) {
                        items.add(new FindingItem(column(rs, 1), column(rs, 2)));
                    }
                }
                out.add(new FindingGroup(t.getKey(), t.getValue(), items));
            }
            return out;
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    synchronized void sources(String targetPath, String predicate, java.util.function.Consumer<String> visitor)
            throws SQLException {
        Adjacency a = adjacency(targetPath, "in", predicate);
        try (ResultSet rs = query("SELECT DISTINCT path FROM " + a.sql(), a.args().toArray())) {
            while (rs.next()) {
                ReadBudget.remaining();
                visitor.accept(rs.getString(1));
            }
        }
    }

    record Dangling(String name, int count, List<String> examples) {}
    record DanglingPage(int total, List<Dangling> items) {}

    record FindingSlice(List<FindingGroup> groups, String next) {}

    synchronized FindingSlice slice(String kind, int offset, int limit, Continuation after) {
        if (after == null) return new FindingSlice(findings(kind, offset, limit), null);
        try {
            int total;
            try (ResultSet rs = query("SELECT n FROM finding_counts WHERE kind=?", kind)) {
                if (!rs.next() || rs.getInt(1) == 0) return new FindingSlice(List.of(), null);
                total = rs.getInt(1);
            }
            List<FindingItem> items = new ArrayList<>();
            String next = null;
            try (ResultSet rs = query("SELECT path,detail,ord FROM finding WHERE kind=? AND (path,ord)>(?,?)"
                    + " ORDER BY path,ord LIMIT ?", kind, after.path() == null ? "" : after.path(),
                    after.section(), limit + 1)) {
                int ordinal = 0;
                while (rs.next()) {
                    if (items.size() == limit) {
                        next = after.after(items.getLast().path(), ordinal);
                        break;
                    }
                    items.add(new FindingItem(column(rs, 1), column(rs, 2)));
                    ordinal = rs.getInt(3);
                }
            }
            return new FindingSlice(List.of(new FindingGroup(kind, total, items)), next);
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    synchronized DanglingPage dangling(int offset, int limit, Continuation after) {
        String name = "CASE WHEN LOCATE(' -> ',detail)=0 THEN detail ELSE SUBSTRING(detail,LOCATE(' -> ',detail)+4) END";
        String from = " FROM finding WHERE kind='dangling_link'";
        if (durable) {
            name = "target";
            from = " FROM dangling_source WHERE TRUE";
        }
        try {
            int total;
            try (ResultSet rs = query(durable ? "SELECT COUNT(*) FROM dangling_counts"
                    : "SELECT COUNT(DISTINCT " + name + ")" + from)) {
                rs.next();
                total = rs.getInt(1);
            }
            List<Dangling> items = new ArrayList<>();
            String group = durable ? "SELECT target,n FROM dangling_counts"
                    : "SELECT " + name + " AS target,COUNT(DISTINCT path) AS n" + from + " GROUP BY target";
            String sql = "SELECT target,n FROM (" + group + ") WHERE n<? OR (n=? AND target>?)"
                    + " ORDER BY n DESC,target OFFSET ? ROWS FETCH NEXT ? ROWS ONLY";
            int n = after == null || after.path() == null ? Integer.MAX_VALUE : after.section();
            try (ResultSet groups = query(sql, n, n, after == null ? null : after.path(),
                    offset, after == null ? limit : limit + 1)) {
                while (groups.next()) {
                    String target = groups.getString(1);
                    List<String> examples = new ArrayList<>();
                    try (ResultSet rs = query("SELECT DISTINCT path" + from + " AND " + name
                            + "=? ORDER BY path LIMIT ?", target, limit)) {
                        while (rs.next()) examples.add(column(rs, 1));
                    }
                    items.add(new Dangling(target, groups.getInt(2), examples));
                }
            }
            return new DanglingPage(total, items);
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    public synchronized Set<String> sourcesLinkingTo(String targetPath, String predicate) {
        try {
            Set<String> out = new LinkedHashSet<>();
            sources(targetPath, predicate, out::add);
            return out;
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    public synchronized Stats stats() {
        try {
            int[] counts = new int[3];
            String[] tables = {"node", "edge", "finding"};
            for (int i = 0; i < 3; i++) {
                try (ResultSet rs = query("SELECT COUNT(*) FROM " + tables[i])) {
                    rs.next();
                    counts[i] = rs.getInt(1);
                }
            }
            Map<String, Integer> types = new TreeMap<>();
            try (ResultSet rs = query("SELECT type, COUNT(*) FROM node GROUP BY type")) {
                while (rs.next()) {
                    types.put(column(rs, 1), rs.getInt(2));
                }
            }
            return new Stats(counts[0], counts[1], counts[2], types);
        } catch (SQLException e) {
            throw failure(e);
        }
    }

    // the statement closes with its result set
    private ResultSet query(String sql, Object... args) throws SQLException {
        int timeout = ReadBudget.seconds();
        PreparedStatement ps = conn.prepareStatement(sql);
        try {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            ps.setQueryTimeout(timeout);
            ps.closeOnCompletion();
            return ps.executeQuery();
        } catch (SQLException e) {
            ps.close();
            throw e;
        }
    }

    private static StoreException failure(SQLException e) {
        return new StoreException("graph query failed", e);
    }
}
