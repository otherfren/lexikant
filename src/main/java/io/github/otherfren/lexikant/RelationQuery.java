// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.PostingsEnum;
import org.apache.lucene.index.TermsEnum;
import org.apache.lucene.search.ConstantScoreScorer;
import org.apache.lucene.search.ConstantScoreWeight;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.QueryVisitor;
import org.apache.lucene.search.ScoreMode;
import org.apache.lucene.search.Scorer;
import org.apache.lucene.search.ScorerSupplier;
import org.apache.lucene.search.Weight;
import org.apache.lucene.util.BitSetIterator;
import org.apache.lucene.util.BytesRef;
import org.apache.lucene.util.FixedBitSet;

// Stream relation sources directly into one bit per section. The bit sets belong to this reader only.
final class RelationQuery extends Query {
    private final List<FixedBitSet> matches = new ArrayList<>();

    RelationQuery(IndexSearcher searcher, H2Store store, String target, String predicate) throws IOException {
        List<TermsEnum> terms = new ArrayList<>();
        for (var leaf : searcher.getIndexReader().leaves()) {
            var paths = leaf.reader().terms("path");
            terms.add(paths == null ? null : paths.iterator());
            matches.add(new FixedBitSet(leaf.reader().maxDoc()));
        }
        try {
            store.sources(target, predicate, path -> {
                BytesRef key = new BytesRef(path);
                try {
                    for (int i = 0; i < terms.size(); i++) {
                        TermsEnum cursor = terms.get(i);
                        if (cursor != null && cursor.seekExact(key)) {
                            PostingsEnum docs = cursor.postings(null, PostingsEnum.NONE);
                            for (int doc = docs.nextDoc(); doc != PostingsEnum.NO_MORE_DOCS; doc = docs.nextDoc()) {
                                matches.get(i).set(doc);
                            }
                        }
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (SQLException e) {
            throw new H2Store.StoreException("Relation filter failed", e);
        }
    }

    @Override
    public Weight createWeight(IndexSearcher searcher, ScoreMode mode, float boost) {
        return new ConstantScoreWeight(this, boost) {
            @Override
            public boolean isCacheable(LeafReaderContext ctx) { return false; }

            @Override
            public ScorerSupplier scorerSupplier(LeafReaderContext ctx) {
                FixedBitSet bits = matches.get(ctx.ord);
                int count = bits.cardinality();
                if (count == 0) return null;
                return new ScorerSupplier() {
                    public long cost() { return count; }
                    public Scorer get(long leadCost) {
                        return new ConstantScoreScorer(score(), mode, new BitSetIterator(bits, count));
                    }
                };
            }
        };
    }

    @Override public String toString(String field) { return "relation"; }
    @Override public void visit(QueryVisitor visitor) { visitor.visitLeaf(this); }
    @Override public boolean equals(Object other) { return other == this; }
    @Override public int hashCode() { return System.identityHashCode(this); }
}
