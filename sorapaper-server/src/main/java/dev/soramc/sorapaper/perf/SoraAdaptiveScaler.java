/*
 * SoraPaper — High-Performance Paper 26.2 Fork
 * Copyright (C) 2026 SoraMC / Adminmikun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package dev.soramc.sorapaper.perf;

import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntConsumer;
import java.util.function.LongSupplier;

/**
 * Per-world (or global) adaptive performance scaler driven by mean and p95 MSPT over a 100-tick
 * sliding window.
 *
 * <p>Key design invariants:
 * <ul>
 *   <li><b>Zero heap allocation on the tick hot path:</b> each world maintains a fixed
 *       {@code long[100]} ring buffer and a fixed {@code long[100]} scratch sort buffer.</li>
 *   <li><b>Dual-speed hysteresis:</b> degrades quickly ({@code degradeCooldownSec}, default 10s)
 *       when {@code meanMspt > degradeMspt || p95Mspt > degradeP95Mspt}; recovers slowly
 *       ({@code recoverCooldownSec}, default 45s) only when
 *       {@code meanMspt < recoverMspt && p95Mspt < recoverP95Mspt}. If an overload follows a
 *       recovery step and {@code revertIncreaseIfOverloaded} is enabled, the just-increased stage
 *       reverts immediately on the next check without waiting for the degrade cooldown.</li>
 *   <li><b>Strict degradation priority order (protecting PvP &amp; chunk views first):</b>
 *       <ol>
 *         <li>Stage 1: shrink {@code trackingMultiplier} ({@code 1.0 -> minTrackingMultiplier}),
 *             applied <em>only</em> to low-priority entities ({@code ItemEntity},
 *             {@code ExperienceOrb}, {@code ArmorStand}, {@code Marker}).</li>
 *         <li>Stage 2: shrink {@code simulationDistance} ({@code max -> min}) via callback
 *             (e.g. {@code level.moonrise$getPlayerChunkLoader().setTickDistance(newDist)}).</li>
 *         <li>Stage 3: optional {@code viewDistance} ({@code max -> min}) only when explicitly
 *             enabled and {@code minViewDistance < maxViewDistance}.</li>
 *       </ol>
 *       Recovery proceeds in reverse priority order (view -&gt; simulation -&gt; tracking) so
 *       gameplay simulation restores first once MSPT stabilizes.</li>
 * </ul>
 */
public final class SoraAdaptiveScaler {

    public static final int SAMPLE_WINDOW = 100;
    public static final String GLOBAL_WORLD_KEY = "__global__";

    private static final double NANOS_TO_MS = 1.0e-6;
    private static final long SECONDS_TO_NANOS = 1_000_000_000L;
    private static final double EPSILON = 1.0e-6;

    /**
     * Immutable configuration snapshot for {@link SoraAdaptiveScaler}.
     */
    public record Config(
        boolean enabled,
        int checkIntervalTicks,
        double degradeMspt,
        double degradeP95Mspt,
        double recoverMspt,
        double recoverP95Mspt,
        int degradeCooldownSec,
        int recoverCooldownSec,
        boolean revertIncreaseIfOverloaded,
        boolean usePerWorldMspt,
        boolean trackingScaleEnabled,
        double minTrackingMultiplier,
        double trackingStepDown,
        double trackingStepUp,
        boolean simDistanceEnabled,
        int minSimDistance,
        int maxSimDistance,
        int simStepDown,
        int simStepUp,
        boolean viewDistanceEnabled,
        int minViewDistance,
        int maxViewDistance,
        int viewStepDown,
        int viewStepUp
    ) {
        public Config {
            checkIntervalTicks = Math.max(1, checkIntervalTicks);
            degradeCooldownSec = Math.max(0, degradeCooldownSec);
            recoverCooldownSec = Math.max(0, recoverCooldownSec);
            minTrackingMultiplier = clamp(minTrackingMultiplier, 0.25, 1.0);
            trackingStepDown = Math.max(0.01, trackingStepDown);
            trackingStepUp = Math.max(0.01, trackingStepUp);
            minSimDistance = Math.max(2, minSimDistance);
            maxSimDistance = Math.max(minSimDistance, maxSimDistance);
            simStepDown = Math.max(1, simStepDown);
            simStepUp = Math.max(1, simStepUp);
            minViewDistance = Math.max(2, minViewDistance);
            maxViewDistance = Math.max(minViewDistance, maxViewDistance);
            viewStepDown = Math.max(1, viewStepDown);
            viewStepUp = Math.max(1, viewStepUp);
        }

        /**
         * Returns defaults matching {@code config/sorapaper.yml} (SoraMC 7-thread / 20 GB preset).
         */
        public static Config defaults() {
            return new Config(
                true,
                100,
                38.0,
                48.0,
                28.0,
                36.0,
                10,
                45,
                true,
                true,
                true,
                0.65,
                0.10,
                0.05,
                true,
                3,
                4,
                1,
                1,
                false,
                6,
                7,
                1,
                1
            );
        }
    }

