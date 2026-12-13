// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.logging.ErrorManager;
import java.util.logging.FileHandler;
import java.util.logging.Formatter;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// One key=value line per request, rotated by FileHandler: count files of limit bytes, appended across restarts.
public final class AccessLog implements AutoCloseable {

    // FileHandler rotates after the line that crosses the limit; the slack keeps five files under 50 MB.
    static final long LIMIT = 9_900_000;
    static final int COUNT = 5;
    static final int MAX_VALUE = 300;
    static final String NEWEST = "access.0.log";

    private static final Logger LOG = LoggerFactory.getLogger(AccessLog.class);

    private final Path dir;
    private final FileHandler handler;
    private final Consumer<String> problem;
    private final AtomicBoolean reported = new AtomicBoolean();

    public static AccessLog open(Path dir) throws IOException {
        return new AccessLog(dir, LIMIT, COUNT, LOG::error);
    }

    AccessLog(Path dir, long limit, int count, Consumer<String> problem) throws IOException {
        this.dir = dir;
        this.problem = problem;
        Files.createDirectories(dir);
        // FileHandler expands %t, %h, %g, %u in the whole pattern
        handler = new FileHandler(dir.toString().replace("%", "%%") + "/access.%g.log", limit, count, true);
        handler.setEncoding(StandardCharsets.UTF_8.name());
        handler.setFormatter(new Formatter() {
            @Override
            public String format(LogRecord r) {
                return r.getMessage() + "\n";
            }
        });
        handler.setErrorManager(new ErrorManager() {
            @Override
            public void error(String msg, Exception ex, int code) {
                failed(ex == null ? msg : Engine.oneLine(ex));
            }
        });
    }

    public Path dir() {
        return dir;
    }

    public void write(String line) {
        try {
            handler.publish(new LogRecord(Level.INFO, line));
        } catch (RuntimeException e) {
            failed(Engine.oneLine(e));
        }
    }

    private void failed(String error) {
        if (reported.compareAndSet(false, true)) {
            problem.accept(new Line().add("event", "access_log_failed").add("dir", dir.toString())
                    .add("error", error).toString());
        }
    }

    @Override
    public void close() {
        handler.close();
    }

    public static final class Line {
        private final StringBuilder sb = new StringBuilder();
        private final List<String> truncated = new ArrayList<>();

        public Line add(String key, String value) {
            if (value == null) {
                return this;
            }
            String k = key(key);
            if (value.length() > MAX_VALUE) {
                int cut = Character.isHighSurrogate(value.charAt(MAX_VALUE - 1)) ? MAX_VALUE - 1 : MAX_VALUE;
                value = value.substring(0, cut) + "...";
                truncated.add(k);
            }
            if (!sb.isEmpty()) {
                sb.append(' ');
            }
            sb.append(k).append('=');
            value(sb, value);
            return this;
        }

        public Line add(String key, long value) {
            return add(key, Long.toString(value));
        }

        @Override
        public String toString() {
            if (truncated.isEmpty()) {
                return sb.toString();
            }
            StringBuilder out = new StringBuilder(sb).append(" truncated=");
            value(out, String.join(",", truncated));
            return out.toString();
        }

        private static String key(String key) {
            StringBuilder k = new StringBuilder(key.length());
            for (int i = 0; i < key.length() && i < 64; i++) {
                char c = key.charAt(i);
                k.append(c < 128 && (Character.isLetterOrDigit(c) || c == '_' || c == '.' || c == '-') ? c : '_');
            }
            return k.isEmpty() ? "_" : k.toString();
        }

        private static boolean bare(String v) {
            if (v.isEmpty()) {
                return false;
            }
            for (int i = 0; i < v.length(); i++) {
                char c = v.charAt(i);
                if (c >= 128 || !(Character.isLetterOrDigit(c) || "._:/@+,-[]()*?%~#!&'".indexOf(c) >= 0)) {
                    return false;
                }
            }
            return true;
        }

        private static void value(StringBuilder out, String v) {
            if (bare(v)) {
                out.append(v);
                return;
            }
            out.append('"');
            for (int i = 0; i < v.length(); i++) {
                char c = v.charAt(i);
                switch (c) {
                    case '"' -> out.append("\\\"");
                    case '\\' -> out.append("\\\\");
                    case '\n' -> out.append("\\n");
                    case '\r' -> out.append("\\r");
                    case '\t' -> out.append("\\t");
                    default -> {
                        int type = Character.getType(c);
                        if (Character.isISOControl(c) || type == Character.LINE_SEPARATOR
                                || type == Character.PARAGRAPH_SEPARATOR || type == Character.FORMAT) {
                            out.append(String.format("\\u%04x", (int) c));
                        } else {
                            out.append(c);
                        }
                    }
                }
            }
            out.append('"');
        }
    }
}
