/*
 * SoraPaper — High-Performance Paper 26.2 Fork
 * Copyright (C) 2026 SoraMC / Adminmikun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package dev.soramc.sorapaper.perf;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Low-overhead runtime telemetry aggregator for {@code /sorapaper diagnostics},
 * {@code /sorapaper scaler}, and {@code /sorapaper status}.
 *
 * <p>Threading &amp; overhead model:
 * <ul>
 *   <li>Global tick window uses a fixed {@code long[100]} ring buffer with zero heap allocation on
 *       the main tick hot path; percentile sorting only happens on command inspection.</li>
 *   <li>High-frequency cache counters ({@code PathTypeCache}, {@code ItemLoreFastEquals},
 *       {@code MapColorMatcher}) use contended-safe {@link LongAdder}s and are compiled out via
 *       {@code SoraStaticConfig.DIAGNOSTICS_CACHE_COUNTERS} when disabled.</li>
 *   <li>Rare timeout/error counters use {@link AtomicLong} only on failure/overflow paths.</li>
 * </ul>
 */
@NullMarked
public final class SoraDiagnostics {

    public static final int SAMPLE_WINDOW = SoraAdaptiveScaler.SAMPLE_WINDOW;
    private static final double NANOS_TO_MS = 1.0e-6;

    /**
     * Immutable percentile summary over a sliding window of tick durations (in milliseconds).
     */
    public record MsptStats(
        int sampleCount,
        double meanMs,
        double p50Ms,
        double p95Ms,
        double p99Ms,
        double maxMs
    ) {
        public static final MsptStats EMPTY = new MsptStats(0, 0.0, 0.0, 0.0, 0.0, 0.0);
    }

    /**
     * Immutable snapshot of cache hit/miss and fast-path ratios.
     */
    public record CacheStats(
        boolean countersEnabled,
        long pathTypeHits,
        long pathTypeMisses,
        long itemLoreFastHits,
        long itemLoreFallbacks,
        boolean mapColorCacheReady,
        long mapColorCacheHits,
        long mapColorSimdPixels,
        long mapColorScalarPixels,
        int lithiumItemTrackerSections,
        int lithiumContainerTrackerSections
    ) {
        public double pathTypeHitRatePercent() {
            return ratioPercent(this.pathTypeHits, this.pathTypeHits + this.pathTypeMisses);
        }

        public double itemLoreFastRatePercent() {
            return ratioPercent(this.itemLoreFastHits, this.itemLoreFastHits + this.itemLoreFallbacks);
        }

        private static double ratioPercent(final long part, final long total) {
            return total <= 0L ? 0.0 : (part * 100.0) / total;
        }
    }

    /**
     * Immutable snapshot of bounded-wait timeout counters across Layer 3 subsystems.
     */
    public record TimeoutStats(
        long trackerTimeouts,
        long pwtTimeouts,
        long otherTimeouts,
        @Nullable String lastTimeoutLabel,
        long lastTimeoutElapsedMs,
        long lastTimeoutTimeNs
    ) {
        public long totalTimeouts() {
            return this.trackerTimeouts + this.pwtTimeouts + this.otherTimeouts;
        }
    }

    /**
     * Immutable snapshot of async worker queues and error/fallback counts.
     */
    public record WorkerStats(
        boolean asyncMobSpawnEnabled,
        int mobSpawnQueueDepth,
        long mobSpawnSubmitted,
        long mobSpawnErrors,
        boolean asyncPathEnabled,
        int pathQueueDepth,
        int pathQueueCapacity,
        int pathActiveThreads,
        long pathCompleted,
        long pathCallerRunsFallbacks,
        boolean asyncTrackerEnabled,
        int trackerQueueDepth,
        int trackerQueueCapacity,
        long trackerInlineFallbacks,
        long trackerOverlapSkips,
        boolean pwtEnabled,
        int pwtMaxThreads,
        TimeoutStats timeouts
    ) {
    }

    /**
     * Immutable JVM heap and GC summary read on demand during command execution.
     */
    public record JvmStats(
        long heapUsedMb,
        long heapCommittedMb,
        long heapMaxMb,
        long gcCount,
        long gcTimeMs,
        int liveThreads
    ) {
    }

    // Global 100-tick zero-allocation ring buffer
    private static final long[] GLOBAL_TICK_SAMPLES_NS = new long[SAMPLE_WINDOW];
    private static final Object GLOBAL_TICK_LOCK = new Object();
    private static int globalWriteIndex = 0;
    private static int globalSampleCount = 0;

