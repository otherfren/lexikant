// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import io.github.otherfren.lexikant.H2Store.FindingGroup;
import io.github.otherfren.lexikant.SearchIndex.Filter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

// Read tools mirroring moltrepublic's wiki_* names, arguments and reply keys.
public final class Tools {

    public static final class Failure extends RuntimeException {
        public Failure(String message) {
            super(message, null, false, false);
        }
    }

    public record Def(String name, String description, Map<String, Object> schema,
                      Function<Map<String, Object>, Map<String, Object>> handler) {}

    public static final String INSTRUCTIONS = "lexikant is a read-only view of one Markdown wiki as a typed graph"
            + " (pages, typed links, ontology findings) with BM25 full-text search. Start with wiki_search, read a"
            + " page with wiki_get, follow its relations with wiki_links or wiki_neighbors. wiki_health reports the"
            + " index state and schema problems.";

    static final int MAX_LIMIT = 500;
    static final int DEFAULT_LIMIT = 100;
    static final int MAX_QUERY = 2000;
    private static final String DANGLING = "dangling_link";
    private static final String ORPHAN = "orphan";

    private final Engine engine;
    private final List<Def> defs;

    public Tools(Engine engine) {
        this.engine = engine;
        this.defs = List.of(
                new Def("wiki_search", """
                        BM25 search over the wiki's sections, best first, at most 2 hits per page. `query` is Lucene \
                        syntax: words (any may match, more rank higher), +must, -not, "phrase", prefix*, title:word. \
                        Stemming and compound splitting follow this instance's language (wiki_health status.lang). \
                        Filters, all must hold: `type`, `folder`, `tags` (all present), `props` (front-matter pairs, \
                        values as wiki_props shows them), `relation` (pages linking to `target`, under `predicate` if \
                        given). No query but a filter lists the matching pages; neither finds nothing. Page with \
                        `limit` (1-50, default 10) and `cursor` (the reply's next_cursor).""",
                        schema(Map.of(
                                "query", prop("string", "Lucene query text"),
                                "type", prop("string", "front matter type"),
                                "folder", prop("string", "only pages in this folder"),
                                "tags", Map.of("type", "array", "items", Map.of("type", "string"),
                                        "description", "every tag must be present"),
                                "props", Map.of("type", "object", "additionalProperties", Map.of("type", List.of("string", "integer")),
                                        "description", "front-matter pairs that must all match, e.g. {\"status\": \"draft\"}"),
                                "relation", Map.of("type", "object", "properties", Map.of(
                                                "target", prop("string", "path or name of the linked page"),
                                                "predicate", prop("string", "only links under this predicate")),
                                        "required", List.of("target"),
                                        "description", "only pages linking to target"),
                                "limit", prop("integer", "page size, 1-50 (default 10)"),
                                "continuation", prop("string", "snapshot scan: start or next_continuation"),
                                "cursor", Map.of("type", List.of("integer", "string"), "description", "a previous reply's next_cursor")),
                                List.of()),
                        this::search),
                new Def("wiki_get", """
                        One page in full, front matter included. `props` is the parsed front matter, `links_out` and \
                        `links_in` count its edges. An unknown path is an error; find paths with wiki_search, \
                        wiki_list or wiki_resolve.""",
                        schema(Map.of("path", prop("string", "the page's path, e.g. \"begriffe/recht.md\"")), List.of("path")),
                        this::get),
                new Def("wiki_list", """
                        Pages under a folder, path-sorted: path, bytes, title, no content. `prefix` is a folder, not a \
                        string prefix. `total` counts everything under it. Page with `limit` (1-500, default 100) and \
                        `cursor` (the reply's next_cursor).""",
                        schema(Map.of(
                                "prefix", prop("string", "only paths under this folder"),
                                "cursor", prop("string", "continue after this path"),
                                "limit", prop("integer", "page size, 1-500 (default 100)")), List.of()),
                        this::list),
                new Def("wiki_links", """
                        One page's edges. `direction` out|in|both (default both); `predicate` narrows to one relation \
                        (plain links carry the ontology's plain_link predicate). Per edge: the other page, `header` \
                        (front matter, else body), `section` (body section index, -1 front matter), `locator` (text \
                        after a source link, e.g. a page number). Page with `limit` (1-500, default 100) and `cursor`.""",
                        schema(Map.of(
                                "path", prop("string", "the page's path"),
                                "direction", Map.of("type", "string", "enum", List.of("out", "in", "both"),
                                        "description", "default both"),
                                "predicate", prop("string", "only edges under this predicate"),
                                "limit", prop("integer", "page size, 1-500 (default 100)"),
                                "continuation", prop("string", "snapshot scan: start or next_continuation"),
                                "cursor", prop("integer", "continue after this many edges")), List.of("path")),
                        this::links),
                new Def("wiki_neighbors", """
                        Pages within `depth` 1 or 2 hops (default 1), nearest first. Each says how it was reached: \
                        `predicate` and `direction` of the edge, `via` the pages in between. `predicate` and \
                        `direction` restrict the walk; `transitive: true` follows one `predicate` to its fixpoint \
                        instead. `capped` says the cap (500, or `limit`) cut the result.""",
                        schema(Map.of(
                                "path", prop("string", "the page's path"),
                                "depth", prop("integer", "1 or 2 (default 1); ignored when transitive"),
                                "limit", prop("integer", "at most this many, up to 500"),
                                "predicate", prop("string", "only follow edges under this predicate"),
                                "direction", Map.of("type", "string", "enum", List.of("out", "in", "both"),
                                        "description", "default both"),
                                "transitive", prop("boolean", "close the predicate instead of walking depth hops")),
                                List.of("path")),
                        this::neighbors),
                new Def("wiki_resolve", """
                        What `[[name]]` binds to under this wiki's link rules. `exact` is the bound page or null; \
                        `candidates` lists possible pages in path order, `via` saying how it matched (path, \
                        title, alias, stem). Candidates without `exact` mean the name is ambiguous. With `predicate`, \
                        binds as a link under it would: several candidates narrow to the one of its `to` types, and \
                        `narrowed` says the binding came from that.""",
                        schema(Map.of(
                                "name", prop("string", "the name as written inside the brackets"),
                                "limit", prop("integer", "candidate page size (1-500)"),
                                "cursor", prop("string", "continue after this candidate path"),
                                "predicate", prop("string", "bind as a typed link under this predicate")), List.of("name")),
                        this::resolve),
                new Def("wiki_props", """
                        Front-matter keys in use: page count and values with counts (`values` empty when there are \
                        more than 50, see `distinct`). Link predicates in use with edge counts. Each is marked \
                        `declared` by the ontology or not.""",
                        schema(Map.of(), List.of()),
                        this::props),
                new Def("wiki_health", """
                        Ontology findings. `dangling`: link targets no page carries, with the pages linking them; \
                        `orphans`: pages nothing links to; `findings`: every other kind (undeclared_type, \
                        missing_required, ambiguous_link, ...) with `total` and items. `kind` narrows to one kind \
                        (dangling_link, orphan, ...), `limit` caps each list (1-500, default 100). With `kind`, page \
                        on with `cursor` (the reply's next_cursor, null at the end). `status`: index \
                        state, counts, language, last build and its error, what file watching misses, why a changed \
                        ontology file was refused (`ontology_error`), and `ontology_warning` when the loaded ontology's \
                        predicates set no flag at all.""",
                        schema(Map.of(
                                "limit", prop("integer", "how many of each list, 1-500 (default 100)"),
                                "kind", prop("string", "only this finding kind"),
                                "continuation", prop("string", "snapshot scan with kind: start or next_continuation"),
                                "cursor", prop("integer", "with kind: continue after this many items")), List.of()),
                        this::health));
    }

