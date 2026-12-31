package dev.soramc.sorapaper.perf;

import dev.soramc.sorapaper.async.SoraBoundedTaskWaiter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SoraDiagnosticsTest {

    private static final long MS = 1_000_000L;

    @BeforeEach
    @AfterEach
    void resetDiagnostics() {
        SoraDiagnostics.resetForTesting();
    }

    @Test
    void computesAccurateGlobalMsptPercentilesBeforeAndAfterRingWrap() {
        assertEquals(SoraDiagnostics.MsptStats.EMPTY, SoraDiagnostics.snapshotGlobalMspt());

        // Partial window (10 samples: 1ms..10ms) -> no zero-padding bias
        for (int i = 1; i <= 10; i++) {
            SoraDiagnostics.recordGlobalTickNanos(i * MS);
        }
        final SoraDiagnostics.MsptStats partial = SoraDiagnostics.snapshotGlobalMspt();
        assertEquals(10, partial.sampleCount());
        assertEquals(5.5, partial.meanMs(), 0.05);
        assertEquals(5.0, partial.p50Ms(), 0.05);
        assertEquals(10.0, partial.p95Ms(), 0.05);
        assertEquals(10.0, partial.p99Ms(), 0.05);

        // Overwrite full 100-tick ring buffer with 95x 20ms, 4x 40ms, 1x 80ms
        for (int i = 0; i < 95; i++) {
            SoraDiagnostics.recordGlobalTickNanos(20L * MS);
        }
        for (int i = 0; i < 4; i++) {
            SoraDiagnostics.recordGlobalTickNanos(40L * MS);
        }
        SoraDiagnostics.recordGlobalTickNanos(80L * MS);

        final SoraDiagnostics.MsptStats full = SoraDiagnostics.snapshotGlobalMspt();
        assertEquals(100, full.sampleCount());
        assertEquals(21.4, full.meanMs(), 0.05);
        assertEquals(20.0, full.p50Ms(), 0.05);
        assertEquals(20.0, full.p95Ms(), 0.05);
        assertEquals(40.0, full.p99Ms(), 0.05);
        assertEquals(80.0, full.maxMs(), 0.05);
    }

    @Test
    void tracksCacheHitMissRatiosAndBoundedWaitTimeouts() throws Exception {
        for (int i = 0; i < 3; i++) {
            SoraDiagnostics.recordPathTypeCacheHit();
        }
        SoraDiagnostics.recordPathTypeCacheMiss();

        SoraDiagnostics.recordItemLoreFastHit();
        SoraDiagnostics.recordItemLoreFastHit();
        SoraDiagnostics.recordItemLoreFallback();
        SoraDiagnostics.recordMapColorCacheHits(16384);
        SoraDiagnostics.recordMapColorSimdPixels(256);

        final SoraDiagnostics.CacheStats caches = SoraDiagnostics.snapshotCaches(true, true, 5, 2);
        assertEquals(3L, caches.pathTypeHits());
        assertEquals(1L, caches.pathTypeMisses());
        assertEquals(75.0, caches.pathTypeHitRatePercent(), 0.01);
        assertEquals(2L, caches.itemLoreFastHits());
        assertEquals(1L, caches.itemLoreFallbacks());
        assertEquals(66.67, caches.itemLoreFastRatePercent(), 0.05);
        assertEquals(16384L, caches.mapColorCacheHits());
        assertEquals(256L, caches.mapColorSimdPixels());
        assertEquals(5, caches.lithiumItemTrackerSections());
        assertEquals(2, caches.lithiumContainerTrackerSections());

        // Trigger a real SoraBoundedTaskWaiter timeout for AsyncEntityTracker & PWT classification
        final ExecutorService exec = Executors.newSingleThreadExecutor();
        final CountDownLatch release = new CountDownLatch(1);
        try {
            final Future<?> stalled = exec.submit(() -> {
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
            SoraBoundedTaskWaiter.awaitAll(List.of(stalled), 15L, "AsyncEntityTracker[minecraft:overworld]", null);
            SoraBoundedTaskWaiter.awaitAll(List.of(stalled), 15L, "ParallelWorldTicking", null);
        } finally {
            release.countDown();
            exec.shutdownNow();
            exec.awaitTermination(5, TimeUnit.SECONDS);
        }

        final SoraDiagnostics.TimeoutStats timeouts = SoraDiagnostics.snapshotTimeouts();
        assertEquals(1L, timeouts.trackerTimeouts());
        assertEquals(1L, timeouts.pwtTimeouts());
        assertEquals(0L, timeouts.otherTimeouts());
        assertEquals(2L, timeouts.totalTimeouts());
        assertEquals("ParallelWorldTicking", timeouts.lastTimeoutLabel());
        assertTrue(timeouts.lastTimeoutElapsedMs() >= 10L);
        assertTrue(timeouts.lastTimeoutTimeNs() > 0L);

        final SoraDiagnostics.JvmStats jvm = SoraDiagnostics.snapshotJvm();
        assertTrue(jvm.heapMaxMb() > 0L);
        assertTrue(jvm.liveThreads() > 0);
        assertEquals("never", SoraDiagnostics.formatAgeSeconds(0L, 1_000_000_000L));
        assertNotNull(SoraDiagnostics.formatAgeSeconds(1_000_000_000L, 75_000_000_000L));
        assertEquals("1m14s ago", SoraDiagnostics.formatAgeSeconds(1_000_000_000L, 75_000_000_000L));
    }
}
