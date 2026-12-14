package com.example.benchmark;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

/**
 * Formats aligned console summary tables, saves JSON + CSV run reports, and renders side-by-side
 * comparison tables across multiple saved JSON reports.
 */
public final class ReportWriter {

    private final ObjectMapper mapper;

    public ReportWriter(ObjectMapper mapper) {
        this.mapper = mapper.copy().enable(SerializationFeature.INDENT_OUTPUT);
    }

    public void printSingleReport(ScenarioResult.RunReport report) {
        System.out.println();
        System.out.printf(Locale.US,
                "=== Benchmark Summary: %s (%s) | concurrency=%d | warmup=%ds | duration=%ds | rate=%s ===%n",
                report.label(),
                report.baseUrl(),
                report.concurrency(),
                report.warmupSeconds(),
                report.durationSeconds(),
                report.targetRatePerSec() > 0 ? report.targetRatePerSec() + " rps" : "max");

        String header = String.format(Locale.US,
                "%-23s %8s %6s %9s %8s %8s %8s %8s %8s %8s %7s %7s %10s",
                "Scenario", "Reqs", "Err", "RPS", "MiB/s", "p50ms", "p95ms", "p99ms", "maxms",
                "HeapMB", "CPU%", "GCms", "Pool(p/a)");
        System.out.println(header);
        System.out.println("-".repeat(header.length()));

        for (ScenarioResult.ScenarioMetrics m : report.scenarios()) {
            MetricsPoller.ServerMetricsSummary s = m.serverMetrics();
            String poolCol = s.peakPoolAcquired() + "/" + s.postRunPoolAcquired();
            System.out.printf(Locale.US,
                    "%-23s %8d %6d %9.1f %8.2f %8.2f %8.2f %8.2f %8.2f %8.1f %7.1f %7.1f %10s%n",
                    m.scenario(),
                    m.totalRequests(),
                    m.errors(),
                    m.throughputRps(),
                    m.throughputMiBps(),
                    m.p50Ms(),
                    m.p95Ms(),
                    m.p99Ms(),
                    m.maxMs(),
                    s.peakHeapMb(),
                    s.peakCpuPct(),
                    s.gcPauseTotalMsDelta(),
                    poolCol);
            if (m.sampleError() != null) {
                System.out.println("   sample error: " + m.sampleError());
            }
        }
        System.out.println("Pool(p/a) = peak acquired during scenario / acquired 250ms after scenario (0 = no leak).");
    }

    public Path writeReportFiles(ScenarioResult.RunReport report, Path outputDir) throws IOException {
        Files.createDirectories(outputDir);
        String safeLabel = report.label().replaceAll("[^a-zA-Z0-9._-]+", "_");
        String ts = report.timestampUtc().replace(":", "").replace("-", "").replace(".", "");
        if (ts.length() > 15) {
            ts = ts.substring(0, 15);
        }
        String baseName = ts + "_" + safeLabel + "_c" + report.concurrency();
        Path jsonPath = outputDir.resolve(baseName + ".json");
        Path csvPath = outputDir.resolve(baseName + ".csv");

        mapper.writeValue(jsonPath.toFile(), report);
        Files.writeString(csvPath, toCsv(report), StandardCharsets.UTF_8);
        return jsonPath;
    }