    public List<Def> defs() {
        return defs;
    }

    public Map<String, Object> call(String name, Map<String, Object> args) {
        Map<String, Object> a = args == null ? Map.of() : args;
        return defs.stream().filter(d -> d.name().equals(name)).findFirst()
                .orElseThrow(() -> new Failure("unknown tool: " + name)).handler().apply(a);
    }

    Map<String, Object> search(Map<String, Object> a) {
        String query = str(a, "query");
        if (query != null && query.length() > MAX_QUERY) {
            throw new Failure("query: at most " + MAX_QUERY + " characters");
        }
        List<String> tags = strings(a, "tags");
        Map<String, String> props = propFilter(a);
        Map<String, Object> relation = object(a, "relation");
        String target = relation == null ? null : str(relation, "target");
        if (relation != null && (target == null || target.isBlank())) {
            throw new Failure("relation.target: required");
        }
        String predicate = relation == null ? null : str(relation, "predicate");
        int limit = clamp(integer(a, "limit"), SearchIndex.DEFAULT_LIMIT, SearchIndex.MAX_LIMIT);
        int offset = Math.max(0, integer(a, "cursor") == null ? 0 : integer(a, "cursor"));
        String type = str(a, "type");
        String folder = str(a, "folder");
        return building(() -> engine.read(s -> {
            Continuation after = Continuation.read(engine.revision(), "search", a);
            SearchIndex.Relation links = null;
            if (target != null) {
                String to = s.store().resolvePage(target, null, null, 0).resolution().path();
                if (to == null) {
                    throw new Failure("relation target not found: " + target);
                }
                links = new SearchIndex.Relation(s.store(), to, blankToNull(predicate));
            }
            SearchIndex.Result r = s.index().search(query, new Filter(type, folder, tags, props, null), offset, limit, links, after);
            List<Map<String, Object>> hits = new ArrayList<>();
            for (SearchIndex.Hit h : r.hits()) {
                hits.add(row("path", h.path(), "title", h.title(), "type", h.type(), "heading", h.heading(),
                        "snippet", h.snippet(), "score", h.score()));
            }
            if (after != null) {
                return reply("wiki_search", "hits", hits, "next_continuation",
                        r.more() ? after.after(r.hits().getLast()) : null, "index_building", false);
            }
            return reply("wiki_search", "hits", hits, "next_cursor", r.more() ? offset + hits.size() : null,
                    "index_building", false);
        }), () -> reply("wiki_search", "hits", List.of(), "next_cursor", null, "index_building", true));
    }

