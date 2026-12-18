// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import java.util.Base64;
import java.util.Map;
import java.util.TreeMap;

// Stateless pagination. Keys select a position only and never replace the request's authorization or filters.
record Continuation(String revision, String filters, String path, int section, float score,
                    String direction, String predicate, boolean header, String locator) {
    static Continuation read(String revision, String operation, Map<String, Object> args) {
        Object token = args.get("continuation");
        if (token == null) return null;
        if (args.containsKey("cursor")) throw new Tools.Failure("use either cursor or continuation");
        if (revision == null) throw new Tools.Failure("continuation requires --snapshots");
        Map<String, Object> filter = new TreeMap<>(args);
        filter.keySet().removeAll(java.util.Set.of("limit", "continuation"));
        filter.replaceAll((key, v) -> v instanceof Map<?, ?> map ? new TreeMap<>(map) : v);
        String hash = VaultReader.digest(StateFile.JSON.writeValueAsBytes(java.util.List.of(operation, filter)));
        if ("start".equals(token)) return new Continuation(revision, hash, null, 0, 0, null, null, false, null);
        if (!(token instanceof String text) || text.length() > 32768) throw new Tools.Failure("invalid continuation");
        Continuation c;
        try {
            c = StateFile.JSON.readValue(Base64.getUrlDecoder().decode(text), Continuation.class);
        } catch (RuntimeException e) {
            throw new Tools.Failure("invalid continuation");
        }
        if (c == null || c.path == null || !Float.isFinite(c.score)) throw new Tools.Failure("invalid continuation");
        if (!revision.equals(c.revision)) throw new Tools.Failure("stale continuation: revision changed");
        if (!hash.equals(c.filters)) throw new Tools.Failure("continuation filters changed");
        return c;
    }

    String after(SearchIndex.Hit hit) {
        return new Continuation(revision, filters, hit.path(), hit.section(), hit.score(), null, null, false, null).encode();
    }

    String after(H2Store.Link edge) {
        return new Continuation(revision, filters, edge.path(), edge.section(), 0, edge.direction(),
                edge.predicate(), edge.header(), edge.locator()).encode();
    }

    String after(String key, int position) {
        return new Continuation(revision, filters, key, position, 0, null, null, false, null).encode();
    }

    private String encode() {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(StateFile.JSON.writeValueAsBytes(this));
    }
}
