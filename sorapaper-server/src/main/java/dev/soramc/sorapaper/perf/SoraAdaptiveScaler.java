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
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.LongSupplier;

/**
 * Per-world (or global) adaptive performance scaler driven by mean, p50, p95, and p99 MSPT over a
 * 100-tick sliding window with an explicit {@link ScalerState} state machine
 * ({@code NORMAL -> DEGRADED -> RECOVERING}) and optional {@code observe-only} telemetry mode.
 *
 * <p>Key design invariants:
 * <ul>
 *   <li><b>Zero heap allocation on the tick hot path:</b> each world maintains a fixed
 *       {@code long[100]} ring buffer and a fixed {@code long[100]} scratch sort buffer.</li>
 *   <li><b>Explicit state machine &amp; observe-only safety:</b> tracks
 *       {@link ScalerState#NORMAL}, {@link ScalerState#DEGRADED}, and {@link ScalerState#RECOVERING}
 *       with human-readable {@code lastAdjustmentReason}. When {@code observeOnly=true}, computes
 *       percentiles, virtual state transitions, and recommended actions without mutating live
 *       tracking, simulation, or view distances.</li>
 *   <li><b>Safe Moonrise distance clamping:</b> all simulation and view distances are strictly
 *       clamped to {@code [MIN_CHUNK_DISTANCE (2), MAX_CHUNK_DISTANCE (32)]} and NEVER exceed a
 *       world's configured Paper/{@code server.properties} baseline.</li>
 *   <li><b>Dual-speed hysteresis:</b> degrades quickly ({@code degradeCooldownSec}, default 10s)
 *       when {@code meanMspt > degradeMspt || p95Mspt > degradeP95Mspt || p99Mspt > degradeP99Mspt};
 *       recovers slowly ({@code recoverCooldownSec}, default 45s) only when
 *       {@code meanMspt < recoverMspt && p95Mspt < recoverP95Mspt && p99Mspt < recoverP99Mspt}.</li>
 *   <li><b>Strict degradation priority order (protecting PvP &amp; chunk views first):</b>
 *       <ol>
 *         <li>Stage 1: shrink {@code trackingMultiplier} ({@code 1.0 -> minTrackingMultiplier}),
 *             applied <em>only</em> to low-priority entities ({@code ItemEntity},
 *             {@code ExperienceOrb}, {@code ArmorStand}, {@code Marker}).</li>
 *         <li>Stage 2: optional {@code simulationDistance} ({@code max -> min}) when explicitly enabled.</li>
 *         <li>Stage 3: optional {@code viewDistance} ({@code max -> min}) when explicitly enabled
 *             and {@code minViewDistance < maxViewDistance}.</li>
 *       </ol>
 *       Recovery proceeds in reverse priority order (view -&gt; simulation -&gt; tracking).</li>
 * </ul>
 */
public final class SoraAdaptiveScaler {

    public static final int SAMPLE_WINDOW = 100;
    public static final int MIN_CHUNK_DISTANCE = 2;
    public static final int MAX_CHUNK_DISTANCE = 32;
    /** Sentinel value meaning auto-detect each world's configured Paper/{@code server.properties} baseline. */
    public static final int AUTO_MAX_DISTANCE = -1;
    public static final String GLOBAL_WORLD_KEY = "__global__";
    public static final double DEFAULT_DEGRADE_P99_MSPT = 65.0;
    public static final double DEFAULT_RECOVER_P99_MSPT = 45.0;

    private static final double NANOS_TO_MS = 1.0e-6;
    private static final long SECONDS_TO_NANOS = 1_000_000_000L;
    private static final double EPSILON = 1.0e-6;

    /**
     * Explicit lifecycle state for each scaled world (or global scaler).
     */
    public enum ScalerState {
        NORMAL,
        DEGRADED,
        RECOVERING
    }

    /**
     * Immutable global configuration snapshot for {@link SoraAdaptiveScaler}.
     */
    public record Config(
        boolean enabled,
        boolean observeOnly,
        int checkIntervalTicks,
        double degradeMspt,
        double degradeP95Mspt,
        double degradeP99Mspt,
        double recoverMspt,
        double recoverP95Mspt,
        double recoverP99Mspt,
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
            degradeP99Mspt = degradeP99Mspt <= 0.0 ? 0.0 : degradeP99Mspt;
            recoverP99Mspt = recoverP99Mspt <= 0.0 ? 0.0 : recoverP99Mspt;
            degradeCooldownSec = Math.max(0, degradeCooldownSec);
            recoverCooldownSec = Math.max(0, recoverCooldownSec);
            minTrackingMultiplier = clamp(minTrackingMultiplier, 0.25, 1.0);
            trackingStepDown = Math.max(0.01, trackingStepDown);
            trackingStepUp = Math.max(0.01, trackingStepUp);
            minSimDistance = clampInt(minSimDistance, MIN_CHUNK_DISTANCE, MAX_CHUNK_DISTANCE);
            maxSimDistance = maxSimDistance <= 0
                ? AUTO_MAX_DISTANCE
                : clampInt(maxSimDistance, minSimDistance, MAX_CHUNK_DISTANCE);
            simStepDown = Math.max(1, simStepDown);
            simStepUp = Math.max(1, simStepUp);
            minViewDistance = clampInt(minViewDistance, MIN_CHUNK_DISTANCE, MAX_CHUNK_DISTANCE);
            maxViewDistance = maxViewDistance <= 0
                ? AUTO_MAX_DISTANCE
                : clampInt(maxViewDistance, minViewDistance, MAX_CHUNK_DISTANCE);
            viewStepDown = Math.max(1, viewStepDown);
            viewStepUp = Math.max(1, viewStepUp);
        }