    Map<String, Object> get(Map<String, Object> a) {
        String path = required(a, "path");
        try {
            return engine.read(s -> {
                H2Store.PageView page = s.store().get(path).orElseThrow(() -> new Failure("unknown path: " + path));
                int out = s.store().links(path, "out", null, 0, 0).total();
                int in = s.store().links(path, "in", null, 0, 0).total();
                return reply("wiki_document", "path", path, "content", page.content(),
                        "props", PageParser.parse(path, page.content()).frontMatter(), "links_out", out, "links_in", in);
            });
        } catch (Engine.Building e) {
            throw new Failure("index building: ask again shortly");
        }
    }

    Map<String, Object> list(Map<String, Object> a) {
        String prefix = str(a, "prefix");
        String cursor = blankToNull(str(a, "cursor"));
        int limit = clamp(integer(a, "limit"), DEFAULT_LIMIT, MAX_LIMIT);
        return building(() -> engine.read(s -> {
            H2Store.Listing l = s.store().list(prefix, cursor, limit + 1);
            List<H2Store.Entry> page = l.items().subList(0, Math.min(limit, l.items().size()));
            List<Map<String, Object>> docs = new ArrayList<>();
            page.forEach(e -> docs.add(row("path", e.path(), "bytes", e.bytes(), "title", e.title())));
            String next = l.items().size() > limit ? page.get(page.size() - 1).path() : null;
            return reply("wiki_list", "docs", docs, "total", l.total(), "next_cursor", next, "index_building", false);
        }), () -> reply("wiki_list", "docs", List.of(), "total", 0, "next_cursor", null, "index_building", true));
    }

