package com.example.benchmark;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Samples {@code /diagnostics/pool} and Spring Boot Actuator JVM metrics during a measured
 * benchmark scenario to capture peak heap, GC pause deltas, CPU, thread counts, and pool pressure.
 */
public final class MetricsPoller implements AutoCloseable {

    private final ServiceClient client;
    private final int intervalMs;
    private final ScheduledExecutorService scheduler;

    private double startGcCount = -1;
    private double startGcTotalSec = -1;
    private double endGcCount = -1;
    private double endGcTotalSec = -1;

    private double peakHeapMb = 0;
    private double cpuSumPct = 0;
    private int cpuSamples = 0;
    private double peakCpuPct = 0;
    private int peakLiveThreads = 0;
    private int peakPoolAllocated = 0;
    private int peakPoolAcquired = 0;
    private int peakPoolPending = 0;

    public record ServerMetricsSummary(
            double peakHeapMb,
            long gcPauseCountDelta,
            double gcPauseTotalMsDelta,
            double avgCpuPct,
            double peakCpuPct,
            int peakLiveThreads,
            int peakPoolAllocated,
            int peakPoolAcquired,
            int peakPoolPending,
            int postRunPoolAcquired,
            int postRunPoolPending) {
    }

    public MetricsPoller(ServiceClient client, int intervalMs) {
        this.client = client;
        this.intervalMs = intervalMs;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "metrics-poller");
            t.setDaemon(true);
            return t;
        });
    }

    public void start() {
        GcSnapshot gc = readGc();
        if (gc != null) {
            this.startGcCount = gc.count();
            this.startGcTotalSec = gc.totalSec();
        }
        sampleOnce();
        scheduler.scheduleAtFixedRate(this::sampleOnce, intervalMs, intervalMs, TimeUnit.MILLISECONDS);
    }

    public ServerMetricsSummary stopAndSummarize() {
        scheduler.shutdownNow();
        try {
            scheduler.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        // Wait briefly for in-flight server cleanup (especially after mid-stream-abort) before reading post-run pool.
        try {
            Thread.sleep(250);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        GcSnapshot gc = readGc();
        if (gc != null) {
            this.endGcCount = gc.count();
            this.endGcTotalSec = gc.totalSec();
        }

        int postAcquired = -1;
        int postPending = -1;
        try {
            JsonNode pool = client.getJsonNode("/diagnostics/pool");
            if (pool != null && pool.has("acquiredSize")) {
                postAcquired = pool.get("acquiredSize").asInt(-1);
                postPending = pool.has("pendingAcquireSize") ? pool.get("pendingAcquireSize").asInt(-1) : 0;
            }
        } catch (Exception ignored) {
        }

        long gcCountDelta = (startGcCount >= 0 && endGcCount >= 0)
                ? Math.max(0L, Math.round(endGcCount - startGcCount))
                : 0L;
        double gcMsDelta = (startGcTotalSec >= 0 && endGcTotalSec >= 0)
                ? Math.max(0.0, (endGcTotalSec - startGcTotalSec) * 1000.0)
                : 0.0;
        double avgCpu = cpuSamples > 0 ? (cpuSumPct / cpuSamples) : 0.0;

        return new ServerMetricsSummary(
                round2(peakHeapMb),
                gcCountDelta,
                round2(gcMsDelta),
                round2(avgCpu),
                round2(peakCpuPct),
                peakLiveThreads,
                peakPoolAllocated,
                peakPoolAcquired,
                peakPoolPending,
                postAcquired,
                postPending);
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }

    private synchronized void sampleOnce() {
        try {
            Double heapBytes = readMetricValue("/actuator/metrics/jvm.memory.used?tag=area:heap", "VALUE");
            if (heapBytes != null) {
                double mb = heapBytes / (1024.0 * 1024.0);
                if (mb > peakHeapMb) {
                    peakHeapMb = mb;
                }
            }
            Double cpu = readMetricValue("/actuator/metrics/process.cpu.usage", "VALUE");
            if (cpu != null && !cpu.isNaN() && cpu >= 0.0) {
                double pct = cpu * 100.0;
                cpuSumPct += pct;
                cpuSamples++;
                if (pct > peakCpuPct) {
                    peakCpuPct = pct;
                }
            }
            Double threads = readMetricValue("/actuator/metrics/jvm.threads.live", "VALUE");
            if (threads != null) {
                peakLiveThreads = Math.max(peakLiveThreads, (int) Math.round(threads));
            }
            JsonNode pool = client.getJsonNode("/diagnostics/pool");
            if (pool != null && pool.path("pooled").asBoolean(false)) {
                peakPoolAllocated = Math.max(peakPoolAllocated, pool.path("allocatedSize").asInt(0));
                peakPoolAcquired = Math.max(peakPoolAcquired, pool.path("acquiredSize").asInt(0));
                peakPoolPending = Math.max(peakPoolPending, pool.path("pendingAcquireSize").asInt(0));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
            // Keep polling resilient if a single scrape times out under extreme load.
        }
    }

    private record GcSnapshot(double count, double totalSec) {
    }

    private GcSnapshot readGc() {
        try {
            JsonNode node = client.getJsonNode("/actuator/metrics/jvm.gc.pause");
            if (node == null || !node.has("measurements")) {
                return null;
            }
            double count = 0;
            double total = 0;
            for (JsonNode m : node.get("measurements")) {
                String stat = m.path("statistic").asText("");
                if ("COUNT".equals(stat)) {
                    count = m.path("value").asDouble(0);
                } else if ("TOTAL_TIME".equals(stat)) {
                    total = m.path("value").asDouble(0);
                }
            }
            String unit = node.path("baseUnit").asText("seconds");
            if ("milliseconds".equalsIgnoreCase(unit)) {
                total = total / 1000.0;
            }
            return new GcSnapshot(count, total);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private Double readMetricValue(String path, String statName) throws Exception {
        JsonNode node = client.getJsonNode(path);
        if (node == null || !node.has("measurements")) {
            return null;
        }
        for (JsonNode m : node.get("measurements")) {
            if (statName.equals(m.path("statistic").asText(""))) {
                return m.path("value").asDouble();
            }
        }
        return null;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