    /**
     * Read-only telemetry snapshot exposed to {@code /sorapaper status} and {@code sorapaper-api}.
     */
    public record ScalerSnapshot(
        double meanMspt,
        double p95Mspt,
        double trackingMultiplier,
        int simulationDistance,
        int viewDistance
    ) {
    }

    private enum LastAction {
        NONE,
        DEGRADED,
        RECOVERED_TRACKING,
        RECOVERED_SIM,
        RECOVERED_VIEW
    }

    private final ConcurrentHashMap<String, WorldScalerState> worldStates = new ConcurrentHashMap<>();
    private final LongSupplier nanoTimeSupplier;
    private volatile Config config;

    public SoraAdaptiveScaler(final Config config) {
        this(config, System::nanoTime);
    }

    public SoraAdaptiveScaler(final Config config, final LongSupplier nanoTimeSupplier) {
        this.config = Objects.requireNonNull(config, "config");
        this.nanoTimeSupplier = Objects.requireNonNull(nanoTimeSupplier, "nanoTimeSupplier");
    }

    public Config getConfig() {
        return this.config;
    }

    /**
     * Applies a reloaded configuration and clamps existing per-world state into any updated bounds.
     */
    public void updateConfig(final Config newConfig) {
        final Config validated = Objects.requireNonNull(newConfig, "newConfig");
        this.config = validated;
        for (final WorldScalerState state : this.worldStates.values()) {
            state.reconcileConfig(validated);
        }
    }

    /**
     * Records one tick duration (in nanoseconds) for {@code worldName} and evaluates scaling when
     * {@code checkIntervalTicks} ticks have elapsed.
     *
     * @param worldName            world identifier (routed to {@link #GLOBAL_WORLD_KEY} when
     *                             {@code usePerWorldMspt} is {@code false})
     * @param tickDurationNanos    measured tick time in nanoseconds
     * @param simDistanceCallback  optional callback invoked when simulation distance changes
     * @param viewDistanceCallback optional callback invoked when view distance changes
     * @return {@code true} if an evaluation ran and mutated at least one scaling parameter
     */
    public boolean recordTick(
        final String worldName,
        final long tickDurationNanos,
        final @Nullable IntConsumer simDistanceCallback,
        final @Nullable IntConsumer viewDistanceCallback
    ) {
        final Config cfg = this.config;
        final String key = cfg.usePerWorldMspt() ? Objects.requireNonNull(worldName, "worldName") : GLOBAL_WORLD_KEY;
        final WorldScalerState state = this.worldStates.computeIfAbsent(key, ignored -> new WorldScalerState(cfg));
        return state.recordAndMaybeEvaluate(tickDurationNanos, cfg, this.nanoTimeSupplier, simDistanceCallback, viewDistanceCallback);
    }

    /**
     * Returns the current low-priority entity tracking range multiplier ({@code 1.0} if disabled or
     * world has not been seen yet).
     */
    public double getTrackingMultiplier(final String worldName) {
        final Config cfg = this.config;
        if (!cfg.enabled() || !cfg.trackingScaleEnabled()) {
            return 1.0;
        }
        final String key = cfg.usePerWorldMspt() ? worldName : GLOBAL_WORLD_KEY;
        final WorldScalerState state = this.worldStates.get(key);
        return state == null ? 1.0 : state.trackingMultiplier;
    }