    Map<String, Object> links(Map<String, Object> a) {
        String path = required(a, "path");
        String direction = direction(a);
        String predicate = blankToNull(str(a, "predicate"));
        int limit = clamp(integer(a, "limit"), DEFAULT_LIMIT, MAX_LIMIT);
        int offset = Math.max(0, integer(a, "cursor") == null ? 0 : integer(a, "cursor"));
        return building(() -> engine.read(s -> {
            known(s, path);
            Continuation after = Continuation.read(engine.revision(), "links", a);
            H2Store.Links l = s.store().links(path, direction, predicate, offset, after == null ? limit : limit + 1, after);
            List<Map<String, Object>> edges = new ArrayList<>();
            for (H2Store.Link e : l.items()) {
                if (edges.size() == limit) break;
                edges.add(row("path", e.path(), "predicate", e.predicate(), "header", e.header(),
                        "direction", e.direction(), "title", e.title(), "type", e.type(), "section", e.section(),
                        "locator", e.locator()));
            }
            if (after != null) {
                return reply("wiki_links", "edges", edges, "total", l.total(), "next_continuation",
                        l.items().size() > limit ? after.after(l.items().get(limit - 1)) : null, "index_building", false);
            }
            Integer next = offset + edges.size() < l.total() ? offset + edges.size() : null;
            return reply("wiki_links", "edges", edges, "total", l.total(), "next_cursor", next, "index_building", false);
        }), () -> reply("wiki_links", "edges", List.of(), "total", 0, "next_cursor", null, "index_building", true));
    }

    Map<String, Object> neighbors(Map<String, Object> a) {
        String path = required(a, "path");
        String direction = direction(a);
        String predicate = blankToNull(str(a, "predicate"));
        boolean transitive = Boolean.TRUE.equals(bool(a, "transitive"));
        Integer depth = integer(a, "depth");
        if (transitive && predicate == null) {
            throw new Failure("transitive: needs a predicate");
        }
        if (!transitive && depth != null && depth != 1 && depth != 2) {
            throw new Failure("depth: 1 or 2");
        }
        int limit = clamp(integer(a, "limit"), H2Store.NEIGHBOR_CAP, H2Store.NEIGHBOR_CAP);
        return building(() -> engine.read(s -> {
            known(s, path);
            H2Store.Neighbors n = s.store().neighbors(path, predicate, direction, depth == null ? 1 : depth, transitive);
            List<Map<String, Object>> docs = new ArrayList<>();
            for (H2Store.Neighbor d : n.items().subList(0, Math.min(limit, n.items().size()))) {
                docs.add(row("path", d.path(), "distance", d.distance(), "predicate", d.predicate(),
                        "direction", d.direction(), "via", d.via(), "title", d.title(), "type", d.type()));
            }
            return reply("wiki_neighbors", "docs", docs, "capped", n.capped() || n.items().size() > limit,
                    "index_building", false);
        }), () -> reply("wiki_neighbors", "docs", List.of(), "capped", false, "index_building", true));
    }

    Map<String, Object> resolve(Map<String, Object> a) {
        String name = required(a, "name");
        String predicate = blankToNull(str(a, "predicate"));
        Map<String, Object> out = building(() -> engine.read(s -> {
            boolean paged = a.containsKey("cursor") || a.containsKey("limit") || engine.revision() != null;
            int limit = paged ? clamp(integer(a, "limit"), MAX_LIMIT, MAX_LIMIT) : Integer.MAX_VALUE;
            var page = s.store().resolvePage(name, predicate, str(a, "cursor"), limit);
            H2Store.Resolved r = page.resolution();
            List<Map<String, Object>> candidates = new ArrayList<>();
            r.candidates().forEach(c -> candidates.add(row("path", c.path(), "via", c.key(), "title", c.title(),
                    "type", c.type())));
            Map<String, Object> m = reply("wiki_resolve", "name", name, "exact", r.path(), "candidates", candidates,
                    "index_building", false);
            if (paged) {
                m.put("candidates_total", page.total());
                m.put("next_cursor", page.next());
            }
            if (predicate != null) {
                m.put("narrowed", r.narrowed());
            }
            return m;
        }), () -> reply("wiki_resolve", "name", name, "exact", null, "candidates", List.of(), "index_building", true));
        if (predicate != null) {
            out.put("predicate", predicate);
            out.putIfAbsent("narrowed", false);
        }
        return out;
    }