        /**
         * Backward-compatible V1 constructor (active mode, default p99 thresholds 65ms / 45ms).
         */
        public Config(
            final boolean enabled,
            final int checkIntervalTicks,
            final double degradeMspt,
            final double degradeP95Mspt,
            final double recoverMspt,
            final double recoverP95Mspt,
            final int degradeCooldownSec,
            final int recoverCooldownSec,
            final boolean revertIncreaseIfOverloaded,
            final boolean usePerWorldMspt,
            final boolean trackingScaleEnabled,
            final double minTrackingMultiplier,
            final double trackingStepDown,
            final double trackingStepUp,
            final boolean simDistanceEnabled,
            final int minSimDistance,
            final int maxSimDistance,
            final int simStepDown,
            final int simStepUp,
            final boolean viewDistanceEnabled,
            final int minViewDistance,
            final int maxViewDistance,
            final int viewStepDown,
            final int viewStepUp
        ) {
            this(
                enabled,
                false,
                checkIntervalTicks,
                degradeMspt,
                degradeP95Mspt,
                DEFAULT_DEGRADE_P99_MSPT,
                recoverMspt,
                recoverP95Mspt,
                DEFAULT_RECOVER_P99_MSPT,
                degradeCooldownSec,
                recoverCooldownSec,
                revertIncreaseIfOverloaded,
                usePerWorldMspt,
                trackingScaleEnabled,
                minTrackingMultiplier,
                trackingStepDown,
                trackingStepUp,
                simDistanceEnabled,
                minSimDistance,
                maxSimDistance,
                simStepDown,
                simStepUp,
                viewDistanceEnabled,
                minViewDistance,
                maxViewDistance,
                viewStepDown,
                viewStepUp
            );
        }

        /**
         * Returns active-mode reference defaults (with {@code max = -1} auto-baseline detection).
         * Note: {@code config/sorapaper.yml} ships with {@code observe-only: true} and
         * {@code simulation-distance.enabled: false} for Staging safety.
         */
        public static Config defaults() {
            return new Config(
                true,
                false,
                100,
                38.0,
                48.0,
                DEFAULT_DEGRADE_P99_MSPT,
                28.0,
                36.0,
                DEFAULT_RECOVER_P99_MSPT,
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
                AUTO_MAX_DISTANCE,
                1,
                1,
                false,
                6,
                AUTO_MAX_DISTANCE,
                1,
                1
            );
        }

        public Config withObserveOnly(final boolean nextObserveOnly) {
            return new Config(
                this.enabled, nextObserveOnly, this.checkIntervalTicks,
                this.degradeMspt, this.degradeP95Mspt, this.degradeP99Mspt,
                this.recoverMspt, this.recoverP95Mspt, this.recoverP99Mspt,
                this.degradeCooldownSec, this.recoverCooldownSec,
                this.revertIncreaseIfOverloaded, this.usePerWorldMspt,
                this.trackingScaleEnabled, this.minTrackingMultiplier, this.trackingStepDown, this.trackingStepUp,
                this.simDistanceEnabled, this.minSimDistance, this.maxSimDistance, this.simStepDown, this.simStepUp,
                this.viewDistanceEnabled, this.minViewDistance, this.maxViewDistance, this.viewStepDown, this.viewStepUp
            );
        }

        public Config withP99Thresholds(final double nextDegradeP99, final double nextRecoverP99) {
            return new Config(
                this.enabled, this.observeOnly, this.checkIntervalTicks,
                this.degradeMspt, this.degradeP95Mspt, nextDegradeP99,
                this.recoverMspt, this.recoverP95Mspt, nextRecoverP99,
                this.degradeCooldownSec, this.recoverCooldownSec,
                this.revertIncreaseIfOverloaded, this.usePerWorldMspt,
                this.trackingScaleEnabled, this.minTrackingMultiplier, this.trackingStepDown, this.trackingStepUp,
                this.simDistanceEnabled, this.minSimDistance, this.maxSimDistance, this.simStepDown, this.simStepUp,
                this.viewDistanceEnabled, this.minViewDistance, this.maxViewDistance, this.viewStepDown, this.viewStepUp
            );
        }

        public WorldBounds defaultWorldBounds() {
            final int fallbackSimMax = this.maxSimDistance > 0 ? this.maxSimDistance : Math.max(this.minSimDistance, 10);
            final int fallbackViewMax = this.maxViewDistance > 0 ? this.maxViewDistance : Math.max(this.minViewDistance, 10);
            return new WorldBounds(
                this.enabled,
                this.minSimDistance,
                fallbackSimMax,
                this.viewDistanceEnabled,
                this.minViewDistance,
                fallbackViewMax
            );
        }

