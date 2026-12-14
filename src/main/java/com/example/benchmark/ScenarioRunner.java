package com.example.benchmark;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.HdrHistogram.Histogram;

/**
 * Runs warmup + measured phases for a single scenario using Java 21 virtual threads and
 * per-worker {@link Histogram}s merged after completion.
 */
public final class ScenarioRunner {

    // Track latencies from 1 microsecond up to 120 seconds with 3 significant digits.
    private static final long MAX_TRACKABLE_MICROS = TimeUnit.SECONDS.toMicros(120);
    private static final int SIGNIFICANT_DIGITS = 3;

    private final ServiceClient client;
    private final BenchmarkConfig config;

    @FunctionalInterface
    public interface Operation {
        /**
         * Executes one benchmark request for the given worker index and returns bytes transferred.
         * Throws an exception on non-2xx status or byte-count mismatch.
         */
        long execute(int workerIndex, long sequence) throws Exception;
    }

    public ScenarioRunner(ServiceClient client, BenchmarkConfig config) {
        this.client = client;
        this.config = config;
    }

    public ScenarioResult.ScenarioMetrics run(String scenarioName, Operation operation) throws Exception {
        if (!config.warmup().isZero()) {
            executePhase(operation, config.warmup().toNanos(), false);
        }

        MetricsPoller poller = new MetricsPoller(client, config.pollIntervalMs());
        poller.start();
        PhaseOutcome outcome;
        MetricsPoller.ServerMetricsSummary serverMetrics;
        try {
            outcome = executePhase(operation, config.duration().toNanos(), true);
        } finally {
            serverMetrics = poller.stopAndSummarize();
            poller.close();
        }

        double elapsedSec = Math.max(0.001, outcome.elapsedNanos() / 1_000_000_000.0);
        long ok = outcome.successCount();
        long errors = outcome.errorCount();
        double rps = ok / elapsedSec;
        double mibPerSec = (outcome.totalBytes() / (1024.0 * 1024.0)) / elapsedSec;

        Histogram h = outcome.histogram();
        double meanMs = h.getTotalCount() > 0 ? h.getMean() / 1000.0 : 0.0;
        double p50Ms = h.getTotalCount() > 0 ? h.getValueAtPercentile(50.0) / 1000.0 : 0.0;
        double p95Ms = h.getTotalCount() > 0 ? h.getValueAtPercentile(95.0) / 1000.0 : 0.0;
        double p99Ms = h.getTotalCount() > 0 ? h.getValueAtPercentile(99.0) / 1000.0 : 0.0;
        double p999Ms = h.getTotalCount() > 0 ? h.getValueAtPercentile(99.9) / 1000.0 : 0.0;
        double maxMs = h.getTotalCount() > 0 ? h.getMaxValue() / 1000.0 : 0.0;

        return new ScenarioResult.ScenarioMetrics(
                scenarioName,
                ok,
                errors,
                round3(elapsedSec),
                round2(rps),
                outcome.totalBytes(),
                round2(mibPerSec),
                round2(meanMs),
                round2(p50Ms),
                round2(p95Ms),
                round2(p99Ms),
                round2(p999Ms),
                round2(maxMs),
                serverMetrics,
                outcome.sampleError());
    }

    private record PhaseOutcome(
            Histogram histogram,
            long successCount,
            long errorCount,
            long totalBytes,
            long elapsedNanos,
            String sampleError) {
    }

    private record WorkerOutcome(
            Histogram histogram,
            long successCount,
            long errorCount,
            long totalBytes) {
    }

    private PhaseOutcome executePhase(Operation op, long durationNanos, boolean record) throws Exception {
        if (config.targetRatePerSec() > 0.0) {
            return executeOpenModel(op, durationNanos, record);
        }
        return executeClosedModel(op, durationNanos, record);
    }

    private PhaseOutcome executeClosedModel(Operation op, long durationNanos, boolean record) throws Exception {
        int workers = config.concurrency();
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch go = new CountDownLatch(1);
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicReference<String> sampleError = new AtomicReference<>();

        List<Future<WorkerOutcome>> futures = new ArrayList<>(workers);
        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int w = 0; w < workers; w++) {
                final int workerIndex = w;
                Callable<WorkerOutcome> task = () -> {
                    Histogram local = record ? new Histogram(1L, MAX_TRACKABLE_MICROS, SIGNIFICANT_DIGITS) : null;
                    long ok = 0;
                    long err = 0;
                    long bytes = 0;
                    long seq = 0;

                    ready.countDown();
                    go.await();

                    while (running.get()) {
                        long t0 = System.nanoTime();
                        try {
                            long b = op.execute(workerIndex, seq++);
                            long elapsedMicros = Math.max(1L, (System.nanoTime() - t0) / 1_000L);
                            if (record) {
                                local.recordValue(Math.min(elapsedMicros, MAX_TRACKABLE_MICROS));
                                ok++;
                                bytes += b;
                            }
                        } catch (Exception ex) {
                            if (record) {
                                err++;
                                sampleError.compareAndSet(null, ex.getClass().getSimpleName() + ": " + ex.getMessage());
                            }
                        }
                    }
                    return new WorkerOutcome(local, ok, err, bytes);
                };
                futures.add(exec.submit(task));
            }