    Map<String, Object> props(Map<String, Object> a) {
        return building(() -> engine.read(s -> {
            H2Store.Props p = s.store().props();
            List<Map<String, Object>> keys = new ArrayList<>();
            for (H2Store.KeyUse k : p.keys()) {
                List<Map<String, Object>> values = new ArrayList<>();
                if (k.values() != null) {
                    k.values().forEach((v, c) -> values.add(row("value", v, "count", c)));
                }
                keys.add(row("key", k.key(), "values", values, "pages", k.pages(), "distinct", k.distinct(),
                        "declared", k.declared()));
            }
            List<Map<String, Object>> predicates = new ArrayList<>();
            p.predicates().forEach(u -> predicates.add(row("predicate", u.predicate(), "edges", u.edges(),
                    "declared", u.declared())));
            return reply("wiki_props", "keys", keys, "predicates", predicates, "index_building", false);
        }), () -> reply("wiki_props", "keys", List.of(), "predicates", List.of(), "index_building", true));
    }

    Map<String, Object> health(Map<String, Object> a) {
        return engine.consistent(() -> healthSnapshot(a));
    }

    private Map<String, Object> healthSnapshot(Map<String, Object> a) {
        int limit = clamp(integer(a, "limit"), DEFAULT_LIMIT, MAX_LIMIT);
        String kind = blankToNull(str(a, "kind"));
        Integer cursor = integer(a, "cursor");
        if ((cursor != null || a.containsKey("continuation")) && kind == null) {
            throw new Failure("cursor: needs a kind");
        }
        int offset = cursor == null ? 0 : Math.max(0, cursor);
        Map<String, Object> out = building(() -> engine.read(s -> {
            Continuation after = Continuation.read(engine.revision(), "health", a);
            String next = null;
            List<Map<String, Object>> dangling = new ArrayList<>();
            int danglingTotal = 0;
            if (kind == null || kind.equals(DANGLING)) {
                var page = s.store().dangling(offset, limit, after);
                danglingTotal = page.total();
                for (var item : page.items()) {
                    if (dangling.size() == limit) {
                        var last = page.items().get(limit - 1);
                        next = after.after(last.name(), last.count());
                        break;
                    }
                    dangling.add(row("name", item.name(), "from", item.examples(), "from_total", item.count()));
                }
            }
            List<String> orphans = new ArrayList<>();
            int orphansTotal = 0;
            if (kind == null || kind.equals(ORPHAN)) {
                var slice = s.store().slice(ORPHAN, offset, limit, after);
                next = slice.next();
                for (FindingGroup g : slice.groups()) {
                    orphansTotal = g.total();
                    g.items().forEach(i -> orphans.add(i.path()));
                }
            }
            List<Map<String, Object>> findings = new ArrayList<>();
            int kindTotal = kind == null ? 0 : kind.equals(DANGLING) ? danglingTotal : orphansTotal;
            int returned = kind == null ? 0 : kind.equals(DANGLING) ? dangling.size() : orphans.size();
            if (kind == null || !(kind.equals(DANGLING) || kind.equals(ORPHAN))) {
                var slice = s.store().slice(kind, offset, limit, after);
                next = slice.next();
                for (FindingGroup g : slice.groups()) {
                    if (g.kind().equals(DANGLING) || g.kind().equals(ORPHAN)) {
                        continue;
                    }
                    List<Map<String, Object>> items = new ArrayList<>();
                    g.items().forEach(i -> items.add(row("path", i.path(), "detail", i.detail())));
                    findings.add(row("kind", g.kind(), "total", g.total(), "items", items));
                    kindTotal = g.total();
                    returned = items.size();
                }
            }
            Map<String, Object> r = reply("wiki_health", "dangling", dangling, "dangling_total", danglingTotal,
                    "orphans", orphans, "orphans_total", orphansTotal, "findings", findings, "index_building", false);
            if (after != null) r.put("next_continuation", next);
            else if (kind != null) {
                r.put("next_cursor", offset + returned < kindTotal ? offset + returned : null);
            }
            return r;
        }), () -> reply("wiki_health", "dangling", List.of(), "dangling_total", 0, "orphans", List.of(),
                "orphans_total", 0, "findings", List.of(), "index_building", true));
        if (kind != null) {
            out.putIfAbsent(a.containsKey("continuation") ? "next_continuation" : "next_cursor", null);
        }
        var status = status(engine.status());
        engine.freshness(status);
        status.put("ontology_warnings", engine.warnings());
        status.put("ontology_hints", engine.hints());
        out.put("status", status);
        return out;
    }

