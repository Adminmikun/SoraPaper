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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SoraLevelLifecycleHelperTest {

    @Test
    void awaitExecutorTerminationReturnsTrueWhenFutureAndExecutorFinishCleanly() {
        final ExecutorService exec = Executors.newSingleThreadExecutor();
        final Future<String> fut = exec.submit(() -> "done");
        final List<String> errors = new ArrayList<>();

        final boolean finished = SoraLevelLifecycleHelper.awaitExecutorTermination(
            fut, exec, 2_000L, "minecraft:overworld", errors::add
        );

        assertTrue(finished, "Completed future & executor must return true so asyncTracker.onTickEnd() can run");
        assertTrue(exec.isTerminated(), "Executor must be terminated after clean unload");
        assertTrue(errors.isEmpty(), "Clean teardown must not log errors");
    }

    @Test
    void awaitExecutorTerminationForcesShutdownNowAndReturnsFalseOnStalledWorker() throws Exception {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final ExecutorService exec = Executors.newSingleThreadExecutor();
        final Future<?> stalled = exec.submit(() -> {
            started.countDown();
            // Intentionally ignore interrupts until released so awaitTermination times out
            while (release.getCount() > 0) {
                try {
                    release.await(50, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ignored) {
                    // Simulate uninterruptible slow work during timeout window
                }
            }
        });
        assertTrue(started.await(2, TimeUnit.SECONDS));

        final List<String> errors = new ArrayList<>();
        try {
            final boolean finished = SoraLevelLifecycleHelper.awaitExecutorTermination(
                stalled, exec, 80L, "minecraft:stalled_world", errors::add
            );
            assertFalse(finished, "Timed-out PWT teardown must return false so asyncTracker.onTickEnd() is skipped");
            assertTrue(exec.isShutdown(), "Timed-out teardown must call shutdownNow()");
            assertFalse(errors.isEmpty(), "Timed-out teardown must log an error");
        } finally {
            release.countDown();
            exec.shutdownNow();
            exec.awaitTermination(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void awaitExecutorTerminationRestoresInterruptFlagAndCallsShutdownNow() throws Exception {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final ExecutorService exec = Executors.newSingleThreadExecutor();
        final Future<?> running = exec.submit(() -> {
            started.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                // exits cleanly on shutdownNow
            }
        });
        assertTrue(started.await(2, TimeUnit.SECONDS));

        final AtomicBoolean finished = new AtomicBoolean(true);
        final AtomicBoolean interruptPreserved = new AtomicBoolean(false);
        final List<String> errors = new ArrayList<>();

        final Thread caller = new Thread(() -> {
            Thread.currentThread().interrupt();
            finished.set(SoraLevelLifecycleHelper.awaitExecutorTermination(
                running, exec, 2_000L, "minecraft:interrupted_world", errors::add
            ));
            interruptPreserved.set(Thread.currentThread().isInterrupted());
            Thread.interrupted(); // clear before thread exit
        });
        caller.start();
        caller.join(5_000L);

        release.countDown();
        exec.awaitTermination(2, TimeUnit.SECONDS);

        assertFalse(finished.get(), "Interrupted teardown must return false");
        assertTrue(interruptPreserved.get(), "Interrupted teardown must restore Thread.currentThread().interrupt()");
        assertTrue(exec.isShutdown(), "Interrupted teardown must call shutdownNow()");
        assertFalse(errors.isEmpty(), "Interrupted teardown must log an error");
    }

    @Test
    void awaitExecutorTerminationHandlesNullInputsSafely() {
        final List<String> errors = new ArrayList<>();
        assertTrue(SoraLevelLifecycleHelper.awaitExecutorTermination(null, null, 500L, "minecraft:empty", errors::add));
        assertTrue(SoraLevelLifecycleHelper.awaitExecutorTermination(
            CompletableFuture.completedFuture("ok"), null, 500L, "minecraft:only_future", errors::add
        ));
        assertTrue(errors.isEmpty());
    }

    @Test
    void awaitExecutorTerminationHandlesFailedAndCancelledFuturesCleanly() throws Exception {
        final ExecutorService exec = Executors.newSingleThreadExecutor();
        final Future<?> failedFuture = exec.submit(() -> {
            throw new IllegalStateException("simulated world tick failure");
        });
        final List<String> errors = new ArrayList<>();

        final boolean finished = SoraLevelLifecycleHelper.awaitExecutorTermination(
            failedFuture, exec, 2_000L, "minecraft:failed_world", errors::add
        );

        assertTrue(finished, "An exceptionally completed future with terminated executor has no active worker");
        assertTrue(exec.isTerminated(), "Executor must still shut down cleanly after future exception");
        assertTrue(errors.isEmpty(), "Completed failed future teardown within deadline must not emit timeout error");

        // Real future.cancel(true) case: cancelled future + clean executor shutdown must return true with 0 errors
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch block = new CountDownLatch(1);
        final ExecutorService cancelExec = Executors.newSingleThreadExecutor();
        final Future<?> cancelledFuture = cancelExec.submit(() -> {
            started.countDown();
            try {
                block.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                // Exits cleanly when cancelled via cancel(true)
            }
        });
        assertTrue(started.await(2, TimeUnit.SECONDS));
        assertTrue(cancelledFuture.cancel(true), "Future cancellation should succeed");

        final boolean cancelFinished = SoraLevelLifecycleHelper.awaitExecutorTermination(
            cancelledFuture, cancelExec, 2_000L, "minecraft:cancelled_world", errors::add
        );

        assertTrue(cancelFinished, "A cancelled future whose executor terminates cleanly must return true");
        assertTrue(cancelExec.isTerminated(), "Executor must be terminated after cancelled future teardown");
        assertTrue(errors.isEmpty(), "Cleanly cancelled future teardown within deadline must not emit timeout error");
    }
}
