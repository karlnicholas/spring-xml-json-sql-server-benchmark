package com.example.benchmark;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Entry point for the Java 21 XML/JSON SQL Server HTTP benchmark harness.
 */
public final class BenchmarkMain {

    private static final String APPLICATION_XML = "application/xml";
    private static final String APPLICATION_JSON = "application/json";

    private BenchmarkMain() {
    }

    public static void main(String[] args) throws Exception {
        BenchmarkConfig config = BenchmarkConfig.parse(args);
        if (config.showHelp()) {
            System.out.println(BenchmarkConfig.usage());
            return;
        }

        ObjectMapper mapper = new ObjectMapper();
        ReportWriter writer = new ReportWriter(mapper);

        if (!config.compareFiles().isEmpty()) {
            writer.printComparison(config.compareFiles());
            return;
        }

        ServiceClient client = new ServiceClient(config.baseUrl(), mapper);

        System.out.println("Checking target service at " + config.baseUrl() + " ...");
        Map<String, Object> health = client.getJsonMap("/actuator/health");
        if (!"UP".equals(health.get("status"))) {
            throw new IllegalStateException("Service health is not UP: " + health);
        }
        Map<String, Object> dbInfo = client.getJsonMap("/diagnostics/db");
        Map<String, Object> poolInfo = client.getJsonMap("/diagnostics/pool");

        String label = resolveLabel(config, dbInfo);
        System.out.printf(Locale.US,
                "Target: %s | SQL Server: %s | jsonColumnType=%s | encrypt=%s | virtualThread=%s | poolMax=%s%n",
                label,
                dbInfo.get("serverVersion"),
                dbInfo.get("jsonColumnType"),
                dbInfo.get("encrypt"),
                dbInfo.get("virtualThread"),
                poolInfo.get("maxAllocatedSize"));

        byte[] smallXml = PayloadGenerator.generateXml(1024, "small");
        byte[] smallJson = PayloadGenerator.generateJson(1024, "small");
        byte[] medXml = PayloadGenerator.generateXml(config.mediumKb() * 1024, "med");
        byte[] medJson = PayloadGenerator.generateJson(config.mediumKb() * 1024, "med");
        byte[] largeXml = PayloadGenerator.generateXml(config.largeKb() * 1024, "large");
        byte[] largeJson = PayloadGenerator.generateJson(config.largeKb() * 1024, "large");

        SeededDataset dataset = seedDataset(client, config, smallXml, smallJson, medXml, medJson, largeXml, largeJson);
        List<ScenarioResult.ScenarioMetrics> results = new ArrayList<>();
        try {
            ScenarioRunner runner = new ScenarioRunner(client, config);
            for (String scenario : config.scenarios()) {
                System.out.printf(Locale.US, "Running %-23s (warmup=%ds, duration=%ds, c=%d) ... ",
                        scenario, config.warmup().toSeconds(), config.duration().toSeconds(), config.concurrency());
                System.out.flush();
                ScenarioRunner.Operation op = buildOperation(
                        scenario, client, config, dataset, medXml, medJson, largeXml, largeJson);
                ScenarioResult.ScenarioMetrics m = runner.run(scenario, op);
                results.add(m);
                System.out.printf(Locale.US, "done: %.1f rps, %.2f MiB/s, p50=%.2fms, p99=%.2fms, err=%d%n",
                        m.throughputRps(), m.throughputMiBps(), m.p50Ms(), m.p99Ms(), m.errors());
            }
        } finally {
            if (!config.keepData()) {
                cleanupDataset(client, dataset);
            } else {
                System.out.println("Keeping " + dataset.allIds().size() + " seeded rows (--keep-data).");
            }
        }

        ScenarioResult.RunReport report = new ScenarioResult.RunReport(
                label,
                Instant.now().toString(),
                config.baseUrl().toString(),
                config.concurrency(),
                config.warmup().toSeconds(),
                config.duration().toSeconds(),
                config.targetRatePerSec(),
                config.mediumKb(),
                config.largeKb(),
                config.slowKbps(),
                config.abortBytes(),
                dbInfo,
                poolInfo,
                results);

        writer.printSingleReport(report);
        Path jsonPath = writer.writeReportFiles(report, config.outputDir());
        System.out.println();
        System.out.println("Saved JSON report: " + jsonPath.toAbsolutePath());
        System.out.println("Saved CSV  report: " + jsonPath.toString().replace(".json", ".csv"));
    }

    private record SeededDataset(
            List<Integer> smallIds,
            List<Integer> medReadIds,
            List<Integer> medWriteIds,
            List<Integer> largeReadIds,
            List<Integer> largeWriteIds,
            int smallXmlBytes,
            int smallJsonBytes,
            int medXmlBytes,
            int medJsonBytes,
            int largeXmlBytes,
            int largeJsonBytes) {

        List<Integer> allIds() {
            List<Integer> all = new ArrayList<>();
            all.addAll(smallIds);
            all.addAll(medReadIds);
            all.addAll(medWriteIds);
            all.addAll(largeReadIds);
            all.addAll(largeWriteIds);
            return all;
        }
    }

