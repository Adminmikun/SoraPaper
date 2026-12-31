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

import java.util.Collection;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Bounded deadline-aware {@link Future} waiter for heavy Layer 3 async phases (Async Entity Tracker
 * {@code onTickEnd()} and Parallel World Ticking {@code tickChildren()}).
 *
 * <p>All open-source 26.2 forks (Leaf, SparklyPaper, DivineMC) wait indefinitely via unbounded
 * {@code Future#get()}, allowing a stalled worker or cross-world deadlock to freeze the main server
 * thread until the 60s Watchdog kills the JVM. {@code SoraBoundedTaskWaiter} enforces a single
 * shared deadline across the entire batch of futures so {@code N} stalled worlds never multiply the
 * timeout by {@code N}, logs structured diagnostics, and triggers a Watchdog thread-dump callback.
 */
public final class SoraBoundedTaskWaiter {

    private static final Logger LOGGER = Logger.getLogger("SoraPaper-BoundedWaiter");

    /**
     * Structured diagnostic context passed to timeout/Watchdog callbacks.
     */
    public record TimeoutContext(
        String label,
        long timeoutMs,
        int completedCount,
        int totalCount,
        long elapsedMs
    ) {
    }

    /**
     * Result of awaiting a single {@link Future}.
     */
    public record SingleOutcome<T>(
        boolean completed,
        boolean timedOut,
        boolean interrupted,
        @Nullable T value,
        @Nullable Throwable failure,
        long elapsedMs
    ) {
    }

    /**
     * Result of awaiting a batch of {@link Future}s under one shared deadline.
     */
    public record BatchOutcome(
        boolean timedOut,
        boolean interrupted,
        int completedCount,
        int totalCount,
        long elapsedMs,
        @Nullable Throwable firstFailure
    ) {
        public boolean allCompletedCleanly() {
            return !this.timedOut && !this.interrupted && this.firstFailure == null && this.completedCount == this.totalCount;
        }
    }

    private SoraBoundedTaskWaiter() {
    }

    /**
     * Awaits a single future up to {@code timeoutMs} milliseconds.
     */
    public static <T> SingleOutcome<T> awaitFuture(
        final Future<T> future,
        final long timeoutMs,
        final String taskLabel,
        final @Nullable Consumer<TimeoutContext> onTimeout
    ) {
        final long clampedTimeoutMs = Math.max(1L, timeoutMs);
        final long startNs = System.nanoTime();
        try {
            final T value = future.get(clampedTimeoutMs, TimeUnit.MILLISECONDS);
            return new SingleOutcome<>(true, false, false, value, null, elapsedMs(startNs));
        } catch (final TimeoutException e) {
            final long elapsed = elapsedMs(startNs);
            final TimeoutContext ctx = new TimeoutContext(taskLabel, clampedTimeoutMs, 0, 1, elapsed);
            notifyTimeout(ctx, onTimeout);
            return new SingleOutcome<>(false, true, false, null, e, elapsed);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            return new SingleOutcome<>(false, false, true, null, e, elapsedMs(startNs));
        } catch (final CancellationException e) {
            return new SingleOutcome<>(false, false, false, null, e, elapsedMs(startNs));
        } catch (final ExecutionException e) {
            final Throwable cause = e.getCause() != null ? e.getCause() : e;
            return new SingleOutcome<>(false, false, false, null, cause, elapsedMs(startNs));
        }
    }

    /**
     * Awaits all futures in {@code futures} under a single shared wall-clock deadline of
     * {@code totalTimeoutMs} milliseconds.
     */
    public static BatchOutcome awaitAll(
        final Collection<? extends Future<?>> futures,
        final long totalTimeoutMs,
        final String batchLabel,
        final @Nullable Consumer<TimeoutContext> onTimeout
    ) {
        final int total = futures.size();
        if (total == 0) {
            return new BatchOutcome(false, false, 0, 0, 0L, null);
        }
        final long clampedTimeoutMs = Math.max(1L, totalTimeoutMs);
        final long startNs = System.nanoTime();
        final long deadlineNs = startNs + TimeUnit.MILLISECONDS.toNanos(clampedTimeoutMs);

        int completed = 0;
        Throwable firstFailure = null;
        boolean timedOut = false;
        boolean interrupted = false;

        for (final Future<?> future : futures) {
            if (future == null) {
                completed++;
                continue;
            }
            final long remainingNs = deadlineNs - System.nanoTime();
            if (remainingNs <= 0L) {
                if (future.isDone()) {
                    try {
                        future.get(0L, TimeUnit.NANOSECONDS);
                        completed++;
                    } catch (final TimeoutException e) {
                        timedOut = true;
                        break;
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                        interrupted = true;
                        if (firstFailure == null) {
                            firstFailure = e;
                        }
                        break;
                    } catch (final CancellationException e) {
                        completed++;
                        if (firstFailure == null) {
                            firstFailure = e;
                        }
                    } catch (final ExecutionException e) {
                        completed++;
                        if (firstFailure == null) {
                            firstFailure = e.getCause() != null ? e.getCause() : e;
                        }
                    }
                    continue;
                }
                timedOut = true;
                break;
            }

            try {
                future.get(remainingNs, TimeUnit.NANOSECONDS);
                completed++;
            } catch (final TimeoutException e) {
                timedOut = true;
                break;
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                interrupted = true;
                if (firstFailure == null) {
                    firstFailure = e;
                }
                break;
            } catch (final CancellationException e) {
                completed++;
                if (firstFailure == null) {
                    firstFailure = e;
                }
            } catch (final ExecutionException e) {
                completed++;
                if (firstFailure == null) {
                    firstFailure = e.getCause() != null ? e.getCause() : e;
                }
            }
        }

        final long elapsed = elapsedMs(startNs);
        if (timedOut) {
            notifyTimeout(new TimeoutContext(batchLabel, clampedTimeoutMs, completed, total, elapsed), onTimeout);
        }
        return new BatchOutcome(timedOut, interrupted, completed, total, elapsed, firstFailure);
    }

    /**
     * Zero-allocation array overload for {@code AsyncTracker#onTickEnd()} where worker futures are
     * held in a raw {@code Future<T>[]}.
     */
    public static <T> BatchOutcome awaitArray(
        final Future<T> @Nullable [] futures,
        final long totalTimeoutMs,
        final String batchLabel,
        final @Nullable Consumer<TimeoutContext> onTimeout
    ) {
        if (futures == null || futures.length == 0) {
            return new BatchOutcome(false, false, 0, 0, 0L, null);
        }
        final int total = futures.length;
        final long clampedTimeoutMs = Math.max(1L, totalTimeoutMs);
        final long startNs = System.nanoTime();
        final long deadlineNs = startNs + TimeUnit.MILLISECONDS.toNanos(clampedTimeoutMs);

        int completed = 0;
        Throwable firstFailure = null;
        boolean timedOut = false;
        boolean interrupted = false;

        for (int i = 0; i < total; i++) {
            final Future<T> future = futures[i];
            if (future == null) {
                completed++;
                continue;
            }
            final long remainingNs = deadlineNs - System.nanoTime();
            if (remainingNs <= 0L) {
                if (future.isDone()) {
                    try {
                        future.get(0L, TimeUnit.NANOSECONDS);
                        completed++;
                    } catch (final TimeoutException e) {
                        timedOut = true;
                        break;
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                        interrupted = true;
                        if (firstFailure == null) {
                            firstFailure = e;
                        }
                        break;
                    } catch (final CancellationException e) {
                        completed++;
                        if (firstFailure == null) {
                            firstFailure = e;
                        }
                    } catch (final ExecutionException e) {
                        completed++;
                        if (firstFailure == null) {
                            firstFailure = e.getCause() != null ? e.getCause() : e;
                        }
                    }
                    continue;
                }
                timedOut = true;
                break;
            }

            try {
                future.get(remainingNs, TimeUnit.NANOSECONDS);
                completed++;
            } catch (final TimeoutException e) {
                timedOut = true;
                break;
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                interrupted = true;
                if (firstFailure == null) {
                    firstFailure = e;
                }
                break;
            } catch (final CancellationException e) {
                completed++;
                if (firstFailure == null) {
                    firstFailure = e;
                }
            } catch (final ExecutionException e) {
                completed++;
                if (firstFailure == null) {
                    firstFailure = e.getCause() != null ? e.getCause() : e;
                }
            }
        }

        final long elapsed = elapsedMs(startNs);
        if (timedOut) {
            notifyTimeout(new TimeoutContext(batchLabel, clampedTimeoutMs, completed, total, elapsed), onTimeout);
        }
        return new BatchOutcome(timedOut, interrupted, completed, total, elapsed, firstFailure);
    }

    private static void notifyTimeout(final TimeoutContext ctx, final @Nullable Consumer<TimeoutContext> onTimeout) {
        dev.soramc.sorapaper.perf.SoraDiagnostics.recordBoundedWaitTimeout(ctx.label(), ctx.elapsedMs());
        LOGGER.log(
            Level.SEVERE,
            "Bounded task wait timed out for [{0}] after {1} ms (limit {2} ms): {3}/{4} completed.",
            new Object[]{ctx.label(), ctx.elapsedMs(), ctx.timeoutMs(), ctx.completedCount(), ctx.totalCount()}
        );
        if (onTimeout != null) {
            try {
                onTimeout.accept(ctx);
            } catch (final Throwable callbackError) {
                LOGGER.log(Level.SEVERE, "Timeout callback threw an exception for [" + ctx.label() + "]", callbackError);
            }
        }
    }

    private static long elapsedMs(final long startNs) {
        return TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - startNs));
    }
}