    /**
     * Returns a read-only telemetry snapshot for a single world.
     */
    public ScalerSnapshot getSnapshot(final String worldName) {
        final Config cfg = this.config;
        final String key = cfg.usePerWorldMspt() ? worldName : GLOBAL_WORLD_KEY;
        final WorldScalerState state = this.worldStates.get(key);
        if (state == null) {
            return new ScalerSnapshot(0.0, 0.0, 1.0, cfg.maxSimDistance(), cfg.maxViewDistance());
        }
        return state.snapshot();
    }

    /**
     * Returns telemetry snapshots for all tracked worlds (for {@code /sorapaper status}).
     */
    public Map<String, ScalerSnapshot> getAllSnapshots() {
        final Map<String, ScalerSnapshot> result = new LinkedHashMap<>();
        for (final Map.Entry<String, WorldScalerState> entry : this.worldStates.entrySet()) {
            result.put(entry.getKey(), entry.getValue().snapshot());
        }
        return Collections.unmodifiableMap(result);
    }

    /**
     * Removes cached state when a world unloads.
     */
    public void removeWorld(final String worldName) {
        if (worldName != null) {
            this.worldStates.remove(worldName);
        }
    }

    /**
     * Per-world zero-allocation ring buffer and hysteresis state machine.
     */
    static final class WorldScalerState {
        private final long[] samplesNs = new long[SAMPLE_WINDOW];
        private final long[] scratchSortedNs = new long[SAMPLE_WINDOW];

        private int writeIndex;
        private int sampleCount;
        private int ticksSinceCheck;

        private volatile double meanMspt;
        private volatile double p95Mspt;
        private volatile double trackingMultiplier = 1.0;
        private volatile int simulationDistance;
        private volatile int viewDistance;

        private boolean hasDegraded;
        private long lastDegradeTimeNs;
        private boolean hasRecovered;
        private long lastRecoverTimeNs;

        private LastAction lastAction = LastAction.NONE;
        private double previousTrackingMultiplier = 1.0;
        private int previousSimDistance;
        private int previousViewDistance;

        WorldScalerState(final Config cfg) {
            this.simulationDistance = cfg.maxSimDistance();
            this.previousSimDistance = cfg.maxSimDistance();
            this.viewDistance = cfg.maxViewDistance();
            this.previousViewDistance = cfg.maxViewDistance();
        }

        synchronized void reconcileConfig(final Config cfg) {
            if (!cfg.enabled()) {
                this.trackingMultiplier = 1.0;
                this.simulationDistance = cfg.maxSimDistance();
                this.viewDistance = cfg.maxViewDistance();
                this.lastAction = LastAction.NONE;
                return;
            }
            if (!cfg.trackingScaleEnabled()) {
                this.trackingMultiplier = 1.0;
            } else {
                this.trackingMultiplier = clamp(this.trackingMultiplier, cfg.minTrackingMultiplier(), 1.0);
            }
            this.simulationDistance = clampInt(this.simulationDistance, cfg.minSimDistance(), cfg.maxSimDistance());
            this.viewDistance = clampInt(this.viewDistance, cfg.minViewDistance(), cfg.maxViewDistance());
        }

        synchronized boolean recordAndMaybeEvaluate(
            final long tickDurationNanos,
            final Config cfg,
            final LongSupplier nanoTimeSupplier,
            final @Nullable IntConsumer simDistanceCallback,
            final @Nullable IntConsumer viewDistanceCallback
        ) {
            final long clampedDuration = Math.max(0L, tickDurationNanos);
            this.samplesNs[this.writeIndex] = clampedDuration;
            this.writeIndex = (this.writeIndex + 1) % SAMPLE_WINDOW;
            if (this.sampleCount < SAMPLE_WINDOW) {
                this.sampleCount++;
            }

            if (!cfg.enabled()) {
                return false;
            }

            this.ticksSinceCheck++;
            if (this.ticksSinceCheck < cfg.checkIntervalTicks()) {
                return false;
            }
            this.ticksSinceCheck = 0;

            computeStatsZeroAlloc();
            return evaluate(cfg, nanoTimeSupplier.getAsLong(), simDistanceCallback, viewDistanceCallback);
        }