    private static SeededDataset seedDataset(
            ServiceClient client,
            BenchmarkConfig config,
            byte[] smallXml,
            byte[] smallJson,
            byte[] medXml,
            byte[] medJson,
            byte[] largeXml,
            byte[] largeJson) throws Exception {

        boolean needSmall = config.scenarios().stream()
                .anyMatch(s -> s.equals("point-get") || s.equals("xquery") || s.equals("json-value"));
        boolean needMedRead = config.scenarios().stream()
                .anyMatch(s -> s.equals("stream-get-xml-med") || s.equals("stream-get-json-med"));
        boolean needMedWrite = config.scenarios().stream()
                .anyMatch(s -> s.equals("stream-put-xml-med") || s.equals("stream-put-json-med"));
        boolean needLargeRead = config.scenarios().stream()
                .anyMatch(s -> s.equals("stream-get-xml-large")
                        || s.equals("stream-get-json-large")
                        || s.startsWith("slow-reader-")
                        || s.startsWith("mid-stream-abort-"));
        boolean needLargeWrite = config.scenarios().stream()
                .anyMatch(s -> s.equals("stream-put-xml-large") || s.equals("stream-put-json-large"));

        int readRows = Math.min(16, config.seedRows());
        int writeRows = config.seedRows();

        String smallXmlStr = new String(smallXml, StandardCharsets.UTF_8);
        String smallJsonStr = new String(smallJson, StandardCharsets.UTF_8);

        List<Integer> smallIds = new ArrayList<>();
        List<Integer> medReadIds = new ArrayList<>();
        List<Integer> medWriteIds = new ArrayList<>();
        List<Integer> largeReadIds = new ArrayList<>();
        List<Integer> largeWriteIds = new ArrayList<>();

        System.out.println("Seeding benchmark rows ...");
        if (needSmall) {
            for (int i = 0; i < readRows; i++) {
                smallIds.add(client.createDocument("bench-small-" + i, smallXmlStr, smallJsonStr));
            }
        }
        if (needMedRead) {
            for (int i = 0; i < readRows; i++) {
                int id = client.createDocument("bench-med-r-" + i, null, null);
                must2xx(client.streamPut("/documents/" + id + "/xml", APPLICATION_XML, medXml), "seed med xml");
                must2xx(client.streamPut("/documents/" + id + "/json", APPLICATION_JSON, medJson), "seed med json");
                medReadIds.add(id);
            }
        }
        if (needMedWrite) {
            for (int i = 0; i < writeRows; i++) {
                medWriteIds.add(client.createDocument("bench-med-w-" + i, smallXmlStr, smallJsonStr));
            }
        }
        if (needLargeRead) {
            for (int i = 0; i < readRows; i++) {
                int id = client.createDocument("bench-large-r-" + i, null, null);
                must2xx(client.streamPut("/documents/" + id + "/xml", APPLICATION_XML, largeXml), "seed large xml");
                must2xx(client.streamPut("/documents/" + id + "/json", APPLICATION_JSON, largeJson), "seed large json");
                largeReadIds.add(id);
            }
        }
        if (needLargeWrite) {
            for (int i = 0; i < writeRows; i++) {
                largeWriteIds.add(client.createDocument("bench-large-w-" + i, smallXmlStr, smallJsonStr));
            }
        }

        System.out.printf(Locale.US,
                "Seeded %d rows (small=%dB/%dB, med=%dB/%dB, large=%dB/%dB).%n",
                smallIds.size() + medReadIds.size() + medWriteIds.size() + largeReadIds.size() + largeWriteIds.size(),
                smallXml.length, smallJson.length,
                medXml.length, medJson.length,
                largeXml.length, largeJson.length);

        return new SeededDataset(
                smallIds, medReadIds, medWriteIds, largeReadIds, largeWriteIds,
                smallXml.length, smallJson.length,
                medXml.length, medJson.length,
                largeXml.length, largeJson.length);
    }

    private static void cleanupDataset(ServiceClient client, SeededDataset dataset) {
        List<Integer> ids = dataset.allIds();
        System.out.println("Cleaning up " + ids.size() + " seeded rows ...");
        for (int id : ids) {
            try {
                client.deleteDocument(id);
            } catch (Exception ignored) {
            }
        }
    }