            ready.await();
            long startNs = System.nanoTime();
            go.countDown();
            Thread.sleep(durationNanos / 1_000_000L, (int) (durationNanos % 1_000_000L));
            running.set(false);

            Histogram merged = new Histogram(1L, MAX_TRACKABLE_MICROS, SIGNIFICANT_DIGITS);
            long totalOk = 0;
            long totalErr = 0;
            long totalBytes = 0;
            for (Future<WorkerOutcome> f : futures) {
                WorkerOutcome wo = f.get();
                if (record && wo.histogram() != null) {
                    merged.add(wo.histogram());
                }
                totalOk += wo.successCount();
                totalErr += wo.errorCount();
                totalBytes += wo.totalBytes();
            }
            long actualElapsed = System.nanoTime() - startNs;
            return new PhaseOutcome(merged, totalOk, totalErr, totalBytes, actualElapsed, sampleError.get());
        }
    }

    /**
     * Open-model paced arrival runner (--rate &gt; 0). Dispatches requests at the target arrival
     * interval (capped by max in-flight concurrency = max(concurrency * 4, 256)) and records
     * coordinated-omission-aware latencies.
     */
    private PhaseOutcome executeOpenModel(Operation op, long durationNanos, boolean record) throws Exception {
        long intervalNanos = Math.max(1_000L, (long) (1_000_000_000.0 / config.targetRatePerSec()));
        long expectedIntervalMicros = Math.max(1L, intervalNanos / 1_000L);
        int maxInFlight = Math.max(config.concurrency() * 4, 256);
        Semaphore inFlight = new Semaphore(maxInFlight);

        Histogram merged = new Histogram(1L, MAX_TRACKABLE_MICROS, SIGNIFICANT_DIGITS);
        AtomicLong ok = new AtomicLong();
        AtomicLong err = new AtomicLong();
        AtomicLong bytes = new AtomicLong();
        AtomicReference<String> sampleError = new AtomicReference<>();

        long startNs = System.nanoTime();
        long endNs = startNs + durationNanos;
        long seq = 0;

        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            long nextDispatchNs = startNs;
            while (true) {
                long now = System.nanoTime();
                if (now >= endNs) {
                    break;
                }
                long waitNs = nextDispatchNs - now;
                if (waitNs > 1_000_000L) {
                    Thread.sleep(waitNs / 1_000_000L, (int) (waitNs % 1_000_000L));
                } else if (waitNs > 0) {
                    Thread.onSpinWait();
                }

                if (!inFlight.tryAcquire()) {
                    // Saturated: count dropped dispatch as error when measuring.
                    if (record) {
                        err.incrementAndGet();
                        sampleError.compareAndSet(null, "Client saturated (maxInFlight=" + maxInFlight + ")");
                    }
                    nextDispatchNs += intervalNanos;
                    continue;
                }

                final long scheduledNs = nextDispatchNs;
                final long currentSeq = seq++;
                final int workerIndex = (int) (currentSeq % Math.max(1, config.concurrency()));
                nextDispatchNs += intervalNanos;

                exec.submit(() -> {
                    try {
                        long b = op.execute(workerIndex, currentSeq);
                        long latencyMicros = Math.max(1L, (System.nanoTime() - scheduledNs) / 1_000L);
                        if (record) {
                            synchronized (merged) {
                                merged.recordValueWithExpectedInterval(
                                        Math.min(latencyMicros, MAX_TRACKABLE_MICROS),
                                        expectedIntervalMicros);
                            }
                            ok.incrementAndGet();
                            bytes.addAndGet(b);
                        }
                    } catch (Exception ex) {
                        if (record) {
                            err.incrementAndGet();
                            sampleError.compareAndSet(null, ex.getClass().getSimpleName() + ": " + ex.getMessage());
                        }
                    } finally {
                        inFlight.release();
                    }
                });
            }
        }

        long actualElapsed = System.nanoTime() - startNs;
        return new PhaseOutcome(merged, ok.get(), err.get(), bytes.get(), actualElapsed, sampleError.get());
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static double round3(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
