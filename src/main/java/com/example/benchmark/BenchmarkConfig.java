package com.example.benchmark;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Parsed CLI configuration for a benchmark run or report comparison.
 */
public record BenchmarkConfig(
        URI baseUrl,
        String label,
        List<String> scenarios,
        int concurrency,
        Duration warmup,
        Duration duration,
        double targetRatePerSec,
        int mediumKb,
        int largeKb,
        int slowKbps,
        int abortBytes,
        int seedRows,
        int pollIntervalMs,
        boolean keepData,
        Path outputDir,
        List<Path> compareFiles,
        boolean showHelp) {

    public static final List<String> DEFAULT_SCENARIOS = List.of(
            "point-get",
            "xquery",
            "json-value",
            "stream-get-xml-med",
            "stream-get-json-med",
            "stream-get-xml-large",
            "stream-get-json-large",
            "stream-put-xml-med",
            "stream-put-json-med",
            "slow-reader-json",
            "mid-stream-abort-json");

    public static final List<String> ALL_SCENARIOS = List.of(
            "point-get",
            "xquery",
            "json-value",
            "stream-get-xml-med",
            "stream-get-json-med",
            "stream-get-xml-large",
            "stream-get-json-large",
            "stream-put-xml-med",
            "stream-put-json-med",
            "stream-put-xml-large",
            "stream-put-json-large",
            "slow-reader-json",
            "slow-reader-xml",
            "mid-stream-abort-json",
            "mid-stream-abort-xml");

    public static BenchmarkConfig parse(String[] args) {
        String baseUrl = "http://localhost:8080";
        String label = null;
        String scenarioArg = "default";
        int concurrency = 32;
        int warmupSec = 5;
        int durationSec = 15;
        double rate = 0.0;
        int mediumKb = 64;
        int largeKb = 512;
        int slowKbps = 64;
        int abortBytes = 16 * 1024;
        int seedRows = 0; // 0 = auto (max(concurrency, 32))
        int pollIntervalMs = 500;
        boolean keepData = false;
        Path outputDir = Path.of("results");
        List<Path> compareFiles = new ArrayList<>();
        boolean showHelp = false;

        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (arg.equals("--help") || arg.equals("-h")) {
                showHelp = true;
            } else if (arg.equals("--keep-data")) {
                keepData = true;
            } else if (arg.startsWith("--compare=")) {
                for (String p : arg.substring("--compare=".length()).split(",")) {
                    if (!p.isBlank()) {
                        compareFiles.add(Path.of(p.trim()));
                    }
                }
            } else if (arg.equals("--compare")) {
                while (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                    compareFiles.add(Path.of(args[++i]));
                }
            } else if (arg.startsWith("--base-url=")) {
                baseUrl = stripTrailingSlash(arg.substring("--base-url=".length()));
            } else if (arg.startsWith("--label=")) {
                label = arg.substring("--label=".length()).trim();
            } else if (arg.startsWith("--scenario=")) {
                scenarioArg = arg.substring("--scenario=".length()).trim();
            } else if (arg.startsWith("--concurrency=")) {
                concurrency = Integer.parseInt(arg.substring("--concurrency=".length()));
            } else if (arg.startsWith("--warmup=")) {
                warmupSec = Integer.parseInt(arg.substring("--warmup=".length()));
            } else if (arg.startsWith("--duration=")) {
                durationSec = Integer.parseInt(arg.substring("--duration=".length()));
            } else if (arg.startsWith("--rate=")) {
                rate = Double.parseDouble(arg.substring("--rate=".length()));
            } else if (arg.startsWith("--medium-kb=")) {
                mediumKb = Integer.parseInt(arg.substring("--medium-kb=".length()));
            } else if (arg.startsWith("--large-kb=")) {
                largeKb = Integer.parseInt(arg.substring("--large-kb=".length()));
            } else if (arg.startsWith("--slow-kbps=")) {
                slowKbps = Integer.parseInt(arg.substring("--slow-kbps=".length()));
            } else if (arg.startsWith("--abort-bytes=")) {
                abortBytes = Integer.parseInt(arg.substring("--abort-bytes=".length()));
            } else if (arg.startsWith("--seed-rows=")) {
                seedRows = Integer.parseInt(arg.substring("--seed-rows=".length()));
            } else if (arg.startsWith("--poll-ms=")) {
                pollIntervalMs = Integer.parseInt(arg.substring("--poll-ms=".length()));
            } else if (arg.startsWith("--output-dir=")) {
                outputDir = Path.of(arg.substring("--output-dir=".length()));
            } else {
                throw new IllegalArgumentException("Unknown argument: " + arg + " (use --help)");
            }
        }

        List<String> scenarios = resolveScenarios(scenarioArg);
        int effectiveSeedRows = seedRows > 0 ? seedRows : Math.max(concurrency, 32);

        return new BenchmarkConfig(
                URI.create(baseUrl),
                label,
                scenarios,
                concurrency,
                Duration.ofSeconds(Math.max(0, warmupSec)),
                Duration.ofSeconds(Math.max(1, durationSec)),
                Math.max(0.0, rate),
                Math.max(1, mediumKb),
                Math.max(1, largeKb),
                Math.max(1, slowKbps),
                Math.max(1024, abortBytes),
                effectiveSeedRows,
                Math.max(100, pollIntervalMs),
                keepData,
                outputDir,
                List.copyOf(compareFiles),
                showHelp);
    }

    private static List<String> resolveScenarios(String arg) {
        if (arg.equalsIgnoreCase("default")) {
            return DEFAULT_SCENARIOS;
        }
        if (arg.equalsIgnoreCase("all")) {
            return ALL_SCENARIOS;
        }
        Set<String> selected = new LinkedHashSet<>();
        for (String token : Arrays.stream(arg.split(",")).map(String::trim).toList()) {
            if (token.isEmpty()) {
                continue;
            }
            if (!ALL_SCENARIOS.contains(token)) {
                throw new IllegalArgumentException(
                        "Unknown scenario '" + token + "'. Valid scenarios: " + String.join(", ", ALL_SCENARIOS));
            }
            selected.add(token);
        }
        if (selected.isEmpty()) {
            throw new IllegalArgumentException("At least one scenario must be selected.");
        }
        return List.copyOf(selected);
    }

    private static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    public static String usage() {
        return """
                Usage:
                  java -jar spring-xml-json-sql-server-benchmark.jar [options]
                  java -jar spring-xml-json-sql-server-benchmark.jar --compare file1.json file2.json [...]

                Options:
                  --base-url=<url>        Target service base URL (default: http://localhost:8080)
                  --label=<name>          Label for this run (default: auto from /diagnostics/db)
                  --scenario=<list>       'default', 'all', or comma-separated names:
                                            point-get, xquery, json-value,
                                            stream-get-xml-med, stream-get-json-med,
                                            stream-get-xml-large, stream-get-json-large,
                                            stream-put-xml-med, stream-put-json-med,
                                            stream-put-xml-large, stream-put-json-large,
                                            slow-reader-json, slow-reader-xml,
                                            mid-stream-abort-json, mid-stream-abort-xml
                  --concurrency=<n>       Concurrent virtual-thread workers (default: 32)
                  --warmup=<sec>          Warmup seconds per scenario (default: 5)
                  --duration=<sec>        Measured seconds per scenario (default: 15)
                  --rate=<rps>            Open-model target requests/sec; 0 = closed-model max (default: 0)
                  --medium-kb=<kb>        Medium XML/JSON payload size in KiB (default: 64)
                  --large-kb=<kb>         Large XML/JSON payload size in KiB (default: 512)
                  --slow-kbps=<kbps>      Per-client read cap in KiB/s for slow-reader (default: 64)
                  --abort-bytes=<bytes>   Body bytes to read before closing socket on abort (default: 16384)
                  --seed-rows=<n>         Seeded rows per tier to avoid single-row lock contention
                                          (default: max(concurrency, 32))
                  --poll-ms=<ms>          Actuator/pool polling interval in ms (default: 500)
                  --keep-data             Keep seeded rows in dbo.documents after the run
                  --output-dir=<dir>      Directory for JSON/CSV output files (default: results)
                  --compare <files...>    Compare two or more saved JSON run reports side by side
                  --help, -h              Print this help message
                """;
    }
}
