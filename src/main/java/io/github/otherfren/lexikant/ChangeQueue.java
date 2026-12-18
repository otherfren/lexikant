// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

// One scheduled drain at a time. Overflow turns the pending batch into a complete digest sweep.
final class ChangeQueue implements AutoCloseable {
    private final Set<String> paths = new LinkedHashSet<>();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("snapshot-writer").factory());
    private final Consumer<Set<String>> action;
    private boolean sweep;
    private boolean scheduled;
    private boolean closed;
    private long sequence;
    private Instant oldest;
    private Instant activeSince;
    private int active;

    ChangeQueue(Consumer<Set<String>> action) {
        this.action = action;
    }

    synchronized void periodic(Runnable verify) {
        worker.scheduleWithFixedDelay(verify, 10, 10, TimeUnit.MINUTES);
    }

    synchronized void offer(Set<String> changes) {
        if (closed) return;
        sequence++;
        if (oldest == null) oldest = Instant.now();
        if (changes == null || paths.size() + changes.size() > 10_000) {
            sweep = true;
            paths.clear();
        } else if (!sweep) {
            paths.addAll(changes);
        }
        if (!scheduled) {
            scheduled = true;
            worker.execute(this::drain);
        }
    }

    private void drain() {
        Set<String> dirty;
        synchronized (this) {
            if (closed) return;
            dirty = sweep ? null : Set.copyOf(paths);
            active = sweep ? 1 : paths.size();
            activeSince = oldest;
            paths.clear();
            sweep = false;
            oldest = null;
        }
        try {
            action.accept(dirty);
        } finally {
            synchronized (this) {
                activeSince = null;
                active = 0;
                if (!closed && (sweep || !paths.isEmpty())) worker.execute(this::drain);
                else scheduled = false;
            }
        }
    }

    synchronized long sequence() { return sequence; }
    synchronized int pending(int processing) { return Math.max(processing, active) + (sweep ? 1 : paths.size()); }
    synchronized Instant oldest() { return activeSince != null ? activeSince : oldest; }

    @Override
    public synchronized void close() {
        closed = true;
        worker.shutdown();
    }
}