        private void computeStatsZeroAlloc() {
            final int count = this.sampleCount;
            if (count == 0) {
                this.meanMspt = 0.0;
                this.p95Mspt = 0.0;
                return;
            }
            long sum = 0L;
            for (int i = 0; i < count; i++) {
                final long sample = this.samplesNs[i];
                sum += sample;
                this.scratchSortedNs[i] = sample;
            }
            Arrays.sort(this.scratchSortedNs, 0, count);
            final int p95Index = Math.min(count - 1, Math.max(0, (int) Math.ceil(0.95 * count) - 1));
            this.meanMspt = ((double) sum / count) * NANOS_TO_MS;
            this.p95Mspt = this.scratchSortedNs[p95Index] * NANOS_TO_MS;
        }

        private boolean evaluate(
            final Config cfg,
            final long nowNs,
            final @Nullable IntConsumer simDistanceCallback,
            final @Nullable IntConsumer viewDistanceCallback
        ) {
            final boolean overloaded = this.meanMspt > cfg.degradeMspt() || this.p95Mspt > cfg.degradeP95Mspt();
            final boolean healthy = this.meanMspt < cfg.recoverMspt() && this.p95Mspt < cfg.recoverP95Mspt();

            if (overloaded) {
                // Fast snap-back if the previous evaluation had just stepped up a parameter.
                if (cfg.revertIncreaseIfOverloaded() && isRecoveryAction(this.lastAction)) {
                    return revertLastRecovery(nowNs, simDistanceCallback, viewDistanceCallback);
                }

                final long degradeCooldownNs = cfg.degradeCooldownSec() * SECONDS_TO_NANOS;
                if (this.hasDegraded && (nowNs - this.lastDegradeTimeNs) < degradeCooldownNs) {
                    return false;
                }

                // Stage 1: lower low-priority tracking multiplier first.
                if (cfg.trackingScaleEnabled() && this.trackingMultiplier > cfg.minTrackingMultiplier() + EPSILON) {
                    this.trackingMultiplier = round4(Math.max(cfg.minTrackingMultiplier(), this.trackingMultiplier - cfg.trackingStepDown()));
                    markDegraded(nowNs);
                    return true;
                }

                // Stage 2: lower simulation distance once tracking multiplier hit its floor.
                if (cfg.simDistanceEnabled() && this.simulationDistance > cfg.minSimDistance()) {
                    final int nextSim = Math.max(cfg.minSimDistance(), this.simulationDistance - cfg.simStepDown());
                    if (nextSim != this.simulationDistance) {
                        this.simulationDistance = nextSim;
                        markDegraded(nowNs);
                        if (simDistanceCallback != null) {
                            simDistanceCallback.accept(nextSim);
                        }
                        return true;
                    }
                }

                // Stage 3: optional view distance shrink only when explicitly enabled & min < max.
                if (cfg.viewDistanceEnabled()
                    && cfg.minViewDistance() < cfg.maxViewDistance()
                    && this.viewDistance > cfg.minViewDistance()) {
                    final int nextView = Math.max(cfg.minViewDistance(), this.viewDistance - cfg.viewStepDown());
                    if (nextView != this.viewDistance) {
                        this.viewDistance = nextView;
                        markDegraded(nowNs);
                        if (viewDistanceCallback != null) {
                            viewDistanceCallback.accept(nextView);
                        }
                        return true;
                    }
                }
                return false;
            }

            if (healthy) {
                final long recoverCooldownNs = cfg.recoverCooldownSec() * SECONDS_TO_NANOS;
                if (this.hasDegraded && (nowNs - this.lastDegradeTimeNs) < recoverCooldownNs) {
                    return false;
                }
                if (this.hasRecovered && (nowNs - this.lastRecoverTimeNs) < recoverCooldownNs) {
                    return false;
                }

                // Reverse recovery order: restore view -> simulation -> tracking.
                if (cfg.viewDistanceEnabled()
                    && cfg.minViewDistance() < cfg.maxViewDistance()
                    && this.viewDistance < cfg.maxViewDistance()) {
                    this.previousViewDistance = this.viewDistance;
                    final int nextView = Math.min(cfg.maxViewDistance(), this.viewDistance + cfg.viewStepUp());
                    if (nextView != this.viewDistance) {
                        this.viewDistance = nextView;
                        markRecovered(nowNs, LastAction.RECOVERED_VIEW);
                        if (viewDistanceCallback != null) {
                            viewDistanceCallback.accept(nextView);
                        }
                        return true;
                    }
                }

                if (cfg.simDistanceEnabled() && this.simulationDistance < cfg.maxSimDistance()) {
                    this.previousSimDistance = this.simulationDistance;
                    final int nextSim = Math.min(cfg.maxSimDistance(), this.simulationDistance + cfg.simStepUp());
                    if (nextSim != this.simulationDistance) {
                        this.simulationDistance = nextSim;
                        markRecovered(nowNs, LastAction.RECOVERED_SIM);
                        if (simDistanceCallback != null) {
                            simDistanceCallback.accept(nextSim);
                        }
                        return true;
                    }
                }

                if (cfg.trackingScaleEnabled() && this.trackingMultiplier < 1.0 - EPSILON) {
                    this.previousTrackingMultiplier = this.trackingMultiplier;
                    this.trackingMultiplier = round4(Math.min(1.0, this.trackingMultiplier + cfg.trackingStepUp()));
                    markRecovered(nowNs, LastAction.RECOVERED_TRACKING);
                    return true;
                }
                return false;
            }

            // Neutral hysteresis deadband: clear pending revert marker once a full check passes
            // without overload.
            if (isRecoveryAction(this.lastAction)) {
                this.lastAction = LastAction.NONE;
            }
            return false;
        }

