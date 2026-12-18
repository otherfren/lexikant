// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import io.github.otherfren.lexikant.Model.Graph;
import io.github.otherfren.lexikant.Model.Node;
import io.github.otherfren.lexikant.Model.Section;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.CharArraySet;
import org.apache.lucene.analysis.LowerCaseFilter;
import org.apache.lucene.analysis.StopFilter;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.de.GermanAnalyzer;
import org.apache.lucene.analysis.de.GermanLightStemFilter;
import org.apache.lucene.analysis.de.GermanNormalizationFilter;
import org.apache.lucene.analysis.en.EnglishAnalyzer;
import org.apache.lucene.analysis.miscellaneous.PerFieldAnalyzerWrapper;
import org.apache.lucene.analysis.standard.StandardTokenizer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.analysis.tokenattributes.OffsetAttribute;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.NumericDocValuesField;
import org.apache.lucene.document.SortedDocValuesField;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexReader;
import org.apache.lucene.index.IndexCommit;
import org.apache.lucene.index.IndexDeletionPolicy;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.queryparser.classic.MultiFieldQueryParser;
import org.apache.lucene.queryparser.classic.ParseException;
import org.apache.lucene.queryparser.classic.QueryParser;
import org.apache.lucene.search.BooleanClause.Occur;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.DisjunctionMaxQuery;
import org.apache.lucene.search.FuzzyQuery;
import org.apache.lucene.search.FieldDoc;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.MatchAllDocsQuery;
import org.apache.lucene.search.MatchNoDocsQuery;
import org.apache.lucene.search.PrefixQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.QueryVisitor;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.SearcherFactory;
import org.apache.lucene.search.SearcherManager;
import org.apache.lucene.search.Sort;
import org.apache.lucene.search.SortField;
import org.apache.lucene.search.TermInSetQuery;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;
import org.apache.lucene.util.BytesRef;
import org.apache.lucene.util.automaton.TooComplexToDeterminizeException;

public final class SearchIndex implements AutoCloseable {

    // null or empty members do not filter; an empty paths set matches nothing
    public record Filter(String type, String folder, List<String> tags, Map<String, String> props, Set<String> paths) {
        public static final Filter NONE = new Filter(null, null, null, null, null);

        boolean isEmpty() {
            return (type == null || type.isEmpty()) && H2Store.folder(folder).isEmpty()
                    && (tags == null || tags.isEmpty()) && (props == null || props.isEmpty()) && paths == null;
        }
    }

    public record Hit(String path, String title, String type, String heading, int section, float score, String snippet) {}

    public record Result(List<Hit> hits, boolean more) {}

    public static final int DEFAULT_LIMIT = 10;
    public static final int MAX_LIMIT = 50;
    static final int PER_PAGE = 2;
    static final int SNIPPET = 300;
    static final int MAX_PROP_VALUE = 64;
    // Lucene refuses a whole document over one term above 32766 bytes
    static final int MAX_KEYWORD = 1000;
    static final int MIN_WORD_COUNT = 3;
    static final float TIE_BREAKER = 0.1f;
    // eight fields per word share Lucene's limit of 1024 clauses
    static final int FUZZY_EXPANSIONS = 10;
    static final int MAX_OFFSET = 10_000;

    private static final String PATH = "path";
    private static final String ORD = "ord";
    private static final String HEADING = "heading";
    private static final String TYPE = "type";
    private static final String TYPE_KEY = "type_key";
    private static final String BODY = "body";
    private static final String TAG = "tag";
    private static final String PROP = "prop";
    private static final String TITLE = "title";
    private static final String ALIASES = "aliases";
    private static final String TEXT = "text";
    private static final String ALT = "_alt";
    private static final String PARTS = "_parts";

    private static final String LANG_KEY = "lang";
    private static final String DICTIONARY_KEY = "dictionary";
    private static final CharArraySet GERMAN_STOP = GermanAnalyzer.getDefaultStopSet();

    // a searcher together with the analyzers of the commit it reads
    private static final class LangSearcher extends IndexSearcher {
        final String lang;
        final Set<String> dictionary;
        // a split query word would match every page containing one of its parts
        final Analyzer queryAnalyzer;
        final Analyzer snippetAnalyzer;

