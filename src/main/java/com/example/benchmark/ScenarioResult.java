package com.example.benchmark;

import java.util.List;
import java.util.Map;

/**
 * Serializable benchmark result models for console output, JSON/CSV persistence, and side-by-side comparison.
 */
public final class ScenarioResult {

    private ScenarioResult() {
    }

    public record RunReport(
            String label,
            String timestampUtc,
            String baseUrl,
            int concurrency,
            long warmupSeconds,
            long durationSeconds,
            double targetRatePerSec,
            int mediumKb,
            int largeKb,
            int slowKbps,
            int abortBytes,
            Map<String, Object> diagnosticsDb,
            Map<String, Object> diagnosticsPoolInitial,
            List<ScenarioMetrics> scenarios) {
    }

    public record ScenarioMetrics(
            String scenario,
            long totalRequests,
            long errors,
            double elapsedSeconds,
            double throughputRps,
            long totalBytes,
            double throughputMiBps,
            double meanMs,
            double p50Ms,
            double p95Ms,
            double p99Ms,
            double p999Ms,
            double maxMs,
            MetricsPoller.ServerMetricsSummary serverMetrics,
            String sampleError) {
    }
}