        private boolean revertLastRecovery(
            final long nowNs,
            final @Nullable IntConsumer simDistanceCallback,
            final @Nullable IntConsumer viewDistanceCallback
        ) {
            final LastAction action = this.lastAction;
            markDegraded(nowNs);
            return switch (action) {
                case RECOVERED_TRACKING -> {
                    this.trackingMultiplier = this.previousTrackingMultiplier;
                    yield true;
                }
                case RECOVERED_SIM -> {
                    this.simulationDistance = this.previousSimDistance;
                    if (simDistanceCallback != null) {
                        simDistanceCallback.accept(this.simulationDistance);
                    }
                    yield true;
                }
                case RECOVERED_VIEW -> {
                    this.viewDistance = this.previousViewDistance;
                    if (viewDistanceCallback != null) {
                        viewDistanceCallback.accept(this.viewDistance);
                    }
                    yield true;
                }
                default -> false;
            };
        }

        private void markDegraded(final long nowNs) {
            this.hasDegraded = true;
            this.lastDegradeTimeNs = nowNs;
            this.lastAction = LastAction.DEGRADED;
        }

        private void markRecovered(final long nowNs, final LastAction action) {
            this.hasRecovered = true;
            this.lastRecoverTimeNs = nowNs;
            this.lastAction = action;
        }

        private static boolean isRecoveryAction(final LastAction action) {
            return action == LastAction.RECOVERED_TRACKING
                || action == LastAction.RECOVERED_SIM
                || action == LastAction.RECOVERED_VIEW;
        }

        ScalerSnapshot snapshot() {
            return new ScalerSnapshot(
                this.meanMspt,
                this.p95Mspt,
                this.trackingMultiplier,
                this.simulationDistance,
                this.viewDistance
            );
        }
    }

    private static double clamp(final double value, final double min, final double max) {
        return Math.max(min, Math.min(max, value));
    }

    private static int clampInt(final int value, final int min, final int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static double round4(final double value) {
        return Math.rint(value * 10_000.0) / 10_000.0;
    }
}