    // Cache counters (LongAdder for low contention under multi-threaded pathfinding/map rendering)
    private static final LongAdder PATH_TYPE_HITS = new LongAdder();
    private static final LongAdder PATH_TYPE_MISSES = new LongAdder();
    private static final LongAdder ITEM_LORE_FAST_HITS = new LongAdder();
    private static final LongAdder ITEM_LORE_FALLBACKS = new LongAdder();
    private static final LongAdder MAP_COLOR_CACHE_HITS = new LongAdder();
    private static final LongAdder MAP_COLOR_SIMD_PIXELS = new LongAdder();
    private static final LongAdder MAP_COLOR_SCALAR_PIXELS = new LongAdder();

    // Bounded-wait timeout telemetry
    private static final AtomicLong TRACKER_TIMEOUTS = new AtomicLong();
    private static final AtomicLong PWT_TIMEOUTS = new AtomicLong();
    private static final AtomicLong OTHER_TIMEOUTS = new AtomicLong();
    private static volatile @Nullable String lastTimeoutLabel;
    private static volatile long lastTimeoutElapsedMs;
    private static volatile long lastTimeoutTimeNs;

    private SoraDiagnostics() {
    }

    /**
     * Records one completed server tick duration (in nanoseconds) into the global 100-tick window.
     * Zero heap allocation.
     */
    public static void recordGlobalTickNanos(final long tickDurationNanos) {
        final long clamped = Math.max(0L, tickDurationNanos);
        synchronized (GLOBAL_TICK_LOCK) {
            GLOBAL_TICK_SAMPLES_NS[globalWriteIndex] = clamped;
            globalWriteIndex = (globalWriteIndex + 1) % SAMPLE_WINDOW;
            if (globalSampleCount < SAMPLE_WINDOW) {
                globalSampleCount++;
            }
        }
    }

    /**
     * Computes {@code mean / p50 / p95 / p99 / max} MSPT over the global 100-tick window.
     */
    public static MsptStats snapshotGlobalMspt() {
        final long[] copy;
        final int count;
        synchronized (GLOBAL_TICK_LOCK) {
            count = globalSampleCount;
            if (count == 0) {
                return MsptStats.EMPTY;
            }
            copy = Arrays.copyOf(GLOBAL_TICK_SAMPLES_NS, count);
        }
        return computeMsptStats(copy, count);
    }

    /**
     * Computes {@code mean / p50 / p95 / p99 / max} MSPT from a caller-supplied nanosecond sample array.
     */
    public static MsptStats computeMsptStats(final long[] samplesNs, final int count) {
        final int effective = Math.min(samplesNs.length, Math.max(0, count));
        if (effective == 0) {
            return MsptStats.EMPTY;
        }
        final long[] sorted = new long[effective];
        long sum = 0L;
        for (int i = 0; i < effective; i++) {
            final long v = Math.max(0L, samplesNs[i]);
            sum += v;
            sorted[i] = v;
        }
        Arrays.sort(sorted);
        final double mean = ((double) sum / effective) * NANOS_TO_MS;
        final double p50 = sorted[SoraAdaptiveScaler.percentileIndex(effective, 0.50)] * NANOS_TO_MS;
        final double p95 = sorted[SoraAdaptiveScaler.percentileIndex(effective, 0.95)] * NANOS_TO_MS;
        final double p99 = sorted[SoraAdaptiveScaler.percentileIndex(effective, 0.99)] * NANOS_TO_MS;
        final double max = sorted[effective - 1] * NANOS_TO_MS;
        return new MsptStats(effective, mean, p50, p95, p99, max);
    }

    public static void recordPathTypeCacheHit() {
        PATH_TYPE_HITS.increment();
    }

    public static void recordPathTypeCacheMiss() {
        PATH_TYPE_MISSES.increment();
    }

    public static void recordItemLoreFastHit() {
        ITEM_LORE_FAST_HITS.increment();
    }

    public static void recordItemLoreFallback() {
        ITEM_LORE_FALLBACKS.increment();
    }

    public static void recordMapColorCacheHits(final int pixelCount) {
        if (pixelCount > 0) {
            MAP_COLOR_CACHE_HITS.add(pixelCount);
        }
    }