    private static ScenarioRunner.Operation buildOperation(
            String scenario,
            ServiceClient client,
            BenchmarkConfig config,
            SeededDataset ds,
            byte[] medXml,
            byte[] medJson,
            byte[] largeXml,
            byte[] largeJson) {

        return switch (scenario) {
            case "point-get" -> (w, seq) -> {
                int id = pick(ds.smallIds(), w, seq);
                return verifyNonEmpty(client.streamGet("/documents/" + id), scenario);
            };
            case "xquery" -> (w, seq) -> {
                int id = pick(ds.smallIds(), w, seq);
                return verifyNonEmpty(client.streamGet("/documents/" + id + "/xml/info"), scenario);
            };
            case "json-value" -> (w, seq) -> {
                int id = pick(ds.smallIds(), w, seq);
                return verifyNonEmpty(client.getJsonValue(id, "$.author"), scenario);
            };
            case "stream-get-xml-med" -> (w, seq) -> {
                int id = pick(ds.medReadIds(), w, seq);
                // SQL Server XML canonicalization can normalize whitespace slightly; verify >= 90% of seeded length.
                return verifyMinBytes(client.streamGet("/documents/" + id + "/xml"), (long) (ds.medXmlBytes() * 0.9), scenario);
            };
            case "stream-get-json-med" -> (w, seq) -> {
                int id = pick(ds.medReadIds(), w, seq);
                return verifyMinBytes(client.streamGet("/documents/" + id + "/json"), (long) (ds.medJsonBytes() * 0.9), scenario);
            };
            case "stream-get-xml-large" -> (w, seq) -> {
                int id = pick(ds.largeReadIds(), w, seq);
                return verifyMinBytes(client.streamGet("/documents/" + id + "/xml"), (long) (ds.largeXmlBytes() * 0.9), scenario);
            };
            case "stream-get-json-large" -> (w, seq) -> {
                int id = pick(ds.largeReadIds(), w, seq);
                return verifyMinBytes(client.streamGet("/documents/" + id + "/json"), (long) (ds.largeJsonBytes() * 0.9), scenario);
            };
            case "stream-put-xml-med" -> (w, seq) -> {
                int id = ds.medWriteIds().get(w % ds.medWriteIds().size());
                return verify2xx(client.streamPut("/documents/" + id + "/xml", APPLICATION_XML, medXml), scenario);
            };
            case "stream-put-json-med" -> (w, seq) -> {
                int id = ds.medWriteIds().get(w % ds.medWriteIds().size());
                return verify2xx(client.streamPut("/documents/" + id + "/json", APPLICATION_JSON, medJson), scenario);
            };
            case "stream-put-xml-large" -> (w, seq) -> {
                int id = ds.largeWriteIds().get(w % ds.largeWriteIds().size());
                return verify2xx(client.streamPut("/documents/" + id + "/xml", APPLICATION_XML, largeXml), scenario);
            };
            case "stream-put-json-large" -> (w, seq) -> {
                int id = ds.largeWriteIds().get(w % ds.largeWriteIds().size());
                return verify2xx(client.streamPut("/documents/" + id + "/json", APPLICATION_JSON, largeJson), scenario);
            };
            case "slow-reader-json" -> (w, seq) -> {
                int id = pick(ds.largeReadIds(), w, seq);
                return verifyMinBytes(
                        client.slowRawGet("/documents/" + id + "/json", config.slowKbps()),
                        (long) (ds.largeJsonBytes() * 0.9),
                        scenario);
            };
            case "slow-reader-xml" -> (w, seq) -> {
                int id = pick(ds.largeReadIds(), w, seq);
                return verifyMinBytes(
                        client.slowRawGet("/documents/" + id + "/xml", config.slowKbps()),
                        (long) (ds.largeXmlBytes() * 0.9),
                        scenario);
            };
            case "mid-stream-abort-json" -> (w, seq) -> {
                int id = pick(ds.largeReadIds(), w, seq);
                return verifyMinBytes(
                        client.abortRawGet("/documents/" + id + "/json", config.abortBytes()),
                        Math.min(config.abortBytes(), 1024),
                        scenario);
            };
            case "mid-stream-abort-xml" -> (w, seq) -> {
                int id = pick(ds.largeReadIds(), w, seq);
                return verifyMinBytes(
                        client.abortRawGet("/documents/" + id + "/xml", config.abortBytes()),
                        Math.min(config.abortBytes(), 1024),
                        scenario);
            };
            default -> throw new IllegalArgumentException("Unhandled scenario: " + scenario);
        };
    }

    private static int pick(List<Integer> ids, int workerIndex, long seq) {
        int idx = (int) Math.floorMod(workerIndex + seq, ids.size());
        return ids.get(idx);
    }

    private static long verify2xx(ServiceClient.HttpResult r, String context) throws IOException {
        if (!r.is2xx()) {
            throw new IOException(context + " returned HTTP " + r.status());
        }
        return r.bytesRead();
    }

    private static long verifyNonEmpty(ServiceClient.HttpResult r, String context) throws IOException {
        long bytes = verify2xx(r, context);
        if (bytes <= 0) {
            throw new IOException(context + " returned empty response body");
        }
        return bytes;
    }

    private static long verifyMinBytes(ServiceClient.HttpResult r, long minBytes, String context) throws IOException {
        long bytes = verify2xx(r, context);
        if (bytes < minBytes) {
            throw new IOException(context + " truncated response: got " + bytes + " bytes, expected >= " + minBytes);
        }
        return bytes;
    }

    private static void must2xx(ServiceClient.HttpResult r, String context) throws IOException {
        if (!r.is2xx()) {
            throw new IOException(context + " failed with HTTP " + r.status());
        }
    }

    private static String resolveLabel(BenchmarkConfig config, Map<String, Object> dbInfo) {
        if (config.label() != null && !config.label().isBlank()) {
            return config.label();
        }
        boolean virtualThread = Boolean.TRUE.equals(dbInfo.get("virtualThread"));
        return virtualThread ? "virtual" : "reactive";
    }
}
