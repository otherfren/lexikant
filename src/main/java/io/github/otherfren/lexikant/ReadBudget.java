// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import java.util.concurrent.TimeUnit;

// Snapshot queries run synchronously on the leasing thread, including Lucene segment collection.
final class ReadBudget {
    private static final ThreadLocal<Long> deadline = new ThreadLocal<>();

    static Long begin() {
        Long previous = deadline.get();
        if (previous == null) deadline.set(System.nanoTime() + TimeUnit.SECONDS.toNanos(15));
        return previous;
    }

    static void end(Long previous) {
        if (previous == null) deadline.remove();
    }

    static long remaining() {
        Long end = deadline.get();
        if (end == null) return TimeUnit.SECONDS.toNanos(15);
        long left = end - System.nanoTime();
        if (left <= 0 || Thread.currentThread().isInterrupted())
            throw new Tools.Failure("read cancelled or time budget exhausted");
        return left;
    }

    static int seconds() {
        return (int) (1 + TimeUnit.NANOSECONDS.toSeconds(remaining() - 1));
    }
}
