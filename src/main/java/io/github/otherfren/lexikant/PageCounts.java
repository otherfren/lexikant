// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.TreeMap;
import java.util.UUID;

// Immutable sorted runs let the JSON checkpoint atomically select all page counts for each window.
final class PageCounts {
    private PageCounts() {}

    static final int LIMIT = 16_384;
    record Run(UUID id, int level) {
        Path path(Path dir) { return dir.resolve("statistics-" + id + ".counts"); }
    }

    private record Entry(String path, long count) {}
    record Summary(long unique, List<Map<String, Object>> top) {}
    private static final Comparator<Entry> BEST = Comparator.comparingLong(Entry::count).reversed()
            .thenComparing(Entry::path);

    static List<Run> spill(Path dir, List<Run> runs, Map<String, Long> pages) throws IOException {
        List<Run> keep = new ArrayList<>(runs);
        List<Run> combine = new ArrayList<>();
        while (!keep.isEmpty() && keep.getLast().level() == combine.size()) combine.add(keep.removeLast());
        Run next = new Run(UUID.randomUUID(), combine.size());
        try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(next.path(dir),
                java.nio.file.StandardOpenOption.CREATE_NEW)))) {
            merge(dir, combine, pages, e -> {
                out.writeUTF(e.path());
                out.writeLong(e.count());
            });
            out.writeUTF("");
        }
        keep.add(next);
        return keep;
    }

    static Summary summarize(Path dir, List<Run> runs, Map<String, Long> pages) throws IOException {
        PriorityQueue<Entry> top = new PriorityQueue<>(BEST.reversed());
        long[] unique = {0};
        merge(dir, runs, pages, e -> {
            unique[0]++;
            top.add(e);
            if (top.size() > 20) top.remove();
        });
        return new Summary(unique[0], top.stream().sorted(BEST)
                .map(e -> Map.<String, Object>of("path", e.path(), "views", e.count())).toList());
    }

    private interface Sink { void accept(Entry entry) throws IOException; }

    private static final class Cursor {
        final DataInputStream input;
        String path;
        long count;

        Cursor(Path path) throws IOException {
            input = new DataInputStream(new BufferedInputStream(Files.newInputStream(path)));
        }

        void advance(PriorityQueue<Cursor> queue) throws IOException {
            path = input.readUTF();
            if (!path.isEmpty()) {
                count = input.readLong();
                queue.add(this);
            }
        }
    }

    private static void merge(Path dir, List<Run> runs, Map<String, Long> pages, Sink sink) throws IOException {
        List<Cursor> open = new ArrayList<>();
        PriorityQueue<Cursor> queue = new PriorityQueue<>(Comparator.comparing(c -> c.path));
        TreeMap<String, Long> memory = new TreeMap<>(pages);
        try {
            for (Run run : runs) {
                Cursor cursor = new Cursor(run.path(dir));
                open.add(cursor);
                cursor.advance(queue);
            }
            while (!memory.isEmpty() || !queue.isEmpty()) {
                String path = queue.isEmpty() || (!memory.isEmpty() && memory.firstKey().compareTo(queue.peek().path) < 0)
                        ? memory.firstKey() : queue.peek().path;
                Long local = memory.remove(path);
                long count = local == null ? 0 : local;
                while (!queue.isEmpty() && queue.peek().path.equals(path)) {
                    Cursor cursor = queue.remove();
                    count += cursor.count;
                    cursor.advance(queue);
                }
                sink.accept(new Entry(path, count));
            }
        } finally {
            for (Cursor cursor : open) cursor.input.close();
        }
    }
}
