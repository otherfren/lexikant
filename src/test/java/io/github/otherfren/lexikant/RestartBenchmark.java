// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.otherfren.lexikant;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

// Only the qualification runner uses this entry point on its own generated fixture.
public final class RestartBenchmark {
    public static void main(String[] args) throws Exception {
        Path wiki = Path.of(args[0]);
        Path run = Path.of(args[1]);
        var prior = StateFile.JSON.readTree(run.resolve("report.json").toFile());
        String expected = prior.get("revision").asString();
        Map<String, Object> report = new LinkedHashMap<>();
        var runtime = ManagementFactory.getRuntimeMXBean();
        try (Engine engine = Engine.openSnapshots(wiki, Ontology.load(wiki.resolve("ontology.yaml")),
                run.resolve("data"), null)) {
            if (!expected.equals(engine.revision())) throw new IOException("Unexpected restart revision");
            var tools = new Tools(engine);
            if (!tools.get(Map.of("path", "p0/page0.md")).containsKey("content")
                    || ((java.util.List<?>) tools.search(Map.of("query", "Athena")).get("hits")).isEmpty())
                throw new IOException("Restart probe failed");
            report.put("firstReadMs", runtime.getUptime());
            report.put("snapshotAgeMs", Duration.between(Instant.parse(prior.get("published_at").asString()),
                    Instant.now()).toMillis());
            if (!engine.rebuild() || !expected.equals(engine.revision())) throw new IOException("Reconciliation failed");
            report.put("verifiedMs", runtime.getUptime());
            engine.freshness(report);
        }
        StateFile.save(run.resolve(args[2] + ".json"), report);
    }
}
