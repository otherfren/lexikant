// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import java.util.concurrent.atomic.LongAdder;

// Enabled only in the isolated benchmark JVM. Work on different threads can overlap.
enum ImportTiming {
    READ, YAML, PAGE_SQL, WRITE_SQL, LUCENE_DOCUMENT, MERGE;

    private static final boolean ENABLED = Boolean.getBoolean("lexikant.timing");
    private final LongAdder nanos = new LongAdder();
    private final LongAdder calls = new LongAdder();

    static long start() { return ENABLED ? System.nanoTime() : 0; }

    void finish(long start) {
        if (ENABLED) {
            nanos.add(System.nanoTime() - start);
            calls.increment();
        }
    }

    long millis() { return nanos.sum() / 1_000_000; }
    long calls() { return calls.sum(); }
}