    public static void recordMapColorSimdPixels(final int pixelCount) {
        if (pixelCount > 0) {
            MAP_COLOR_SIMD_PIXELS.add(pixelCount);
        }
    }

    public static void recordMapColorScalarPixels(final int pixelCount) {
        if (pixelCount > 0) {
            MAP_COLOR_SCALAR_PIXELS.add(pixelCount);
        }
    }

    /**
     * Records a bounded-wait timeout event from {@code SoraBoundedTaskWaiter}.
     */
    public static void recordBoundedWaitTimeout(final String label, final long elapsedMs) {
        final String lower = label.toLowerCase(Locale.ROOT);
        if (lower.contains("tracker")) {
            TRACKER_TIMEOUTS.incrementAndGet();
        } else if (lower.contains("parallel") || lower.contains("pwt") || lower.contains("world")) {
            PWT_TIMEOUTS.incrementAndGet();
        } else {
            OTHER_TIMEOUTS.incrementAndGet();
        }
        lastTimeoutLabel = label;
        lastTimeoutElapsedMs = Math.max(0L, elapsedMs);
        lastTimeoutTimeNs = System.nanoTime();
    }

    public static TimeoutStats snapshotTimeouts() {
        return new TimeoutStats(
            TRACKER_TIMEOUTS.get(),
            PWT_TIMEOUTS.get(),
            OTHER_TIMEOUTS.get(),
            lastTimeoutLabel,
            lastTimeoutElapsedMs,
            lastTimeoutTimeNs
        );
    }

    public static CacheStats snapshotCaches(
        final boolean countersEnabled,
        final boolean mapColorCacheReady,
        final int lithiumItemSections,
        final int lithiumContainerSections
    ) {
        return new CacheStats(
            countersEnabled,
            PATH_TYPE_HITS.sum(),
            PATH_TYPE_MISSES.sum(),
            ITEM_LORE_FAST_HITS.sum(),
            ITEM_LORE_FALLBACKS.sum(),
            mapColorCacheReady,
            MAP_COLOR_CACHE_HITS.sum(),
            MAP_COLOR_SIMD_PIXELS.sum(),
            MAP_COLOR_SCALAR_PIXELS.sum(),
            lithiumItemSections,
            lithiumContainerSections
        );
    }

    public static JvmStats snapshotJvm() {
        final Runtime rt = Runtime.getRuntime();
        final long maxMb = rt.maxMemory() / (1024L * 1024L);
        final long committedMb = rt.totalMemory() / (1024L * 1024L);
        final long usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L);
        long gcCount = 0L;
        long gcTimeMs = 0L;
        for (final GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            final long c = gc.getCollectionCount();
            final long t = gc.getCollectionTime();
            if (c > 0L) gcCount += c;
            if (t > 0L) gcTimeMs += t;
        }
        return new JvmStats(usedMb, committedMb, maxMb, gcCount, gcTimeMs, Thread.activeCount());
    }

    public static String formatAgeSeconds(final long eventTimeNs, final long nowNs) {
        if (eventTimeNs == 0L) {
            return "never";
        }
        final long deltaSec = TimeUnit.NANOSECONDS.toSeconds(Math.max(0L, nowNs - eventTimeNs));
        if (deltaSec < 60L) {
            return deltaSec + "s ago";
        }
        final long mins = deltaSec / 60L;
        final long remSec = deltaSec % 60L;
        return mins + "m" + remSec + "s ago";
    }

    /**
     * Resets all static diagnostic buffers and counters for isolated JUnit tests.
     */
    public static void resetForTesting() {
        synchronized (GLOBAL_TICK_LOCK) {
            Arrays.fill(GLOBAL_TICK_SAMPLES_NS, 0L);
            globalWriteIndex = 0;
            globalSampleCount = 0;
        }
        PATH_TYPE_HITS.reset();
        PATH_TYPE_MISSES.reset();
        ITEM_LORE_FAST_HITS.reset();
        ITEM_LORE_FALLBACKS.reset();
        MAP_COLOR_CACHE_HITS.reset();
        MAP_COLOR_SIMD_PIXELS.reset();
        MAP_COLOR_SCALAR_PIXELS.reset();
        TRACKER_TIMEOUTS.set(0L);
        PWT_TIMEOUTS.set(0L);
        OTHER_TIMEOUTS.set(0L);
        lastTimeoutLabel = null;
        lastTimeoutElapsedMs = 0L;
        lastTimeoutTimeNs = 0L;
    }
}
