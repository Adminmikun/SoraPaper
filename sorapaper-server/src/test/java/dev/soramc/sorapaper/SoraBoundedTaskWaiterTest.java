/*
 * SoraPaper — High-Performance Paper 26.2 Fork
 * Copyright (C) 2026 SoraMC / Adminmikun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package dev.soramc.sorapaper;

import dev.soramc.sorapaper.async.SoraBoundedTaskWaiter;
import dev.soramc.sorapaper.async.SoraBoundedTaskWaiter.BatchOutcome;
import dev.soramc.sorapaper.async.SoraBoundedTaskWaiter.SingleOutcome;
import dev.soramc.sorapaper.async.SoraBoundedTaskWaiter.TimeoutContext;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SoraBoundedTaskWaiterTest {

    @Test
    void completesCleanlyWhenAllFuturesFinishWithinDeadline() {
        final Future<String> f1 = CompletableFuture.completedFuture("overworld");
        final Future<String> f2 = CompletableFuture.completedFuture("nether");
        final AtomicReference<TimeoutContext> timeoutSeen = new AtomicReference<>();

        final SingleOutcome<String> single = SoraBoundedTaskWaiter.awaitFuture(f1, 200L, "single-test", timeoutSeen::set);
        assertTrue(single.completed());
        assertFalse(single.timedOut());
        assertEquals("overworld", single.value());
        assertNull(timeoutSeen.get());

        final BatchOutcome batch = SoraBoundedTaskWaiter.awaitAll(List.of(f1, f2), 200L, "pwt-batch", timeoutSeen::set);
        assertTrue(batch.allCompletedCleanly());
        assertEquals(2, batch.completedCount());
        assertEquals(2, batch.totalCount());
        assertNull(timeoutSeen.get());
    }

    @Test
    void enforcesSharedDeadlineAcrossMultipleHungFuturesAndInvokesCallback() {
        final CountDownLatch release = new CountDownLatch(1);
        final ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            final Future<?> done = CompletableFuture.completedFuture("ok");
            final Future<?> hung1 = pool.submit(() -> {
                try {
                    release.await();
                } catch (final InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });
            final Future<?> hung2 = pool.submit(() -> {
                try {
                    release.await();
                } catch (final InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            });

            final AtomicReference<TimeoutContext> captured = new AtomicReference<>();
            final long startNs = System.nanoTime();
            final BatchOutcome outcome = SoraBoundedTaskWaiter.awaitAll(
                List.of(done, hung1, hung2),
                80L,
                "pwt-hung-test",
                captured::set
            );
            final long wallMs = (System.nanoTime() - startNs) / 1_000_000L;

            assertTrue(outcome.timedOut());
            assertFalse(outcome.allCompletedCleanly());
            assertEquals(1, outcome.completedCount());
            assertEquals(3, outcome.totalCount());
            // Shared deadline must prevent 2 hung tasks from taking 2x timeout (keep generous upper margin for CI jitter).
            assertTrue(wallMs < 500L, "Expected bounded shared deadline, took " + wallMs + "ms");

            final TimeoutContext ctx = captured.get();
            assertNotNull(ctx);
            assertEquals("pwt-hung-test", ctx.label());
            assertEquals(80L, ctx.timeoutMs());
            assertEquals(1, ctx.completedCount());
            assertEquals(3, ctx.totalCount());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void capturesExecutionFailureAndHandlesArrayOverload() {
        final CompletableFuture<String> failed = new CompletableFuture<>();
        failed.completeExceptionally(new IllegalStateException("boom"));
        @SuppressWarnings({"unchecked", "rawtypes"})
        final Future<String>[] array = new Future[]{
            CompletableFuture.completedFuture("ok"),
            failed
        };

        final BatchOutcome outcome = SoraBoundedTaskWaiter.awaitArray(array, 200L, "tracker-array", null);
        assertFalse(outcome.timedOut());
        assertFalse(outcome.allCompletedCleanly());
        assertEquals(2, outcome.completedCount());
        assertInstanceOf(IllegalStateException.class, outcome.firstFailure());
        assertEquals("boom", outcome.firstFailure().getMessage());
    }

    @Test
    void restoresInterruptFlagWhenInterruptedDuringWait() {
        final CompletableFuture<String> neverCompletes = new CompletableFuture<>();
        Thread.currentThread().interrupt();
        try {
            final SingleOutcome<String> outcome = SoraBoundedTaskWaiter.awaitFuture(neverCompletes, 200L, "interrupt-test", null);
            assertTrue(outcome.interrupted());
            assertFalse(outcome.completed());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            // Clear interrupt status so subsequent JUnit tests on this thread are unaffected.
            Thread.interrupted();
        }
    }

    @Test
    void catchesCancellationExceptionInSingleAllAndArrayOverloads() {
        final CompletableFuture<String> cancelled = new CompletableFuture<>();
        cancelled.cancel(false);

        final SingleOutcome<String> single = SoraBoundedTaskWaiter.awaitFuture(cancelled, 200L, "cancel-single", null);
        assertFalse(single.completed());
        assertFalse(single.timedOut());
        assertInstanceOf(java.util.concurrent.CancellationException.class, single.failure());

        final BatchOutcome all = SoraBoundedTaskWaiter.awaitAll(
            List.of(CompletableFuture.completedFuture("ok"), cancelled),
            200L,
            "cancel-all",
            null
        );
        assertFalse(all.timedOut());
        assertFalse(all.allCompletedCleanly());
        assertEquals(2, all.completedCount());
        assertInstanceOf(java.util.concurrent.CancellationException.class, all.firstFailure());

        @SuppressWarnings({"unchecked", "rawtypes"})
        final Future<String>[] array = new Future[]{cancelled, CompletableFuture.completedFuture("ok")};
        final BatchOutcome arr = SoraBoundedTaskWaiter.awaitArray(array, 200L, "cancel-array", null);
        assertFalse(arr.timedOut());
        assertEquals(2, arr.completedCount());
        assertInstanceOf(java.util.concurrent.CancellationException.class, arr.firstFailure());
    }
}
