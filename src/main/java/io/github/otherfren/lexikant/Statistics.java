// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static io.github.otherfren.lexikant.StateFile.JSON;

final class Statistics implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(Statistics.class);
    record Event(boolean rest, String operation, String page, boolean search, boolean empty,
                 boolean error, boolean unauthorized, long ms, long bytes) {}

    record Window(String period, String start, String end) {
        static Window at(String period, ZonedDateTime time) {
            var date = time.toLocalDate();
            var zone = time.getZone();
            ZonedDateTime start = switch (period) {
                case "hour" -> time.truncatedTo(ChronoUnit.HOURS);
                case "day" -> date.atStartOfDay(zone);
                case "week" -> date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).atStartOfDay(zone);
                case "month" -> date.withDayOfMonth(1).atStartOfDay(zone);
                default -> throw new IllegalArgumentException(period);
            };
            ZonedDateTime end = switch (period) {
                case "hour" -> start.plusHours(1);
                case "day" -> date.plusDays(1).atStartOfDay(zone);
                case "week" -> start.toLocalDate().plusWeeks(1).atStartOfDay(zone);
                default -> start.toLocalDate().plusMonths(1).atStartOfDay(zone);
            };
            return new Window(period, start.toOffsetDateTime().toString(), end.toOffsetDateTime().toString());
        }
    }

    static final class Bucket {
        public Window window;
        public long requests, restRequests, views, searches, empty, errors, unauthorized, totalMs, maxMs, bytes;
        public List<PageCounts.Run> runs = new ArrayList<>();
        public long missingPageCounts;
        public Map<String, Long> tools = new HashMap<>(), routes = new HashMap<>(), pages = new HashMap<>();
        // Exact milliseconds through 1000, then power-of-two upper bounds.
        public long[] histogram = new long[1065];

        void add(Event e, Path dir, List<PageCounts.Run> obsolete) {
            requests++;
            if (e.rest) restRequests++;
            if (e.operation != null) (e.rest ? routes : tools).merge(e.operation, 1L, Long::sum);
            if (e.error) errors++;
            if (e.unauthorized) unauthorized++;
            if (!e.error && e.page != null) {
                views++;
                if (pages.size() >= PageCounts.LIMIT && !pages.containsKey(e.page)) {
                    try {
                        var next = PageCounts.spill(dir, runs, pages);
                        for (var run : runs) if (!next.contains(run)) obsolete.add(run);
                        runs = next;
                        pages.clear();
                    } catch (IOException failure) {
                        if (missingPageCounts == 0) LOG.warn("event=statistics_spill_failed");
                        missingPageCounts++;
                    }
                }
                if (pages.size() < PageCounts.LIMIT || pages.containsKey(e.page)) pages.merge(e.page, 1L, Long::sum);
            }
            if (!e.error && e.search) {
                searches++;
                if (e.empty) empty++;
            }
            totalMs += e.ms;
            maxMs = Math.max(maxMs, e.ms);
            histogram[e.ms <= 1000 ? (int) e.ms : 1000 + Long.SIZE - Long.numberOfLeadingZeros(e.ms - 1)]++;
            bytes += e.bytes;
        }

        long p95() {
            long rank = requests - requests / 20;
            for (int i = 0; i < histogram.length; i++) {
                rank -= histogram[i];
                if (rank <= 0) return i <= 1000 ? i : Math.min(maxMs, 1L << (i - 1000));
            }
            return maxMs;
        }

        Map<String, Object> summary(Path dir) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("period", window.period);
            m.put("start", window.start);
            m.put("end", window.end);
            m.put("requests", requests);
            m.put("rest_requests", restRequests);
            m.put("mcp_requests", requests - restRequests);
            m.put("views", views);
            try {
                var counts = PageCounts.summarize(dir, runs, pages);
                m.put("unique_pages", counts.unique());
                m.put("top_pages", counts.top());
                if (missingPageCounts > 0) m.put("missing_page_counts", missingPageCounts);
            } catch (IOException e) {
                LOG.warn("event=statistics_counts_unavailable");
                m.put("missing_page_counts", views);
            }
            m.put("searches", searches);
            m.put("searches_without_results", empty);
            m.put("errors", errors);
            m.put("unauthorized", unauthorized);
            m.put("bytes_served", bytes);
            m.put("avg_duration_ms", requests == 0 ? 0 : (double) totalMs / requests);
            m.put("max_duration_ms", maxMs);
            m.put("p95_duration_ms", p95());
            m.put("tool_calls", tools.values().stream().mapToLong(Long::longValue).sum());
            m.put("tools", tools);
            m.put("rest_routes", routes);
            return m;
        }
    }

    record State(Map<String, Bucket> active, List<Map<String, Object>> pending) {}
    private final Path stateFile;
    private final List<PageCounts.Run> obsolete = new ArrayList<>();
    private final Clock clock;
    private final RollingLog output;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("statistics").factory());
    private final State state;
    private boolean closed;
    private boolean recover;

    Statistics(Path dir, Clock clock, long limit) {
        this.clock = clock;
        output = new RollingLog(dir, "statistics", limit);
        stateFile = dir.resolve("statistics.state");
        state = load();
        recover = !state.pending.isEmpty();
        checkpoint();
    }

    void start() {
        long delay = 60_000 - Math.floorMod(clock.millis(), 60_000);
        timer.scheduleAtFixedRate(this::checkpoint, delay, 60_000, TimeUnit.MILLISECONDS);
    }

    private State load() {
        if (Files.exists(stateFile)) {
            try {
                State s = JSON.readValue(Files.readAllBytes(stateFile), State.class);
                for (Bucket b : s.active.values()) {
                    if (b.window == null || b.histogram.length != 1065) throw new IOException("invalid bucket");
                    b.summary(stateFile.getParent());
                }
                for (var row : s.pending) {
                    if (!(row.get("start") instanceof String) || !(row.get("end") instanceof String)
                            || !(row.get("period") instanceof String)) throw new IOException("invalid pending summary");
                }
                return s;
            } catch (IOException | RuntimeException e) {
                LOG.error("event=statistics_state_invalid file={}", stateFile);
            }
        }
        return new State(new LinkedHashMap<>(), new ArrayList<>());
    }

    private void advance() {
        var now = ZonedDateTime.now(clock);
        for (String p : List.of("hour", "day", "week", "month")) {
            Window w = Window.at(p, now);
            Bucket b = state.active.get(p);
            if (b != null && w.equals(b.window)) continue;
            if (b != null) {
                state.pending.add(b.summary(stateFile.getParent()));
                obsolete.addAll(b.runs);
            }
            Bucket next = new Bucket();
            next.window = w;
            state.active.put(p, next);
        }
    }

    synchronized void record(Event event) {
        if (closed) return;
        advance();
        state.active.values().forEach(b -> b.add(event, stateFile.getParent(), obsolete));
    }

    // Persist the queue before appending. A crash between append and acknowledgement
    // leaves a pending record which can be matched against the JSONL on restart.
    synchronized void checkpoint() {
        if (closed) return;
        try {
            advance();
            StateFile.save(stateFile, state);
            for (var run : obsolete) Files.deleteIfExists(run.path(stateFile.getParent()));
            obsolete.clear();
            if (!Files.exists(output.file(0))) Files.createFile(output.file(0));
            if (state.pending.isEmpty()) return;
            if (recover) reconcile();
            recover = true;
            while (!state.pending.isEmpty()) {
                var row = state.pending.getFirst();
                output.append((JSON.writeValueAsString(row) + "\n").getBytes(StandardCharsets.UTF_8));
                state.pending.removeFirst();
                StateFile.save(stateFile, state);
            }
            recover = false;
        } catch (IOException | RuntimeException e) {
            LOG.error("event=statistics_write_failed file={} error={}", stateFile, e.getClass().getSimpleName());
        }
    }

    private void reconcile() throws IOException {
        for (int i = 0; i < AccessLog.COUNT && !state.pending.isEmpty(); i++) {
            if (!Files.exists(output.file(i))) continue;
            try (var reader = Files.newBufferedReader(output.file(i))) {
                for (String line; (line = reader.readLine()) != null;) {
                    try {
                        var saved = JSON.readTree(line);
                        state.pending.removeIf(row -> List.of("period", "start", "end").stream()
                                .allMatch(k -> saved.path(k).asString("").equals(row.get(k))));
                    } catch (tools.jackson.core.JacksonException e) {
                        LOG.warn("event=statistics_invalid_line file={}", output.file(i));
                    }
                }
            }
        }
        StateFile.save(stateFile, state);
    }

    @Override
    public synchronized void close() {
        timer.shutdown();
        checkpoint();
        closed = true;
    }
}
