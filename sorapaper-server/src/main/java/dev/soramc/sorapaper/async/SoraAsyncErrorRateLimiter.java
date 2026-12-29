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
import java.util.concurrent.atomic.AtomicLong;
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
    private final AtomicBoolean hasLogged = new AtomicBoolean(false);
    private final AtomicLong lastLogTimeNs = new AtomicLong(0L);
    private final AtomicLong suppressedCount = new AtomicLong(0L);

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
        final long now = this.nanoTimeSupplier.getAsLong();
        if (this.hasLogged.compareAndSet(false, true)) {
            this.lastLogTimeNs.set(now);
            this.logSink.accept(
                "[SoraPaper] Async mob-spawning state calculation failed for world " + worldLabel
                    + " (keeping previous SpawnState and resetting ready flag).",
                failure
            );
            return;
        }

        final long previous = this.lastLogTimeNs.get();
        if (now - previous >= this.minIntervalNs && this.lastLogTimeNs.compareAndSet(previous, now)) {
            final long suppressed = this.suppressedCount.getAndSet(0L);
            final String suffix = suppressed > 0L
                ? " (" + suppressed + " similar failures suppressed since last log)."
                : ".";
            this.logSink.accept(
                "[SoraPaper] Async mob-spawning state calculation failed for world " + worldLabel + suffix,
                failure
            );
        } else {
            this.suppressedCount.incrementAndGet();
        }
    }

    public long suppressedSinceLastLog() {
        return this.suppressedCount.get();
    }

    /**
     * Runs an async mob-spawning task with explicit {@code Throwable} logging (never silently
     * swallowed by {@code FutureTask}) and guaranteed {@code readyFlag.set(true)} in {@code finally}.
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
        try {
            task.run();
        } catch (Throwable t) {
            limiter.record(worldLabel, t);
        } finally {
            readyFlag.set(true);
        }
    }
}