        public WorldBounds resolveWorldBounds(final int serverBaselineSim, final int serverBaselineView) {
            return WorldBounds.resolve(
                this.enabled,
                this.minSimDistance,
                this.maxSimDistance,
                serverBaselineSim,
                this.viewDistanceEnabled,
                this.minViewDistance,
                this.maxViewDistance,
                serverBaselineView
            );
        }
    }

    /**
     * Effective per-world bounds clamped safely to {@code [2, 32]} and never exceeding the world's
     * configured Paper/{@code server.properties} baseline.
     */
    public record WorldBounds(
        boolean enabled,
        int minSimDistance,
        int maxSimDistance,
        boolean viewDistanceEnabled,
        int minViewDistance,
        int maxViewDistance
    ) {
        public WorldBounds {
            minSimDistance = clampInt(minSimDistance, MIN_CHUNK_DISTANCE, MAX_CHUNK_DISTANCE);
            maxSimDistance = clampInt(maxSimDistance, minSimDistance, MAX_CHUNK_DISTANCE);
            minViewDistance = clampInt(minViewDistance, MIN_CHUNK_DISTANCE, MAX_CHUNK_DISTANCE);
            maxViewDistance = clampInt(maxViewDistance, minViewDistance, MAX_CHUNK_DISTANCE);
        }

        public static WorldBounds resolve(
            final boolean enabled,
            final int configuredMinSim,
            final int configuredMaxSim,
            final int serverBaselineSim,
            final boolean viewDistanceEnabled,
            final int configuredMinView,
            final int configuredMaxView,
            final int serverBaselineView
        ) {
            final int baseSim = clampInt(serverBaselineSim, MIN_CHUNK_DISTANCE, MAX_CHUNK_DISTANCE);
            final int effMaxSim = configuredMaxSim <= 0
                ? baseSim
                : Math.min(clampInt(configuredMaxSim, MIN_CHUNK_DISTANCE, MAX_CHUNK_DISTANCE), baseSim);
            final int effMinSim = Math.min(clampInt(configuredMinSim, MIN_CHUNK_DISTANCE, MAX_CHUNK_DISTANCE), effMaxSim);

            final int baseView = clampInt(serverBaselineView, MIN_CHUNK_DISTANCE, MAX_CHUNK_DISTANCE);
            final int effMaxView = configuredMaxView <= 0
                ? baseView
                : Math.min(clampInt(configuredMaxView, MIN_CHUNK_DISTANCE, MAX_CHUNK_DISTANCE), baseView);
            final int effMinView = Math.min(clampInt(configuredMinView, MIN_CHUNK_DISTANCE, MAX_CHUNK_DISTANCE), effMaxView);

            return new WorldBounds(enabled, effMinSim, effMaxSim, viewDistanceEnabled, effMinView, effMaxView);
        }
    }

    /**
     * Read-only telemetry snapshot exposed to {@code /sorapaper status}, {@code /sorapaper scaler},
     * and {@code /sorapaper diagnostics}.
     */
    public record ScalerSnapshot(
        ScalerState state,
        boolean observeOnly,
        double meanMspt,
        double p50Mspt,
        double p95Mspt,
        double p99Mspt,
        double trackingMultiplier,
        int simulationDistance,
        int baselineSimDistance,
        int viewDistance,
        int baselineViewDistance,
        long degradeCount,
        long recoverCount,
        long revertCount,
        String lastAdjustmentReason,
        long lastAdjustmentTimeNs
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

    public long currentNanoTime() {
        return this.nanoTimeSupplier.getAsLong();
    }

    /**
     * Applies a reloaded configuration and clamps existing per-world state into updated bounds,
     * clearing pending revert markers so post-reload transitions never snap back out of bounds.
     */
    public void updateConfig(final Config newConfig) {
        updateConfig(newConfig, null);
    }

    /**
     * Applies a reloaded configuration using an optional per-world {@link WorldBounds} resolver
     * (preserving each world's real Paper/{@code server.properties} baseline across reloads).
     */
    public void updateConfig(
        final Config newConfig,
        final @Nullable Function<String, WorldBounds> worldBoundsResolver
    ) {
        final Config validated = Objects.requireNonNull(newConfig, "newConfig");
        this.config = validated;
        final WorldBounds defaults = validated.defaultWorldBounds();
        final long nowNs = this.nanoTimeSupplier.getAsLong();
        for (final Map.Entry<String, WorldScalerState> entry : this.worldStates.entrySet()) {
            final WorldBounds resolved = worldBoundsResolver != null ? worldBoundsResolver.apply(entry.getKey()) : null;
            entry.getValue().reconcileConfig(validated, resolved != null ? resolved : defaults, nowNs);
        }
    }

    /**
     * Records one tick duration (in nanoseconds) for {@code worldName} using global config bounds.
     */
    public boolean recordTick(
        final String worldName,
        final long tickDurationNanos,
        final @Nullable IntConsumer simDistanceCallback,
        final @Nullable IntConsumer viewDistanceCallback
    ) {
        return recordTick(worldName, tickDurationNanos, null, simDistanceCallback, viewDistanceCallback);
    }

    /**
     * Records one tick duration (in nanoseconds) for {@code worldName} with optional per-world
     * {@link WorldBounds} overrides.
     */
    public boolean recordTick(
        final String worldName,
        final long tickDurationNanos,
        final @Nullable WorldBounds worldBounds,
        final @Nullable IntConsumer simDistanceCallback,
        final @Nullable IntConsumer viewDistanceCallback
    ) {
        final Config cfg = this.config;
        final WorldBounds bounds = worldBounds != null ? worldBounds : cfg.defaultWorldBounds();
        final String key = cfg.usePerWorldMspt() ? Objects.requireNonNull(worldName, "worldName") : GLOBAL_WORLD_KEY;
        final WorldScalerState state = this.worldStates.computeIfAbsent(key, ignored -> new WorldScalerState(bounds, cfg.observeOnly()));
        return state.recordAndMaybeEvaluate(tickDurationNanos, cfg, bounds, this.nanoTimeSupplier, simDistanceCallback, viewDistanceCallback);
    }

    /**
     * Records a single global server tick when {@code usePerWorldMspt == false}, ensuring the
     * 100-tick window advances strictly once per server tick rather than once per world.
     */
    public boolean recordGlobalTick(
        final long tickDurationNanos,
        final @Nullable IntConsumer simDistanceCallback,
        final @Nullable IntConsumer viewDistanceCallback
    ) {
        return recordGlobalTick(tickDurationNanos, null, simDistanceCallback, viewDistanceCallback);
    }

    /**
     * Records a single global server tick using explicit {@code globalBounds} resolved from loaded
     * world baselines.
     */
    public boolean recordGlobalTick(
        final long tickDurationNanos,
        final @Nullable WorldBounds globalBounds,
        final @Nullable IntConsumer simDistanceCallback,
        final @Nullable IntConsumer viewDistanceCallback
    ) {
        final Config cfg = this.config;
        final WorldBounds bounds = globalBounds != null ? globalBounds : cfg.defaultWorldBounds();
        final WorldScalerState state = this.worldStates.computeIfAbsent(GLOBAL_WORLD_KEY, ignored -> new WorldScalerState(bounds, cfg.observeOnly()));
        return state.recordAndMaybeEvaluate(tickDurationNanos, cfg, bounds, this.nanoTimeSupplier, simDistanceCallback, viewDistanceCallback);
    }

    /**
     * Returns the current low-priority entity tracking range multiplier ({@code 1.0} if disabled,
     * {@code observeOnly=true}, or world has not been seen yet).
     */
    public double getTrackingMultiplier(final String worldName) {
        final Config cfg = this.config;
        if (!cfg.enabled() || cfg.observeOnly() || !cfg.trackingScaleEnabled()) {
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
            final WorldBounds fallback = cfg.defaultWorldBounds();
            return new ScalerSnapshot(
                ScalerState.NORMAL,
                cfg.observeOnly(),
                0.0, 0.0, 0.0, 0.0,
                1.0,
                fallback.maxSimDistance(),
                fallback.maxSimDistance(),
                fallback.maxViewDistance(),
                fallback.maxViewDistance(),
                0L, 0L, 0L,
                "awaiting sample window",
                0L
            );
        }
        return state.snapshot(cfg.observeOnly());
    }

    /**
     * Returns telemetry snapshots for all tracked worlds (for {@code /sorapaper status|scaler|diagnostics}).
     */
    public Map<String, ScalerSnapshot> getAllSnapshots() {
        final boolean observe = this.config.observeOnly();
        final Map<String, ScalerSnapshot> result = new LinkedHashMap<>();
        for (final Map.Entry<String, WorldScalerState> entry : this.worldStates.entrySet()) {
            result.put(entry.getKey(), entry.getValue().snapshot(observe));
        }
        return Collections.unmodifiableMap(result);
    }

    /**
     * Removes cached state when a world unloads to prevent memory leaks.
     */
    public void removeWorld(final String worldName) {
        if (worldName != null) {
            this.worldStates.remove(worldName);
        }
    }

    /**
     * Per-world zero-allocation ring buffer and explicit hysteresis state machine.
     */
    static final class WorldScalerState {
        private final long[] samplesNs = new long[SAMPLE_WINDOW];
        private final long[] scratchSortedNs = new long[SAMPLE_WINDOW];

        private int writeIndex;
        private int sampleCount;
        private int ticksSinceCheck;

        private volatile ScalerState scalerState = ScalerState.NORMAL;
        private volatile double meanMspt;
        private volatile double p50Mspt;
        private volatile double p95Mspt;
        private volatile double p99Mspt;
        private volatile double trackingMultiplier = 1.0;
        private volatile int simulationDistance;
        private volatile int baselineSimDistance;
        private volatile int viewDistance;
        private volatile int baselineViewDistance;
        private volatile long degradeCount;
        private volatile long recoverCount;
        private volatile long revertCount;
        private volatile String lastAdjustmentReason;
        private volatile long lastAdjustmentTimeNs;

        private boolean hasDegraded;
        private long lastDegradeTimeNs;
        private boolean hasRecovered;
        private long lastRecoverTimeNs;

        private LastAction lastAction = LastAction.NONE;
        private double previousTrackingMultiplier = 1.0;
        private int previousSimDistance;
        private int previousViewDistance;

        WorldScalerState(final WorldBounds bounds, final boolean observeOnly) {
            this.simulationDistance = bounds.maxSimDistance();
            this.baselineSimDistance = bounds.maxSimDistance();
            this.previousSimDistance = bounds.maxSimDistance();
            this.viewDistance = bounds.maxViewDistance();
            this.baselineViewDistance = bounds.maxViewDistance();
            this.previousViewDistance = bounds.maxViewDistance();
            this.lastAdjustmentReason = observeOnly ? "[observe-only] collecting samples" : "collecting samples";
        }

        synchronized void reconcileConfig(final Config cfg, final WorldBounds bounds, final long nowNs) {
            this.lastAction = LastAction.NONE;
            this.baselineSimDistance = bounds.maxSimDistance();
            this.baselineViewDistance = bounds.maxViewDistance();
            if (!cfg.enabled() || !bounds.enabled() || cfg.observeOnly()) {
                this.trackingMultiplier = 1.0;
                this.previousTrackingMultiplier = 1.0;
                this.simulationDistance = bounds.maxSimDistance();
                this.previousSimDistance = this.simulationDistance;
                this.viewDistance = bounds.maxViewDistance();
                this.previousViewDistance = this.viewDistance;
                this.scalerState = ScalerState.NORMAL;
                if (cfg.observeOnly() && cfg.enabled() && bounds.enabled()) {
                    this.lastAdjustmentReason = "[observe-only] baseline active (monitoring only)";
                } else {
                    this.lastAdjustmentReason = "disabled (baseline restored)";
                }
                this.lastAdjustmentTimeNs = nowNs;
                return;
            }
            if (!cfg.trackingScaleEnabled()) {
                this.trackingMultiplier = 1.0;
                this.previousTrackingMultiplier = 1.0;
            } else {
                this.trackingMultiplier = clamp(this.trackingMultiplier, cfg.minTrackingMultiplier(), 1.0);
                this.previousTrackingMultiplier = clamp(this.previousTrackingMultiplier, cfg.minTrackingMultiplier(), 1.0);
            }
            this.simulationDistance = clampInt(this.simulationDistance, bounds.minSimDistance(), bounds.maxSimDistance());
            this.previousSimDistance = clampInt(this.previousSimDistance, bounds.minSimDistance(), bounds.maxSimDistance());
            this.viewDistance = clampInt(this.viewDistance, bounds.minViewDistance(), bounds.maxViewDistance());
            this.previousViewDistance = clampInt(this.previousViewDistance, bounds.minViewDistance(), bounds.maxViewDistance());
            if (isAtBaseline(bounds)) {
                this.scalerState = ScalerState.NORMAL;
            }
        }

        synchronized boolean recordAndMaybeEvaluate(
            final long tickDurationNanos,
            final Config cfg,
            final WorldBounds bounds,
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

            if (!cfg.enabled() || !bounds.enabled()) {
                return false;
            }

            this.baselineSimDistance = bounds.maxSimDistance();
            this.baselineViewDistance = bounds.maxViewDistance();

            if (!cfg.observeOnly()) {
                // Clamp active distances into any updated per-world bounds before evaluation.
                this.simulationDistance = clampInt(this.simulationDistance, bounds.minSimDistance(), bounds.maxSimDistance());
                this.previousSimDistance = clampInt(this.previousSimDistance, bounds.minSimDistance(), bounds.maxSimDistance());
                this.viewDistance = clampInt(this.viewDistance, bounds.minViewDistance(), bounds.maxViewDistance());
                this.previousViewDistance = clampInt(this.previousViewDistance, bounds.minViewDistance(), bounds.maxViewDistance());
            } else {
                this.trackingMultiplier = 1.0;
                this.simulationDistance = bounds.maxSimDistance();
                this.viewDistance = bounds.maxViewDistance();
            }

            this.ticksSinceCheck++;
            if (this.ticksSinceCheck < cfg.checkIntervalTicks()) {
                return false;
            }
            this.ticksSinceCheck = 0;

            computeStatsZeroAlloc();
            return evaluate(cfg, bounds, nanoTimeSupplier.getAsLong(), simDistanceCallback, viewDistanceCallback);
        }

        private void computeStatsZeroAlloc() {
            final int count = this.sampleCount;
            if (count == 0) {
                this.meanMspt = 0.0;
                this.p50Mspt = 0.0;
                this.p95Mspt = 0.0;
                this.p99Mspt = 0.0;
                return;
            }
            long sum = 0L;
            for (int i = 0; i < count; i++) {
                final long sample = this.samplesNs[i];
                sum += sample;
                this.scratchSortedNs[i] = sample;
            }
            Arrays.sort(this.scratchSortedNs, 0, count);
            this.meanMspt = ((double) sum / count) * NANOS_TO_MS;
            this.p50Mspt = this.scratchSortedNs[percentileIndex(count, 0.50)] * NANOS_TO_MS;
            this.p95Mspt = this.scratchSortedNs[percentileIndex(count, 0.95)] * NANOS_TO_MS;
            this.p99Mspt = this.scratchSortedNs[percentileIndex(count, 0.99)] * NANOS_TO_MS;
        }

        private boolean evaluate(
            final Config cfg,
            final WorldBounds bounds,
            final long nowNs,
            final @Nullable IntConsumer simDistanceCallback,
            final @Nullable IntConsumer viewDistanceCallback
        ) {
            final boolean p99Overloaded = cfg.degradeP99Mspt() > 0.0 && this.p99Mspt > cfg.degradeP99Mspt();
            final boolean overloaded = this.meanMspt > cfg.degradeMspt()
                || this.p95Mspt > cfg.degradeP95Mspt()
                || p99Overloaded;

            final boolean p99Healthy = cfg.recoverP99Mspt() <= 0.0 || this.p99Mspt < cfg.recoverP99Mspt();
            final boolean healthy = this.meanMspt < cfg.recoverMspt()
                && this.p95Mspt < cfg.recoverP95Mspt()
                && p99Healthy;

            if (cfg.observeOnly()) {
                evaluateObserveOnly(cfg, bounds, nowNs, overloaded, healthy);
                return false;
            }

            if (overloaded) {
                final String trigger = formatOverloadTrigger(cfg);

                // Fast snap-back if the immediately preceding check had just stepped up a parameter.
                if (cfg.revertIncreaseIfOverloaded() && isRecoveryAction(this.lastAction)) {
                    return revertLastRecovery(nowNs, cfg, bounds, trigger, simDistanceCallback, viewDistanceCallback);
                }

                final long degradeCooldownNs = cfg.degradeCooldownSec() * SECONDS_TO_NANOS;
                if (this.hasDegraded && (nowNs - this.lastDegradeTimeNs) < degradeCooldownNs) {
                    this.scalerState = ScalerState.DEGRADED;
                    return false;
                }

                // Stage 1: lower low-priority tracking multiplier first.
                if (cfg.trackingScaleEnabled() && this.trackingMultiplier > cfg.minTrackingMultiplier() + EPSILON) {
                    final double before = this.trackingMultiplier;
                    final double after = round4(Math.max(cfg.minTrackingMultiplier(), before - cfg.trackingStepDown()));
                    this.trackingMultiplier = after;
                    markDegraded(
                        nowNs,
                        String.format(Locale.ROOT, "degraded tracking %.2fx->%.2fx (%s)", before, after, trigger)
                    );
                    return true;
                }

                // Stage 2: lower simulation distance once tracking multiplier hit its floor.
                if (cfg.simDistanceEnabled() && this.simulationDistance > bounds.minSimDistance()) {
                    final int before = this.simulationDistance;
                    final int nextSim = Math.max(bounds.minSimDistance(), before - cfg.simStepDown());
                    if (nextSim != before) {
                        this.simulationDistance = nextSim;
                        markDegraded(
                            nowNs,
                            String.format(Locale.ROOT, "degraded sim-distance %d->%d (%s)", before, nextSim, trigger)
                        );
                        if (simDistanceCallback != null) {
                            simDistanceCallback.accept(nextSim);
                        }
                        return true;
                    }
                }

                // Stage 3: optional view distance shrink only when explicitly enabled & min < max.
                if (bounds.viewDistanceEnabled()
                    && bounds.minViewDistance() < bounds.maxViewDistance()
                    && this.viewDistance > bounds.minViewDistance()) {
                    final int before = this.viewDistance;
                    final int nextView = Math.max(bounds.minViewDistance(), before - cfg.viewStepDown());
                    if (nextView != before) {
                        this.viewDistance = nextView;
                        markDegraded(
                            nowNs,
                            String.format(Locale.ROOT, "degraded view-distance %d->%d (%s)", before, nextView, trigger)
                        );
                        if (viewDistanceCallback != null) {
                            viewDistanceCallback.accept(nextView);
                        }
                        return true;
                    }
                }

                if (this.scalerState != ScalerState.DEGRADED) {
                    this.scalerState = ScalerState.DEGRADED;
                    this.lastAdjustmentReason = "overloaded at floor (" + trigger + ")";
                    this.lastAdjustmentTimeNs = nowNs;
                }
                return false;
            }

            // Every non-overloaded check (both healthy and neutral deadband) confirms the previous
            // recovery held cleanly, so clear any pending immediate-revert marker first.
            if (isRecoveryAction(this.lastAction)) {
                this.lastAction = LastAction.NONE;
            }

            if (healthy) {
                final String healthySummary = formatHealthySummary();
                final boolean atBaseline = isAtBaseline(bounds);
                if (!atBaseline) {
                    this.scalerState = ScalerState.RECOVERING;
                }

                final long recoverCooldownNs = cfg.recoverCooldownSec() * SECONDS_TO_NANOS;
                if (this.hasDegraded && (nowNs - this.lastDegradeTimeNs) < recoverCooldownNs) {
                    return false;
                }
                if (this.hasRecovered && (nowNs - this.lastRecoverTimeNs) < recoverCooldownNs) {
                    return false;
                }

                // Reverse recovery order: restore view -> simulation -> tracking.
                if (bounds.viewDistanceEnabled()
                    && bounds.minViewDistance() < bounds.maxViewDistance()
                    && this.viewDistance < bounds.maxViewDistance()) {
                    this.previousViewDistance = this.viewDistance;
                    final int before = this.viewDistance;
                    final int nextView = Math.min(bounds.maxViewDistance(), before + cfg.viewStepUp());
                    if (nextView != before) {
                        this.viewDistance = nextView;
                        final boolean restoredNormal = isAtBaseline(bounds);
                        markRecovered(
                            nowNs,
                            LastAction.RECOVERED_VIEW,
                            restoredNormal,
                            String.format(Locale.ROOT, "recovered view-distance %d->%d (%s)", before, nextView, healthySummary)
                        );
                        if (viewDistanceCallback != null) {
                            viewDistanceCallback.accept(nextView);
                        }
                        return true;
                    }
                }

                if (cfg.simDistanceEnabled() && this.simulationDistance < bounds.maxSimDistance()) {
                    this.previousSimDistance = this.simulationDistance;
                    final int before = this.simulationDistance;
                    final int nextSim = Math.min(bounds.maxSimDistance(), before + cfg.simStepUp());
                    if (nextSim != before) {
                        this.simulationDistance = nextSim;
                        final boolean restoredNormal = isAtBaseline(bounds);
                        markRecovered(
                            nowNs,
                            LastAction.RECOVERED_SIM,
                            restoredNormal,
                            String.format(Locale.ROOT, "recovered sim-distance %d->%d (%s)", before, nextSim, healthySummary)
                        );
                        if (simDistanceCallback != null) {
                            simDistanceCallback.accept(nextSim);
                        }
                        return true;
                    }
                }

                if (cfg.trackingScaleEnabled() && this.trackingMultiplier < 1.0 - EPSILON) {
                    this.previousTrackingMultiplier = this.trackingMultiplier;
                    final double before = this.trackingMultiplier;
                    final double after = round4(Math.min(1.0, before + cfg.trackingStepUp()));
                    this.trackingMultiplier = after;
                    final boolean restoredNormal = isAtBaseline(bounds);
                    markRecovered(
                        nowNs,
                        LastAction.RECOVERED_TRACKING,
                        restoredNormal,
                        String.format(Locale.ROOT, "recovered tracking %.2fx->%.2fx (%s)", before, after, healthySummary)
                    );
                    return true;
                }

                if (atBaseline && this.scalerState != ScalerState.NORMAL) {
                    this.scalerState = ScalerState.NORMAL;
                    this.lastAdjustmentReason = "returned to NORMAL (" + healthySummary + ")";
                    this.lastAdjustmentTimeNs = nowNs;
                }
                return false;
            }

            // Neutral deadband: keep NORMAL if at baseline, else hold DEGRADED without flapping.
            this.scalerState = isAtBaseline(bounds) ? ScalerState.NORMAL : ScalerState.DEGRADED;
            return false;
        }

        private void evaluateObserveOnly(
            final Config cfg,
            final WorldBounds bounds,
            final long nowNs,
            final boolean overloaded,
            final boolean healthy
        ) {
            if (overloaded) {
                final long degradeCooldownNs = cfg.degradeCooldownSec() * SECONDS_TO_NANOS;
                if (!this.hasDegraded || (nowNs - this.lastDegradeTimeNs) >= degradeCooldownNs) {
                    final String stageHint = describeFirstEnabledStage(cfg, bounds);
                    this.scalerState = ScalerState.DEGRADED;
                    this.hasDegraded = true;
                    this.lastDegradeTimeNs = nowNs;
                    this.degradeCount++;
                    this.lastAdjustmentReason = "[observe-only] would degrade " + stageHint + " (" + formatOverloadTrigger(cfg) + ")";
                    this.lastAdjustmentTimeNs = nowNs;
                } else {
                    this.scalerState = ScalerState.DEGRADED;
                }
                return;
            }

            if (healthy) {
                if (this.scalerState == ScalerState.DEGRADED || this.scalerState == ScalerState.RECOVERING) {
                    final long recoverCooldownNs = cfg.recoverCooldownSec() * SECONDS_TO_NANOS;
                    if (!this.hasDegraded || (nowNs - this.lastDegradeTimeNs) >= recoverCooldownNs) {
                        this.scalerState = ScalerState.NORMAL;
                        this.hasRecovered = true;
                        this.lastRecoverTimeNs = nowNs;
                        this.recoverCount++;
                        this.lastAdjustmentReason = "[observe-only] would recover to NORMAL (" + formatHealthySummary() + ")";
                        this.lastAdjustmentTimeNs = nowNs;
                    } else if (this.scalerState != ScalerState.RECOVERING) {
                        this.scalerState = ScalerState.RECOVERING;
                        this.lastAdjustmentReason = "[observe-only] healthy; awaiting recover cooldown (" + formatHealthySummary() + ")";
                        this.lastAdjustmentTimeNs = nowNs;
                    }
                } else if (this.lastAdjustmentReason.endsWith("collecting samples")) {
                    this.lastAdjustmentReason = "[observe-only] healthy baseline (" + formatHealthySummary() + ")";
                    this.lastAdjustmentTimeNs = nowNs;
                }
            } else if (this.lastAdjustmentReason.endsWith("collecting samples")) {
                this.lastAdjustmentReason = "[observe-only] deadband (" + formatHealthySummary() + ")";
                this.lastAdjustmentTimeNs = nowNs;
            }
        }

        private String describeFirstEnabledStage(final Config cfg, final WorldBounds bounds) {
            if (cfg.trackingScaleEnabled() && cfg.minTrackingMultiplier() < 1.0 - EPSILON) {
                return "tracking";
            }
            if (cfg.simDistanceEnabled() && bounds.minSimDistance() < bounds.maxSimDistance()) {
                return "sim-distance";
            }
            if (bounds.viewDistanceEnabled() && bounds.minViewDistance() < bounds.maxViewDistance()) {
                return "view-distance";
            }
            return "none (all scaling stages disabled)";
        }

        private boolean revertLastRecovery(
            final long nowNs,
            final Config cfg,
            final WorldBounds bounds,
            final String trigger,
            final @Nullable IntConsumer simDistanceCallback,
            final @Nullable IntConsumer viewDistanceCallback
        ) {
            final LastAction action = this.lastAction;
            return switch (action) {
                case RECOVERED_TRACKING -> {
                    final double before = this.trackingMultiplier;
                    final double restored = clamp(this.previousTrackingMultiplier, cfg.minTrackingMultiplier(), 1.0);
                    this.trackingMultiplier = restored;
                    this.revertCount++;
                    markDegraded(
                        nowNs,
                        String.format(Locale.ROOT, "reverted tracking %.2fx->%.2fx (%s)", before, restored, trigger)
                    );
                    yield true;
                }
                case RECOVERED_SIM -> {
                    final int before = this.simulationDistance;
                    final int restored = clampInt(this.previousSimDistance, bounds.minSimDistance(), bounds.maxSimDistance());
                    this.simulationDistance = restored;
                    this.revertCount++;
                    markDegraded(
                        nowNs,
                        String.format(Locale.ROOT, "reverted sim-distance %d->%d (%s)", before, restored, trigger)
                    );
                    if (simDistanceCallback != null) {
                        simDistanceCallback.accept(this.simulationDistance);
                    }
                    yield true;
                }
                case RECOVERED_VIEW -> {
                    final int before = this.viewDistance;
                    final int restored = clampInt(this.previousViewDistance, bounds.minViewDistance(), bounds.maxViewDistance());
                    this.viewDistance = restored;
                    this.revertCount++;
                    markDegraded(
                        nowNs,
                        String.format(Locale.ROOT, "reverted view-distance %d->%d (%s)", before, restored, trigger)
                    );
                    if (viewDistanceCallback != null) {
                        viewDistanceCallback.accept(this.viewDistance);
                    }
                    yield true;
                }
                default -> false;
            };
        }

        private boolean isAtBaseline(final WorldBounds bounds) {
            return this.trackingMultiplier >= 1.0 - EPSILON
                && this.simulationDistance >= bounds.maxSimDistance()
                && this.viewDistance >= bounds.maxViewDistance();
        }

        private String formatOverloadTrigger(final Config cfg) {
            final StringBuilder sb = new StringBuilder();
            if (this.meanMspt > cfg.degradeMspt()) {
                sb.append(String.format(Locale.ROOT, "mean=%.1f>%.1fms", this.meanMspt, cfg.degradeMspt()));
            }
            if (this.p95Mspt > cfg.degradeP95Mspt()) {
                if (!sb.isEmpty()) sb.append(", ");
                sb.append(String.format(Locale.ROOT, "p95=%.1f>%.1fms", this.p95Mspt, cfg.degradeP95Mspt()));
            }
            if (cfg.degradeP99Mspt() > 0.0 && this.p99Mspt > cfg.degradeP99Mspt()) {
                if (!sb.isEmpty()) sb.append(", ");
                sb.append(String.format(Locale.ROOT, "p99=%.1f>%.1fms", this.p99Mspt, cfg.degradeP99Mspt()));
            }
            return sb.isEmpty() ? formatHealthySummary() : sb.toString();
        }

        private String formatHealthySummary() {
            return String.format(
                Locale.ROOT,
                "mean=%.1f p50=%.1f p95=%.1f p99=%.1fms",
                this.meanMspt, this.p50Mspt, this.p95Mspt, this.p99Mspt
            );
        }

        private void markDegraded(final long nowNs, final String reason) {
            this.hasDegraded = true;
            this.lastDegradeTimeNs = nowNs;
            this.lastAction = LastAction.DEGRADED;
            this.scalerState = ScalerState.DEGRADED;
            this.degradeCount++;
            this.lastAdjustmentReason = reason;
            this.lastAdjustmentTimeNs = nowNs;
        }

        private void markRecovered(
            final long nowNs,
            final LastAction action,
            final boolean restoredNormal,
            final String reason
        ) {
            this.hasRecovered = true;
            this.lastRecoverTimeNs = nowNs;
            this.lastAction = action;
            this.scalerState = restoredNormal ? ScalerState.NORMAL : ScalerState.RECOVERING;
            this.recoverCount++;
            this.lastAdjustmentReason = reason;
            this.lastAdjustmentTimeNs = nowNs;
        }

        private static boolean isRecoveryAction(final LastAction action) {
            return action == LastAction.RECOVERED_TRACKING
                || action == LastAction.RECOVERED_SIM
                || action == LastAction.RECOVERED_VIEW;
        }

        ScalerSnapshot snapshot(final boolean observeOnly) {
            return new ScalerSnapshot(
                this.scalerState,
                observeOnly,
                this.meanMspt,
                this.p50Mspt,
                this.p95Mspt,
                this.p99Mspt,
                this.trackingMultiplier,
                this.simulationDistance,
                this.baselineSimDistance,
                this.viewDistance,
                this.baselineViewDistance,
                this.degradeCount,
                this.recoverCount,
                this.revertCount,
                this.lastAdjustmentReason,
                this.lastAdjustmentTimeNs
            );
        }
    }

    public static int percentileIndex(final int count, final double percentile) {
        return Math.min(count - 1, Math.max(0, (int) Math.ceil(percentile * count) - 1));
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