        LangSearcher(IndexReader reader, String lang, Set<String> dictionary) {
            super(reader);
            // Throw on expiry so a timed out search cannot return a partial page or cursor.
            setTimeout(() -> {
                ReadBudget.remaining();
                return false;
            });
            this.lang = lang;
            this.dictionary = dictionary;
            this.queryAnalyzer = analyzer(lang, null);
            this.snippetAnalyzer = analyzer(lang, dictionary);
        }
    }

    private final Directory directory;
    private volatile SearcherManager manager;
    // Accessed only by the serialized snapshot writer.
    private IndexWriter incremental;
    private String retainedRevision;

    private SearchIndex(Directory directory, SearcherManager manager) {
        this.directory = directory;
        this.manager = manager;
    }

    public static SearchIndex open(Path dataDir) {
        try {
            Directory dir = FSDirectory.open(dataDir.resolve("index"));
            try {
                if (!DirectoryReader.indexExists(dir)) {
                    try (IndexWriter w = new IndexWriter(dir, new IndexWriterConfig())) {
                        w.commit();
                    }
                }
                return new SearchIndex(dir, readers(dir, null, null));
            } catch (IOException | RuntimeException e) {
                dir.close();
                throw e;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot open search index in " + dataDir, e);
        }
    }

    private static SearcherManager readers(Directory dir, String revision, Set<String> existing) throws IOException {
        return new SearcherManager(dir, new SearcherFactory() {
            @Override
            public IndexSearcher newSearcher(IndexReader reader, IndexReader previous) throws IOException {
                Map<String, String> data = ((DirectoryReader) reader).getIndexCommit().getUserData();
                if (revision != null && !revision.equals(data.get("revision")))
                    throw new IOException("Unexpected Lucene revision");
                String words = data.getOrDefault(DICTIONARY_KEY, "");
                Set<String> dictionary = existing;
                if (dictionary == null && data.containsKey("dictionary_sha256")) {
                    var disk = new DiskDictionary(((FSDirectory) dir).getDirectory().getParent());
                    if (!disk.digest.equals(data.get("dictionary_sha256"))) throw new IOException("Damaged dictionary");
                    dictionary = disk;
                }
                if (dictionary == null) dictionary = words.isEmpty() ? Set.of() : Set.of(words.split("\n"));
                return new LangSearcher(reader, data.getOrDefault(LANG_KEY, "de"), dictionary);
            }
        });
    }

    @Override
    public void close() {
        try {
            try {
                if (incremental != null) incremental.rollback();
            } finally {
                try {
                    manager.close();
                } finally {
                    directory.close();
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // a written index that searchers see only after commit(); rollback() after commit() does nothing
    public final class Pending {
        private final IndexWriter writer;
        private final String revision;
        private SearcherManager ready;
        private boolean done;

        private Pending(IndexWriter writer, String revision) {
            this.writer = writer;
            this.revision = revision;
        }

        public void commit() {
            commitDisk();
            refresh();
        }

        void commitDisk() {
            try {
                writer.commit();
                if (writer == incremental) {
                    ready = readers(directory, revision, words());
                } else {
                    writer.close();
                    done = true;
                }
            } catch (IOException e) {
                rollback();
                throw new UncheckedIOException("index commit failed", e);
            }
        }

        void verifyDocuments(long expected) throws IOException {
            IndexSearcher searcher = ready.acquire();
            try {
                if (searcher.getIndexReader().numDocs() != expected)
                    throw new IOException("Unexpected number of indexed sections");
            } finally {
                ready.release(searcher);
            }
        }

        void refresh() {
            try {
                if (ready != null) {
                    SearcherManager previous = manager;
                    manager = ready;
                    ready = null;
                    done = true;
                    previous.close();
                } else {
                    manager.maybeRefreshBlocking();
                }
            } catch (IOException e) {
                throw new UncheckedIOException("index refresh failed", e);
            }
        }

        public void rollback() {
            if (done) {
                return;
            }
            done = true;
            try {
                if (writer == incremental) incremental = null;
                try {
                    writer.rollback();
                } finally {
                    if (ready != null) ready.close();
                }
            } catch (IOException e) {
                throw new UncheckedIOException("index rollback failed", e);
            }
        }
    }

    public void rebuild(Graph graph, String lang) {
        prepare(graph, lang).commit();
    }

    public Pending prepare(Graph graph, String lang) {
        if (!"de".equals(lang) && !"en".equals(lang)) {
            throw new IllegalArgumentException("lang must be de or en: " + lang);
        }
        Set<String> dictionary = lang.equals("de") ? dictionary(graph) : Set.of();
        return prepare(graph.nodes(), lang, dictionary, null, "", List.of());
    }

    private IndexCommit commit(String revision) throws IOException {
        for (IndexCommit commit : DirectoryReader.listCommits(directory)) {
            if (revision.equals(commit.getUserData().get("revision"))) return commit;
        }
        throw new IOException("Missing Lucene revision " + revision);
    }

    // H2 decides which commit is authoritative, including after a crash between commits.
    private IndexDeletionPolicy retain(String previous) {
        retainedRevision = previous;
        return new IndexDeletionPolicy() {
            @Override
            public void onInit(List<? extends IndexCommit> commits) {}

            @Override
            public void onCommit(List<? extends IndexCommit> commits) throws IOException {
                for (IndexCommit c : commits) {
                    if (c != commits.getLast() && !retainedRevision.equals(c.getUserData().get("revision"))) c.delete();
                }
            }
        };
    }

    void recover(String revision) throws IOException {
        IndexCommit selected = commit(revision);
        if (selected.getGeneration() == DirectoryReader.listCommits(directory).getLast().getGeneration()) return;
        IndexWriterConfig config = new IndexWriterConfig().setOpenMode(IndexWriterConfig.OpenMode.APPEND)
                .setIndexCommit(selected).setIndexDeletionPolicy(retain(revision)).setCommitOnClose(false);
        try (IndexWriter writer = new IndexWriter(directory, config)) {
            writer.setLiveCommitData(selected.getUserData().entrySet());
            writer.commit();
        }
        manager.maybeRefreshBlocking();
    }

    String dictionaryDigest() {
        if (words() instanceof DiskDictionary disk) return disk.digest;
        return VaultReader.digest(String.join("\n", new java.util.TreeSet<>(words()))
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    void verify(SnapshotGraph.Summary summary) throws IOException {
        boolean matches = withSearcher(s -> s.lang.equals(summary.language())
                && s.getIndexReader().numDocs() == summary.documents()
                && summary.revision().equals(((DirectoryReader) s.getIndexReader()).getIndexCommit()
                        .getUserData().get("revision")));
        if (!matches || !dictionaryDigest().equals(summary.dictionaryDigest()))
            throw new IOException("Search metadata mismatch");
    }

    Set<String> words() {
        return withSearcher(s -> s.dictionary);
    }

    private static final class MergeScheduler extends org.apache.lucene.index.ConcurrentMergeScheduler {
        @Override
        protected void doMerge(MergeSource source, org.apache.lucene.index.MergePolicy.OneMerge merge) throws IOException {
            long started = ImportTiming.start();
            try {
                super.doMerge(source, merge);
            } finally {
                ImportTiming.MERGE.finish(started);
            }
        }
    }

    Pending prepare(Iterable<Node> nodes, String lang, Set<String> dictionary, String previous,
                    String revision, Iterable<String> removed) {
        // without commitOnClose(false) a failed rebuild would commit its half index on close
        IndexWriter w;
        try {
            if (previous != null && incremental != null) {
                retainedRevision = previous;
                w = incremental;
            } else {
                IndexWriterConfig config = new IndexWriterConfig(analyzer(lang, dictionary))
                        .setOpenMode(previous == null ? IndexWriterConfig.OpenMode.CREATE : IndexWriterConfig.OpenMode.APPEND)
                        .setRAMBufferSizeMB(32).setCommitOnClose(false);
                if (previous != null || !revision.isEmpty()) {
                    var scheduler = new MergeScheduler();
                    scheduler.setMaxMergesAndThreads(4, 2);
                    config.setMergeScheduler(scheduler);
                }
                if (previous != null) config.setIndexCommit(commit(previous)).setIndexDeletionPolicy(retain(previous));
                w = new IndexWriter(directory, config);
                if (previous != null) incremental = w;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("index rebuild failed", e);
        }
        Pending pending = new Pending(w, revision);
        try {
            for (String path : removed) w.deleteDocuments(new Term(PATH, path));
            for (Node n : nodes) {
                List<Section> sections = n.sections().isEmpty() ? List.of(new Section(0, "", "")) : n.sections();
                for (Section s : sections) {
                    long started = ImportTiming.start();
                    w.addDocument(document(n, s, lang));
                    ImportTiming.LUCENE_DOCUMENT.finish(started);
                }
            }
            Map<String, String> metadata = new HashMap<>(Map.of(LANG_KEY, lang, "revision", revision));
            if (dictionary instanceof DiskDictionary disk) metadata.put("dictionary_sha256", disk.digest);
            else metadata.put(DICTIONARY_KEY, String.join("\n", dictionary));
            w.setLiveCommitData(metadata.entrySet());
            w.prepareCommit();
            return pending;
        } catch (IOException | RuntimeException e) {
            pending.rollback();
            throw e instanceof IOException io ? new UncheckedIOException("index rebuild failed", io) : (RuntimeException) e;
        }
    }

    public int dictionarySize() {
        return withSearcher(s -> s.dictionary.size());
    }

    Query query(String text) {
        return withSearcher(s -> parse(text, s));
    }

    record Relation(H2Store store, String path, String predicate) {}

    public Result search(String query, Filter filter, int offset, int limit) {
        return search(query, filter, offset, limit, null, null);
    }

    Result search(String query, Filter filter, int offset, int limit, Relation relation, Continuation continuation) {
        int lim = limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        int off = Math.max(0, offset);
        if (off > MAX_OFFSET) {
            return new Result(List.of(), false);
        }
        Filter f = filter == null ? Filter.NONE : filter;
        boolean scored = query != null && !query.isBlank();
        if (!scored && f.isEmpty() && relation == null) {
            return new Result(List.of(), false);
        }
        try {
            return withSearcher(s -> hits(s, query, f, off, lim, relation, continuation));
        } catch (IndexSearcher.TooManyClauses | TooComplexToDeterminizeException e) {
            throw new IllegalArgumentException("query: too many terms");
        }
    }

    private Result hits(LangSearcher s, String query, Filter f, int off, int lim, Relation relation, Continuation continuation) throws IOException {
        boolean scored = query != null && !query.isBlank();
        Query text = scored ? parse(query, s) : new MatchAllDocsQuery();
        BooleanQuery.Builder b = new BooleanQuery.Builder().add(text, Occur.MUST);
        filters(f).forEach(q -> b.add(q, Occur.FILTER));
        if (relation != null) {
            b.add(new RelationQuery(s, relation.store(), relation.path(), relation.predicate()), Occur.FILTER);
        }
        Query q = b.build();
        Set<String> terms = scored ? terms(text) : Set.of();

        int need = off + lim + 1;
        int n = Math.clamp(need * 3, 32, 1024);
        List<ScoreDoc> picked = new ArrayList<>();
        Map<String, Integer> perPage = new HashMap<>();
        Sort sort = new Sort(new SortField(PATH, SortField.Type.STRING), new SortField(ORD, SortField.Type.LONG));
        boolean deep = continuation != null;
        if (deep && scored) {
            sort = new Sort(SortField.FIELD_SCORE, new SortField(PATH, SortField.Type.STRING),
                    new SortField(ORD, SortField.Type.LONG));
        }
        ScoreDoc after = null;
        if (deep && continuation.path() != null && s.getIndexReader().maxDoc() > 0) {
            Object[] fields = scored
                    ? new Object[]{continuation.score(), new BytesRef(continuation.path()), (long) continuation.section()}
                    : new Object[]{new BytesRef(continuation.path()), (long) continuation.section()};
            after = new FieldDoc(s.getIndexReader().maxDoc() - 1, continuation.score(), fields);
        }
        while (picked.size() < need) {
            TopDocs top = scored && !deep ? s.searchAfter(after, q, n) : s.searchAfter(after, q, n, sort, scored);
            Map<String, Set<Integer>> best = new HashMap<>();
            for (ScoreDoc sd : top.scoreDocs) {
                String path = s.storedFields().document(sd.doc, Set.of(PATH)).get(PATH);
                if (deep) {
                    // Earlier sections may precede the continuation. Check the two winners for this
                    // page under the same query and sort, keeping only one batch of membership data.
                    Set<Integer> docs = best.get(path);
                    if (docs == null) {
                        Query page = new BooleanQuery.Builder().add(q, Occur.MUST)
                                .add(new TermQuery(new Term(PATH, path)), Occur.FILTER).build();
                        docs = new java.util.HashSet<>();
                        for (var hit : s.search(page, PER_PAGE, sort).scoreDocs) docs.add(hit.doc);
                        best.put(path, docs);
                    }
                    if (!docs.contains(sd.doc)) continue;
                } else if (perPage.merge(path, 1, Integer::sum) > PER_PAGE) continue;
                picked.add(sd);
                if (picked.size() == need) break;
            }
            if (top.scoreDocs.length < n) break;
            after = top.scoreDocs[n - 1];
        }
        List<Hit> hits = new ArrayList<>();
        for (ScoreDoc sd : picked.subList(Math.min(off, picked.size()), Math.min(off + lim, picked.size()))) {
            Document d = s.storedFields().document(sd.doc);
            String body = d.get(BODY);
            hits.add(new Hit(d.get(PATH), d.get(TITLE), d.get(TYPE), d.get(HEADING),
                    d.getField(ORD).numericValue().intValue(), scored ? sd.score : 0f,
                    snippet(body, firstMatch(body, terms, s))));
        }
        return new Result(hits, picked.size() == need);
    }

    private interface SearcherFunction<T> {
        T apply(LangSearcher searcher) throws IOException;
    }

    private <T> T withSearcher(SearcherFunction<T> fn) {
        try {
            SearcherManager selected = manager;
            IndexSearcher s = selected.acquire();
            try {
                return fn.apply((LangSearcher) s);
            } finally {
                selected.release(s);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("search failed", e);
        }
    }

    private static Query parse(String query, LangSearcher s) {
        Map<String, Float> boosts = new LinkedHashMap<>();
        boosts.put(TITLE, 4f);
        boosts.put(ALIASES, 4f);
        boosts.put(TITLE + ALT, 3f);
        boosts.put(ALIASES + ALT, 3f);
        boosts.put(TEXT, 1f);
        if (s.lang.equals("de")) {
            boosts.put(TITLE + PARTS, 1.5f);
            boosts.put(ALIASES + PARTS, 1.5f);
            boosts.put(TEXT + PARTS, 0.4f);
        }
        MultiFieldQueryParser parser = new MultiFieldQueryParser(boosts.keySet().toArray(String[]::new), s.queryAnalyzer, boosts) {
            // best field per word: title, title_alt and title_parts hold the same name and would count it thrice
            @Override
            protected Query getMultiFieldQuery(List<Query> queries) {
                return queries.isEmpty() ? null : new DisjunctionMaxQuery(queries, TIE_BREAKER);
            }

            // an automaton per field can exhaust the determinization limit or the clause count
            @Override
            protected Query getRegexpQuery(String field, String termStr) throws ParseException {
                throw new ParseException("regular expressions are not supported");
            }

            @Override
            protected Query newFuzzyQuery(Term term, float minimumSimilarity, int prefixLength) {
                int edits = FuzzyQuery.floatToEdits(minimumSimilarity, term.text().codePointCount(0, term.text().length()));
                return new FuzzyQuery(term, edits, prefixLength, FUZZY_EXPANSIONS, FuzzyQuery.defaultTranspositions);
            }
        };
        // otherwise a multi-word query bypasses getMultiFieldQuery
        parser.setSplitOnWhitespace(true);
        // non-aggression: one phrase per field, not its tokens summed over all fields
        parser.setAutoGeneratePhraseQueries(true);
        Query q;
        try {
            q = parser.parse(query);
        } catch (ParseException e) {
            if (e.getCause() instanceof IndexSearcher.TooManyClauses tooMany) {
                throw tooMany;
            }
            try {
                q = parser.parse(QueryParser.escape(query));
            } catch (ParseException e2) {
                return new MatchNoDocsQuery();
            }
        }
        return q == null ? new MatchNoDocsQuery() : q;
    }

    private static List<Query> filters(Filter f) {
        List<Query> out = new ArrayList<>();
        if (f.type() != null && !f.type().isEmpty()) {
            out.add(new TermQuery(new Term(TYPE_KEY, f.type())));
        }
        String folder = H2Store.folder(f.folder());
        if (!folder.isEmpty()) {
            out.add(new PrefixQuery(new Term(PATH, folder + "/")));
        }
        if (f.tags() != null) {
            f.tags().forEach(t -> out.add(new TermQuery(new Term(TAG, t))));
        }
        if (f.props() != null) {
            f.props().forEach((k, v) -> out.add(new TermQuery(new Term(PROP, prop(k, v)))));
        }
        if (f.paths() != null) {
            out.add(new TermInSetQuery(PATH, f.paths().stream().map(BytesRef::new).toList()));
        }
        return out;
    }

    private static String prop(String key, String value) {
        return key + '\u0000' + value;
    }

    private static Document document(Node n, Section s, String lang) {
        Document d = new Document();
        d.add(new StringField(PATH, n.path(), Field.Store.YES));
        d.add(new SortedDocValuesField(PATH, new BytesRef(n.path())));
        d.add(new StoredField(ORD, s.ord()));
        d.add(new NumericDocValuesField(ORD, s.ord()));
        d.add(new StoredField(HEADING, s.heading()));
        d.add(new StoredField(TYPE, n.type()));
        if (n.type().length() <= MAX_KEYWORD) {
            d.add(new StringField(TYPE_KEY, n.type(), Field.Store.NO));
        }
        d.add(new StoredField(BODY, s.text()));
        n.tags().stream().filter(t -> t.length() <= MAX_KEYWORD).forEach(t -> d.add(new StringField(TAG, t, Field.Store.NO)));
        n.props().forEach((k, vs) -> vs.stream().filter(v -> v.length() <= MAX_PROP_VALUE)
                .forEach(v -> d.add(new StringField(PROP, prop(k, v), Field.Store.NO))));

        String text = String.join("\n", n.summary(), s.heading(), s.text());
        List<String> suffixes = lang.equals("de") ? List.of("", ALT, PARTS) : List.of("", ALT);
        for (String suffix : suffixes) {
            d.add(new TextField(TITLE + suffix, n.title(), suffix.isEmpty() ? Field.Store.YES : Field.Store.NO));
            n.aliases().forEach(a -> d.add(new TextField(ALIASES + suffix, a, Field.Store.NO)));
        }
        d.add(new TextField(TEXT, text, Field.Store.NO));
        if (lang.equals("de")) {
            d.add(new TextField(TEXT + PARTS, text, Field.Store.NO));
        }
        return d;
    }

    // dictionary null: the _parts fields do not split
    private static Analyzer analyzer(String lang, Set<String> dictionary) {
        Analyzer german = german(null);
        Analyzer english = new EnglishAnalyzer();
        Map<String, Analyzer> perField = new HashMap<>();
        if (lang.equals("de")) {
            perField.put(TITLE + ALT, english);
            perField.put(ALIASES + ALT, english);
            Analyzer parts = german(dictionary);
            perField.put(TITLE + PARTS, parts);
            perField.put(ALIASES + PARTS, parts);
            perField.put(TEXT + PARTS, parts);
            return new PerFieldAnalyzerWrapper(german, perField);
        }
        perField.put(TITLE + ALT, german);
        perField.put(ALIASES + ALT, german);
        return new PerFieldAnalyzerWrapper(english, perField);
    }

    // dictionary null: no compound splitting
    private static Analyzer german(Set<String> dictionary) {
        return new Analyzer() {
            @Override
            protected TokenStreamComponents createComponents(String field) {
                StandardTokenizer source = new StandardTokenizer();
                TokenStream ts = new LowerCaseFilter(source);
                if (dictionary != null) {
                    ts = new CompoundSplitFilter(ts, dictionary);
                }
                ts = new StopFilter(ts, GERMAN_STOP);
                ts = new GermanNormalizationFilter(ts);
                return new TokenStreamComponents(source, new GermanLightStemFilter(ts));
            }

            @Override
            protected TokenStream normalize(String field, TokenStream in) {
                return new GermanNormalizationFilter(new LowerCaseFilter(in));
            }
        };
    }

    private static Analyzer wordAnalyzer() {
        return new Analyzer() {
            @Override
            protected TokenStreamComponents createComponents(String field) {
                StandardTokenizer source = new StandardTokenizer();
                return new TokenStreamComponents(source, new LowerCaseFilter(source));
            }
        };
    }

    static Set<String> dictionary(Graph graph) {
        Map<String, Integer> counts = new HashMap<>();
        try (Analyzer words = wordAnalyzer()) {
            for (Node n : graph.nodes()) {
                count(words, n.title(), counts);
                for (Section s : n.sections()) {
                    count(words, s.text(), counts);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Set<String> out = new TreeSet<>();
        counts.forEach((w, c) -> {
            if (c >= MIN_WORD_COUNT) {
                out.add(w);
            }
        });
        return out;
    }

    static Map<String, Integer> words(Node n) {
        Map<String, Integer> counts = new HashMap<>();
        try (Analyzer words = wordAnalyzer()) {
            count(words, n.title(), counts);
            for (Section section : n.sections()) count(words, section.text(), counts);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return counts;
    }

    private static void count(Analyzer words, String text, Map<String, Integer> counts) throws IOException {
        try (TokenStream ts = words.tokenStream("", text)) {
            CharTermAttribute term = ts.addAttribute(CharTermAttribute.class);
            ts.reset();
            while (ts.incrementToken()) {
                int len = term.length();
                if (len < CompoundSplitFilter.MIN_PART || len > CompoundSplitFilter.MAX_PART
                        || GERMAN_STOP.contains(term.buffer(), 0, len) || !letters(term)) {
                    continue;
                }
                counts.merge(term.toString(), 1, Integer::sum);
            }
            ts.end();
        }
    }

    private static boolean letters(CharSequence s) {
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isLetter(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static Set<String> terms(Query q) {
        Set<String> out = new HashSet<>();
        q.visit(new QueryVisitor() {
            @Override
            public void consumeTerms(Query query, Term... terms) {
                for (Term t : terms) {
                    out.add(t.text());
                }
            }

            @Override
            public QueryVisitor getSubVisitor(Occur occur, Query parent) {
                return occur == Occur.MUST_NOT ? QueryVisitor.EMPTY_VISITOR : this;
            }
        });
        return out;
    }

    // offset of the first token whose analyzed form is a query term, else 0
    private static int firstMatch(String body, Set<String> terms, LangSearcher s) throws IOException {
        if (terms.isEmpty() || body.isEmpty()) {
            return 0;
        }
        String field = s.lang.equals("de") ? TEXT + PARTS : TEXT;
        try (TokenStream ts = s.snippetAnalyzer.tokenStream(field, body)) {
            CharTermAttribute term = ts.addAttribute(CharTermAttribute.class);
            OffsetAttribute offset = ts.addAttribute(OffsetAttribute.class);
            ts.reset();
            int at = 0;
            while (ts.incrementToken()) {
                if (terms.contains(term.toString())) {
                    at = offset.startOffset();
                    break;
                }
            }
            ts.end();
            return at;
        }
    }

    static String snippet(String text, int at) {
        if (text.length() <= SNIPPET) {
            return text.strip().replaceAll("\\s+", " ");
        }
        int start = Math.max(0, Math.min(at - SNIPPET / 3, text.length() - SNIPPET));
        int end = Math.min(text.length(), start + SNIPPET);
        if (start > 0) {
            int space = text.indexOf(' ', start);
            if (space >= 0 && space < at) {
                start = space + 1;
            }
        }
        if (end < text.length()) {
            int space = text.lastIndexOf(' ', end);
            if (space > Math.max(start, at)) {
                end = space;
            }
        }
        return (start > 0 ? "…" : "") + text.substring(start, end).strip().replaceAll("\\s+", " ")
                + (end < text.length() ? "…" : "");
    }
}
