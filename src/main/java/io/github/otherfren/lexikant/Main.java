// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import java.io.IOException;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Main {

    public static final class Refusal extends RuntimeException {
        Refusal(String message) {
            super(message, null, false, false);
        }
    }

    public record Config(Path wikiDir, Ontology ontology, Path ontologyFile, Path dataDir, Path logDir,
                         String bind, int port, String lang, ApiKey key, boolean acceptBaseline, boolean snapshots, boolean strict) {}

    static final String USAGE = """
            usage: java -jar lexikant.jar <wiki-dir> --ontology FILE [options]
              --ontology FILE  the wiki's ontology.yaml (required)
              --port N         HTTP port (default 8765, 0 = any free port)
              --bind ADDR      listen address (default 127.0.0.1)
              --data DIR       disposable index directory (default <wiki-dir>.lexikant)
              --snapshots      persistent incremental imports in a separate data directory
              --strict         wait for reconciliation before serving snapshots
              --lang de|en     search language (default: the pages' most frequent lang)
              --log DIR        logs, each 5 x 10 MB (default <wiki-dir>.lexikant.log)
              --key-file FILE  API key, generated if missing or weak (default <wiki-dir>.lexikant.key)
              --accept-baseline  accept the next successful build as ontology baseline
            Serves MCP at /mcp and REST at /api/v1/; every request needs Authorization: Bearer <key>.""";

    private static final Set<String> OPTIONS = Set.of("--ontology", "--port", "--bind", "--data", "--lang", "--log", "--key-file");
    private static final Duration DEBOUNCE = Duration.ofMillis(500);
    // held strongly: java.util.logging forgets the level of a collected logger
    private static final java.util.logging.Logger LUCENE_VECTOR_LOG =
            java.util.logging.Logger.getLogger("org.apache.lucene.internal.vectorization");

    private Main() {}

    public static void main(String[] args) {
        int code = run(args, System.out, System.err);
        // System.exit inside a shutdown hook's wake would block forever
        if (code != 0) {
            System.exit(code);
        }
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        if (List.of(args).contains("--help") || List.of(args).contains("-h")) {
            out.println(USAGE);
            return 0;
        }
        Config c;
        try {
            c = parse(args);
        } catch (Refusal r) {
            err.println("lexikant: " + r.getMessage());
            return 2;
        }
        LUCENE_VECTOR_LOG.setLevel(Level.SEVERE);
        Logger log = LoggerFactory.getLogger(Main.class);
        ApplicationLog application;

        AccessLog access;
        try {
            access = AccessLog.open(c.logDir());
            try {
                application = new ApplicationLog(new RollingLog(c.logDir(), "application", AccessLog.LIMIT));
            } catch (IOException | RuntimeException e) {
                access.close();
                throw e;
            }
        } catch (IOException | RuntimeException e) {
            err.println("lexikant: --log not writable: " + c.logDir());
            return 2;
        }
        log.info("event=starting version={} wiki={} ontology={}", HttpService.version(), c.wikiDir(), c.ontologyFile());
        notices(c).forEach(log::warn);
        Engine engine;
        try {
            engine = c.snapshots() ? Engine.openSnapshots(c.wikiDir(), c.ontology(), c.dataDir(), c.lang())
                    : Engine.open(c.wikiDir(), c.ontology(), c.dataDir(), c.lang());
        } catch (RuntimeException e) {
            log.error("event=start_failed", e);
            access.close();
            application.close();
            err.println("lexikant: " + e.getMessage());
            return 1;
        }
        WikiWatcher[] watcher = new WikiWatcher[1];
        if (c.strict()) {
            watcher[0] = watch(c, engine);
            if (!engine.rebuild()) {
                if (watcher[0] != null) watcher[0].close();
                engine.close();
                access.close();
                application.close();
                err.println("lexikant: strict reconciliation failed");
                return 1;
            }
        }
        HttpService http;
        try {
            engine.monitorOntology(c.logDir(), c.acceptBaseline());
            http = HttpService.start(c.bind(), c.port(), new Tools(engine), access, c.key());
        } catch (IOException e) {
            if (watcher[0] != null) watcher[0].close();
            engine.close();
            log.error("event=start_failed", e);
            access.close();
            application.close();
            err.println("lexikant: cannot listen on " + c.bind() + ":" + c.port() + " (" + rootMessage(e)
                    + "), pass another --port or --bind");
            return 1;
        }
        log.info(startedLine(http.uri(), c));
        String exposure = exposure(c.bind());
        if (exposure != null) {
            log.warn(exposure);
        }
        Thread hook = new Thread(() -> {
            if (watcher[0] != null) {
                watcher[0].close();
            }
            http.close();
            engine.close();
            access.close();
            log.info("event=stopped");
            application.close();
        }, "shutdown");
        Runtime.getRuntime().addShutdownHook(hook);

        if (c.snapshots() && !c.strict()) watcher[0] = watch(c, engine);
        if (c.strict() || engine.rebuild()) {
            Engine.Status st = engine.status();
            out.printf(Locale.ROOT, "ready %s pages=%d build=%.1fs%n", http.uri(), st.pages(), st.buildMs() / 1000.0);
        } else if (!engine.closing()) {
            err.println("lexikant: first build failed, serving " + http.uri() + ": " + engine.status().error());
        }
        if (!c.snapshots()) watcher[0] = watch(c, engine);
        if (engine.status().watchError() != null) {
            err.println("lexikant: changes are not picked up: " + engine.status().watchError());
        }
        try {
            http.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return 0;
    }

    private static WikiWatcher watch(Config c, Engine engine) {
        if (c.snapshots()) engine.scheduleVerification(c.ontologyFile());
        try {
            var watcher = new WikiWatcher(c.wikiDir(), c.dataDir(), c.ontologyFile(),
                    c.snapshots() ? Duration.ofMillis(150) : DEBOUNCE, engine::rebuild,
                    () -> engine.loadOntology(c.ontologyFile()), engine::watchProblem);
            if (c.snapshots()) watcher.changes(engine::enqueue);
            watcher.start();
            return watcher;
        } catch (IOException e) {
            engine.watchProblem("not watching: " + Engine.oneLine(e));
            return null;
        }
    }

    static Config parse(String[] args) {
        Map<String, String> opts = new HashMap<>();
        List<String> positional = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (!a.startsWith("--")) {
                positional.add(a);
                continue;
            }
            int eq = a.indexOf('=');
            String name = eq < 0 ? a : a.substring(0, eq);
            if (Set.of("--accept-baseline", "--snapshots", "--strict").contains(a)) {
                opts.put(a, "true");
                continue;
            }
            if (!OPTIONS.contains(name)) {
                throw new Refusal("unknown option " + name + ", see --help");
            }
            String value;
            if (eq >= 0) {
                value = a.substring(eq + 1);
            } else if (i + 1 < args.length) {
                value = args[++i];
            } else {
                throw new Refusal(name + " needs a value");
            }
            opts.put(name, value);
        }
        if (positional.isEmpty()) {
            throw new Refusal("missing wiki directory, see --help");
        }
        if (positional.size() > 1) {
            throw new Refusal("one wiki directory expected, got " + positional.size());
        }
        Path wiki = Path.of(positional.get(0)).toAbsolutePath().normalize();
        if (!Files.exists(wiki)) {
            throw new Refusal("wiki directory not found: " + wiki);
        }
        if (!Files.isDirectory(wiki)) {
            throw new Refusal("not a directory: " + wiki);
        }
        String ontologyFile = opts.get("--ontology");
        if (ontologyFile == null || ontologyFile.isBlank()) {
            throw new Refusal("--ontology FILE is required");
        }
        Ontology ontology;
        try {
            ontology = Ontology.load(Path.of(ontologyFile));
        } catch (Ontology.Invalid e) {
            throw new Refusal("--ontology " + ontologyFile + ": " + e.getMessage().lines().findFirst().orElse("invalid"));
        }
        if (opts.containsKey("--strict") && !opts.containsKey("--snapshots"))
            throw new Refusal("--strict requires --snapshots");
        String lang = opts.get("--lang");
        if (lang != null && !lang.equals("de") && !lang.equals("en")) {
            throw new Refusal("--lang must be de or en, got " + lang);
        }
        int port = 8765;
        if (opts.containsKey("--port")) {
            try {
                port = Integer.parseInt(opts.get("--port"));
            } catch (NumberFormatException e) {
                throw new Refusal("--port must be a number, got " + opts.get("--port"));
            }
            if (port < 0 || port > 65535) {
                throw new Refusal("--port must be 0-65535, got " + port);
            }
        }
        String bind = opts.getOrDefault("--bind", "127.0.0.1");
        Path data = opts.containsKey("--data") ? Path.of(opts.get("--data")).toAbsolutePath().normalize()
                : Path.of(wiki + ".lexikant");
        if (opts.containsKey("--snapshots") && data.startsWith(wiki))
            throw new Refusal("--snapshots requires --data outside the wiki");
        writable(data, "--data");
        Path logDir = opts.containsKey("--log") ? Path.of(opts.get("--log")).toAbsolutePath().normalize()
                : Path.of(wiki + ".lexikant.log");
        writable(logDir, "--log");
        Path keyFile = opts.containsKey("--key-file") ? Path.of(opts.get("--key-file")).toAbsolutePath().normalize()
                : Path.of(wiki + ".lexikant.key");
        ApiKey key = ApiKey.load(keyFile);
        return new Config(wiki, ontology, Path.of(ontologyFile).toAbsolutePath().normalize(), data, logDir,
                bind, port, lang, key, opts.containsKey("--accept-baseline"), opts.containsKey("--snapshots"), opts.containsKey("--strict"));
    }

    static String startedLine(URI uri, Config c) {
        return new AccessLog.Line().add("event", "started").add("uri", uri.toString())
                .add("data", c.dataDir().toString()).add("log", c.logDir().toString())
                .add("key_file", c.key().file().toString())
                .add("key_state", c.key().state().name().toLowerCase(Locale.ROOT)).toString();
    }

    static List<String> notices(Config c) {
        List<String> notices = keyNotices(c.key());
        String warning = Engine.ontologyWarning(c.ontologyFile(), c.ontology());
        if (warning != null) {
            notices.add(warning);
        }
        return notices;
    }

    static List<String> keyNotices(ApiKey key) {
        List<String> notices = new ArrayList<>();
        if (key.state() == ApiKey.State.REPLACED) {
            notices.add(new AccessLog.Line().add("event", "key_replaced").add("key_file", key.file().toString())
                    .add("reason", key.reason()).toString());
        }
        if (key.exposed() != null) {
            notices.add(new AccessLog.Line().add("event", "key_exposed").add("key_file", key.file().toString())
                    .add("perms", key.exposed()).toString());
        }
        return notices;
    }

    // null on loopback
    static String exposure(String bind) {
        try {
            if (InetAddress.getByName(bind).isLoopbackAddress()) {
                return null;
            }
        } catch (UnknownHostException e) {
            // HttpService has already resolved it
        }
        return "listening on " + bind + " without TLS: the API key and all traffic go unencrypted";
    }

    private static void writable(Path dir, String option) {
        try {
            Files.createDirectories(dir);
            Files.delete(Files.createTempFile(dir, ".probe", null));
        } catch (IOException | SecurityException e) {
            throw new Refusal(option + " not writable: " + dir);
        }
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null) {
            t = t.getCause();
        }
        return t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
    }
}