    public void printComparison(List<Path> jsonFiles) throws IOException {
        List<ScenarioResult.RunReport> reports = new java.util.ArrayList<>(jsonFiles.size());
        Set<String> allScenarios = new LinkedHashSet<>();
        for (Path path : jsonFiles) {
            ScenarioResult.RunReport r = mapper.readValue(path.toFile(), ScenarioResult.RunReport.class);
            reports.add(r);
            for (ScenarioResult.ScenarioMetrics m : r.scenarios()) {
                allScenarios.add(m.scenario());
            }
        }

        List<Map<String, ScenarioResult.ScenarioMetrics>> byScenario = new java.util.ArrayList<>();
        for (ScenarioResult.RunReport r : reports) {
            Map<String, ScenarioResult.ScenarioMetrics> map = new LinkedHashMap<>();
            for (ScenarioResult.ScenarioMetrics m : r.scenarios()) {
                map.put(m.scenario(), m);
            }
            byScenario.add(map);
        }

        System.out.println();
        System.out.println("=== Side-by-Side Comparison ===");
        for (int i = 0; i < reports.size(); i++) {
            ScenarioResult.RunReport r = reports.get(i);
            System.out.printf(Locale.US, "  [%d] %-24s (c=%d, warmup=%ds, dur=%ds, virtual=%s) <- %s%n",
                    i + 1,
                    r.label(),
                    r.concurrency(),
                    r.warmupSeconds(),
                    r.durationSeconds(),
                    r.diagnosticsDb() != null ? r.diagnosticsDb().get("virtualThread") : "?",
                    jsonFiles.get(i));
        }

        String header = String.format(Locale.US,
                "%-23s %-18s %9s %8s %8s %8s %8s %7s %7s %6s",
                "Scenario", "Run", "RPS", "MiB/s", "p50ms", "p99ms", "HeapMB", "CPU%", "GCms", "Err");
        System.out.println();
        System.out.println(header);
        System.out.println("-".repeat(header.length()));

        for (String scenario : allScenarios) {
            for (int i = 0; i < reports.size(); i++) {
                ScenarioResult.ScenarioMetrics m = byScenario.get(i).get(scenario);
                if (m == null) {
                    continue;
                }
                MetricsPoller.ServerMetricsSummary s = m.serverMetrics();
                String runName = reports.get(i).label();
                if (runName.length() > 18) {
                    runName = runName.substring(0, 18);
                }
                System.out.printf(Locale.US,
                        "%-23s %-18s %9.1f %8.2f %8.2f %8.2f %8.1f %7.1f %7.1f %6d%n",
                        i == 0 ? scenario : "",
                        runName,
                        m.throughputRps(),
                        m.throughputMiBps(),
                        m.p50Ms(),
                        m.p99Ms(),
                        s.peakHeapMb(),
                        s.peakCpuPct(),
                        s.gcPauseTotalMsDelta(),
                        m.errors());
            }
            System.out.println();
        }
    }

    private static String toCsv(ScenarioResult.RunReport report) {
        StringBuilder sb = new StringBuilder();
        sb.append("label,concurrency,scenario,requests,errors,elapsed_s,rps,total_bytes,mib_per_s,")
                .append("mean_ms,p50_ms,p95_ms,p99_ms,p999_ms,max_ms,")
                .append("peak_heap_mb,gc_count_delta,gc_ms_delta,avg_cpu_pct,peak_cpu_pct,")
                .append("peak_threads,peak_pool_alloc,peak_pool_acquired,peak_pool_pending,post_pool_acquired\n");
        for (ScenarioResult.ScenarioMetrics m : report.scenarios()) {
            MetricsPoller.ServerMetricsSummary s = m.serverMetrics();
            sb.append(escapeCsv(report.label())).append(',')
                    .append(report.concurrency()).append(',')
                    .append(m.scenario()).append(',')
                    .append(m.totalRequests()).append(',')
                    .append(m.errors()).append(',')
                    .append(m.elapsedSeconds()).append(',')
                    .append(m.throughputRps()).append(',')
                    .append(m.totalBytes()).append(',')
                    .append(m.throughputMiBps()).append(',')
                    .append(m.meanMs()).append(',')
                    .append(m.p50Ms()).append(',')
                    .append(m.p95Ms()).append(',')
                    .append(m.p99Ms()).append(',')
                    .append(m.p999Ms()).append(',')
                    .append(m.maxMs()).append(',')
                    .append(s.peakHeapMb()).append(',')
                    .append(s.gcPauseCountDelta()).append(',')
                    .append(s.gcPauseTotalMsDelta()).append(',')
                    .append(s.avgCpuPct()).append(',')
                    .append(s.peakCpuPct()).append(',')
                    .append(s.peakLiveThreads()).append(',')
                    .append(s.peakPoolAllocated()).append(',')
                    .append(s.peakPoolAcquired()).append(',')
                    .append(s.peakPoolPending()).append(',')
                    .append(s.postRunPoolAcquired()).append('\n');
        }
        return sb.toString();
    }

    private static String escapeCsv(String v) {
        if (v.contains(",") || v.contains("\"") || v.contains("\n")) {
            return "\"" + v.replace("\"", "\"\"") + "\"";
        }
        return v;
    }
}
