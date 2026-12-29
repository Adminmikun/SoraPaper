/*
 * SoraPaper — High-Performance Paper 26.2 Fork
 * Copyright (C) 2026 SoraMC / Adminmikun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package dev.soramc.sorapaper.async;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SoraAsyncErrorRateLimiterTest {

    @Test
    void logsFirstFailureImmediatelyRateLimitsBurstAndReportsSuppressedCountAfterInterval() {
        final AtomicLong clockNs = new AtomicLong(TimeUnit.SECONDS.toNanos(100));
        final List<String> logged = new ArrayList<>();
        final SoraAsyncErrorRateLimiter limiter = new SoraAsyncErrorRateLimiter(
            TimeUnit.SECONDS.toNanos(10),
            clockNs::get,
            (msg, err) -> logged.add(msg)
        );

        // First failure logs immediately (0 suppressed)
        limiter.record("minecraft:overworld", new IllegalStateException("boom-0"));
        assertEquals(1, logged.size());
        assertTrue(logged.getFirst().contains("minecraft:overworld"));

        // 19 rapid failures at 20 TPS (50ms apart) within 10s window -> suppressed without log spam
        for (int i = 1; i <= 19; i++) {
            clockNs.addAndGet(TimeUnit.MILLISECONDS.toNanos(50));
            limiter.record("minecraft:overworld", new IllegalStateException("boom-" + i));
        }
        assertEquals(1, logged.size(), "Burst failures within 10s window must be rate-limited");
        assertEquals(19L, limiter.suppressedSinceLastLog());

        // Next failure once >= 10s have elapsed logs again with suppressed count and resets counter
        clockNs.addAndGet(TimeUnit.SECONDS.toNanos(10));
        limiter.record("minecraft:overworld", new IllegalStateException("boom-20"));
        assertEquals(2, logged.size());
        assertTrue(logged.get(1).contains("19"), "Rate-limited log entry must include suppressed failure count");
        assertEquals(0L, limiter.suppressedSinceLastLog());
    }

    @Test
    void executeWithReadyFlagResetLogsThrowableAndAlwaysRestoresFlag() {
        final AtomicBoolean readyFlag = new AtomicBoolean(false);
        final List<Throwable> captured = new ArrayList<>();
        final SoraAsyncErrorRateLimiter limiter = new SoraAsyncErrorRateLimiter(
            TimeUnit.SECONDS.toNanos(10),
            System::nanoTime,
            (msg, err) -> captured.add(err)
        );

        SoraAsyncErrorRateLimiter.runAsyncMobSpawnTask(
            "minecraft:the_nether",
            readyFlag,
            limiter,
            () -> {
                throw new AssertionError("simulated fatal mob-spawn error");
            }
        );

        assertTrue(readyFlag.get(), "Ready flag MUST reset to true in finally even when non-VM Error/Exception occurs");
        assertEquals(1, captured.size(), "Non-VM Throwable must be caught and logged instead of silently swallowed by FutureTask");
        assertEquals("simulated fatal mob-spawn error", captured.getFirst().getMessage());
    }

    @Test
    void rethrowsVirtualMachineErrorImmediatelyWithoutSwallowingOrRearmingReadyFlag() {
        final AtomicBoolean readyFlag = new AtomicBoolean(false);
        final List<Throwable> captured = new ArrayList<>();
        final SoraAsyncErrorRateLimiter limiter = new SoraAsyncErrorRateLimiter(
            TimeUnit.SECONDS.toNanos(10),
            System::nanoTime,
            (msg, err) -> captured.add(err)
        );

        final OutOfMemoryError thrown = org.junit.jupiter.api.Assertions.assertThrows(OutOfMemoryError.class, () ->
            SoraAsyncErrorRateLimiter.runAsyncMobSpawnTask(
                "minecraft:overworld",
                readyFlag,
                limiter,
                () -> {
                    throw new OutOfMemoryError("simulated heap exhaustion");
                }
            )
        );

        assertEquals("simulated heap exhaustion", thrown.getMessage());
        assertTrue(captured.isEmpty(), "VirtualMachineError must propagate directly instead of being swallowed by rate limiter");
        assertTrue(!readyFlag.get(), "Ready flag must NOT be re-armed after a fatal VirtualMachineError");
    }
}