    private static Map<String, Object> status(Engine.Status st) {
        return row("state", st.state(), "pages", st.pages(), "edges", st.edges(), "findings", st.findings(),
                "lang", st.lang(), "pages_lang", st.pagesLang(),
                "built_at", st.builtAt() == null ? null : st.builtAt().toString(), "build_ms", st.buildMs(),
                "error", st.error(), "watch_error", st.watchError(), "ontology_error", st.ontologyError(),
                "ontology_warning", st.ontologyWarning());
    }

    private static Map<String, Object> building(Supplier<Map<String, Object>> query, Supplier<Map<String, Object>> empty) {
        try {
            return query.get();
        } catch (Engine.Building e) {
            return empty.get();
        } catch (IllegalArgumentException e) {
            throw new Failure(e.getMessage());
        }
    }

    private static void known(Engine.Stores s, String path) {
        if (s.store().get(path).isEmpty()) {
            throw new Failure("unknown path: " + path);
        }
    }

    private static Map<String, Object> reply(String reply, Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("reply", reply);
        m.putAll(row(kv));
        return m;
    }

    private static Map<String, Object> row(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "object");
        m.put("properties", properties);
        if (!required.isEmpty()) {
            m.put("required", required);
        }
        return m;
    }

    private static Map<String, Object> prop(String type, String description) {
        return Map.of("type", type, "description", description);
    }

    private static int clamp(Integer value, int fallback, int max) {
        return value == null ? fallback : Math.max(1, Math.min(max, value));
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private static String str(Map<String, Object> a, String key) {
        Object v = a.get(key);
        if (v == null || v instanceof String) {
            return (String) v;
        }
        throw new Failure(key + ": expected a string");
    }

    private static String required(Map<String, Object> a, String key) {
        String v = str(a, key);
        if (v == null || v.isBlank()) {
            throw new Failure(key + ": required");
        }
        return v;
    }

    private static Integer integer(Map<String, Object> a, String key) {
        Object v = a.get(key);
        if (v == null) {
            return null;
        }
        if (v instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue())) {
            return (int) Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, n.longValue()));
        }
        if (v instanceof String s && s.strip().matches("-?\\d{1,9}")) {
            return Integer.parseInt(s.strip());
        }
        throw new Failure(key + ": expected an integer");
    }

    private static Boolean bool(Map<String, Object> a, String key) {
        Object v = a.get(key);
        if (v == null || v instanceof Boolean) {
            return (Boolean) v;
        }
        if ("true".equals(v) || "false".equals(v)) {
            return Boolean.valueOf((String) v);
        }
        throw new Failure(key + ": expected true or false");
    }

    private static List<String> strings(Map<String, Object> a, String key) {
        Object v = a.get(key);
        if (v == null) {
            return null;
        }
        if (v instanceof List<?> l && l.stream().allMatch(e -> e instanceof String)) {
            return l.stream().map(String.class::cast).toList();
        }
        throw new Failure(key + ": expected a list of strings");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> object(Map<String, Object> a, String key) {
        Object v = a.get(key);
        if (v == null || v instanceof Map<?, ?>) {
            return (Map<String, Object>) v;
        }
        throw new Failure(key + ": expected an object");
    }

    private static Map<String, String> propFilter(Map<String, Object> a) {
        Map<String, Object> raw = object(a, "props");
        if (raw == null) {
            return null;
        }
        Map<String, String> out = new LinkedHashMap<>();
        raw.forEach((k, v) -> {
            if (v instanceof String s) {
                out.put(k, s);
            } else if (v instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue())) {
                out.put(k, Long.toString(n.longValue()));
            } else {
                throw new Failure("props." + k + ": expected a string or an integer");
            }
        });
        return out;
    }

    private static String direction(Map<String, Object> a) {
        String d = blankToNull(str(a, "direction"));
        if (d != null && !Set.of("out", "in", "both").contains(d)) {
            throw new Failure("direction: out, in or both");
        }
        return d;
    }
}
