/*
 * SoraPaper — High-Performance Paper 26.2 Fork
 * Copyright (C) 2026 SoraMC / Adminmikun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package dev.soramc.sorapaper.async;

import org.jspecify.annotations.Nullable;

import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Bounded teardown helpers for dynamic world unloading under Parallel World Ticking.
 */
public final class SoraLevelLifecycleHelper {

    /** Bounded timeout (ms) for dynamic world unload teardown, consistent with server shutdown. */
    public static final long WORLD_UNLOAD_TIMEOUT_MS = 5_000L;

    private SoraLevelLifecycleHelper() {
    }

    /**
     * Awaits any in-flight PWT tick future and terminates {@code executor} within a single bounded
     * wall-clock deadline.
     *
     * <p>If interrupted, restores {@link Thread#interrupt()}, logs via {@code errorLogger}, and
     * forces {@link ExecutorService#shutdownNow()}. If the deadline elapses before termination,
     * logs via {@code errorLogger} and forces {@link ExecutorService#shutdownNow()}.</p>
     *
     * @return {@code true} only when both {@code inFlightFuture} has completed and {@code executor}
     *         has terminated cleanly (safe to drain {@code AsyncTracker#onTickEnd()}); {@code false}
     *         if the worker is still active or teardown was interrupted/timed out.
     */
    public static boolean awaitExecutorTermination(
        final @Nullable Future<?> inFlightFuture,
        final @Nullable ExecutorService executor,
        final long timeoutMs,
        final String worldLabel,
        final Consumer<String> errorLogger
    ) {
        final long boundedTimeoutMs = Math.max(1L, timeoutMs);
        final long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(boundedTimeoutMs);
        boolean futureDone = true;

        if (inFlightFuture != null && !inFlightFuture.isDone()) {
            final long remainingNs = deadlineNs - System.nanoTime();
            if (remainingNs <= 0L) {
                futureDone = false;
            } else {
                try {
                    inFlightFuture.get(remainingNs, TimeUnit.NANOSECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    errorLogger.accept("[SoraPaper] PWT unload interrupted while awaiting in-flight tick for world " + worldLabel + "; forcing shutdownNow().");
                    if (executor != null) {
                        executor.shutdownNow();
                    }
                    return false;
                } catch (TimeoutException e) {
                    futureDone = false;
                } catch (ExecutionException | CancellationException ignored) {
                    // Future has terminated (exceptionally or cancelled); worker is no longer running it.
                }
            }
        }

        if (executor == null) {
            if (!futureDone) {
                errorLogger.accept("[SoraPaper] PWT unload timed out after " + boundedTimeoutMs + "ms awaiting in-flight tick for world " + worldLabel + ".");
            }
            return futureDone;
        }

        executor.shutdown();
        try {
            final long remainingNs = Math.max(0L, deadlineNs - System.nanoTime());
            final boolean terminated = executor.isTerminated() || executor.awaitTermination(remainingNs, TimeUnit.NANOSECONDS);
            if (!terminated) {
                errorLogger.accept("[SoraPaper] PWT unload timed out after " + boundedTimeoutMs + "ms waiting for tickExecutor of world " + worldLabel + "; calling shutdownNow().");
                executor.shutdownNow();
                return false;
            }
            return futureDone && (inFlightFuture == null || inFlightFuture.isDone());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            errorLogger.accept("[SoraPaper] PWT unload interrupted while awaiting tickExecutor termination for world " + worldLabel + "; calling shutdownNow().");
            executor.shutdownNow();
            return false;
        }
    }
}
