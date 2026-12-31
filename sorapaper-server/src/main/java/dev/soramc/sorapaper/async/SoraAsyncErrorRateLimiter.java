/*
 * SoraPaper — High-Performance Paper 26.2 Fork
 * Copyright (C) 2026 SoraMC / Adminmikun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package dev.soramc.sorapaper.async;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;

/**
 * Lightweight rate-limited exception logger for recurring async background tasks (such as
 * {@code ServerChunkCache}'s async mob-spawning counter), preventing both silent {@code FutureTask}
 * exception swallowing and 20-lines/sec console spam.
 */
public final class SoraAsyncErrorRateLimiter {

    private static final Logger LOGGER = LoggerFactory.getLogger("SoraPaper");
    private static final long DEFAULT_INTERVAL_NS = TimeUnit.SECONDS.toNanos(10L);

    private static final SoraAsyncErrorRateLimiter MOB_SPAWN_LIMITER = new SoraAsyncErrorRateLimiter(
        DEFAULT_INTERVAL_NS,
        System::nanoTime,
        LOGGER::error
    );

    private final long minIntervalNs;
    private final LongSupplier nanoTimeSupplier;
    private final BiConsumer<String, Throwable> logSink;
    private boolean hasLogged;
    private long lastLogTimeNs;
    private long suppressedCount;
    private final java.util.concurrent.atomic.AtomicLong totalErrorCount = new java.util.concurrent.atomic.AtomicLong();

    public SoraAsyncErrorRateLimiter(
        final long minIntervalNs,
        final LongSupplier nanoTimeSupplier,
        final BiConsumer<String, Throwable> logSink
    ) {
        this.minIntervalNs = Math.max(0L, minIntervalNs);
        this.nanoTimeSupplier = Objects.requireNonNull(nanoTimeSupplier, "nanoTimeSupplier");
        this.logSink = Objects.requireNonNull(logSink, "logSink");
    }

    /**
     * Records an async failure, logging immediately on the first occurrence and at most once per
     * {@code minIntervalNs} thereafter while reporting how many failures were suppressed in between.
     */
    public void record(final String worldLabel, final Throwable failure) {
        this.totalErrorCount.incrementAndGet();
        final String messageToLog;
        synchronized (this) {
            final long now = this.nanoTimeSupplier.getAsLong();
            if (!this.hasLogged) {
                this.hasLogged = true;
                this.lastLogTimeNs = now;
                this.suppressedCount = 0L;
                messageToLog = "[SoraPaper] Async mob-spawning state calculation failed for world " + worldLabel
                    + " (keeping previous SpawnState and resetting ready flag).";
            } else if (now - this.lastLogTimeNs >= this.minIntervalNs) {
                this.lastLogTimeNs = now;
                final long suppressed = this.suppressedCount;
                this.suppressedCount = 0L;
                final String suffix = suppressed > 0L
                    ? " (" + suppressed + " similar failures suppressed since last log)."
                    : ".";
                messageToLog = "[SoraPaper] Async mob-spawning state calculation failed for world " + worldLabel + suffix;
            } else {
                this.suppressedCount++;
                return;
            }
        }
        this.logSink.accept(messageToLog, failure);
    }

    public synchronized long suppressedSinceLastLog() {
        return this.suppressedCount;
    }

    public long totalErrorCount() {
        return this.totalErrorCount.get();
    }

    public static long getMobSpawnErrorCount() {
        return MOB_SPAWN_LIMITER.totalErrorCount();
    }

    /**
     * Runs an async mob-spawning task with explicit {@code Throwable} logging (never silently
     * swallowed by {@code FutureTask}) and guaranteed {@code readyFlag.set(true)} in {@code finally}
     * for non-fatal failures. Fatal {@link VirtualMachineError}s (such as {@link OutOfMemoryError}
     * or {@link StackOverflowError}) are immediately re-thrown without re-arming {@code readyFlag}.
     */
    public static void runAsyncMobSpawnTask(
        final String worldLabel,
        final AtomicBoolean readyFlag,
        final Runnable task
    ) {
        runAsyncMobSpawnTask(worldLabel, readyFlag, MOB_SPAWN_LIMITER, task);
    }

    public static void runAsyncMobSpawnTask(
        final String worldLabel,
        final AtomicBoolean readyFlag,
        final SoraAsyncErrorRateLimiter limiter,
        final Runnable task
    ) {
        boolean fatalVmError = false;
        try {
            task.run();
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError err) {
                fatalVmError = true;
                throw err;
            }
            limiter.record(worldLabel, t);
        } finally {
            if (!fatalVmError) {
                readyFlag.set(true);
            }
        }
    }
}
