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
import java.util.function.Function;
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
 *   <li><b>Safe Moonrise distance clamping:</b> all simulation and view distances are strictly
 *       clamped to {@code [MIN_CHUNK_DISTANCE (2), MAX_CHUNK_DISTANCE (32)]}.</li>
 *   <li><b>Dual-speed hysteresis:</b> degrades quickly ({@code degradeCooldownSec}, default 10s)
 *       when {@code meanMspt > degradeMspt || p95Mspt > degradeP95Mspt}; recovers slowly
 *       ({@code recoverCooldownSec}, default 45s) only when
 *       {@code meanMspt < recoverMspt && p95Mspt < recoverP95Mspt}. If an overload immediately
 *       follows a recovery step and {@code revertIncreaseIfOverloaded} is enabled, the just-increased
 *       stage reverts immediately on the next check without waiting for the degrade cooldown. Any
 *       non-overloaded check (healthy or deadband) clears the pending revert marker.</li>
 *   <li><b>Strict degradation priority order (protecting PvP &amp; chunk views first):</b>
 *       <ol>
 *         <li>Stage 1: shrink {@code trackingMultiplier} ({@code 1.0 -> minTrackingMultiplier}),
 *             applied <em>only</em> to low-priority entities ({@code ItemEntity},
 *             {@code ExperienceOrb}, {@code ArmorStand}, {@code Marker}).</li>
 *         <li>Stage 2: shrink {@code simulationDistance} ({@code max -> min}) via callback.</li>
 *         <li>Stage 3: optional {@code viewDistance} ({@code max -> min}) only when explicitly
 *             enabled and {@code minViewDistance < maxViewDistance}.</li>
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

    private static final double NANOS_TO_MS = 1.0e-6;
    private static final long SECONDS_TO_NANOS = 1_000_000_000L;
    private static final double EPSILON = 1.0e-6;

    /**
     * Immutable global configuration snapshot for {@link SoraAdaptiveScaler}.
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
         * Returns defaults matching {@code config/sorapaper.yml} ({@code max = -1} auto-detects each
         * world's real Paper/{@code server.properties} baseline).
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

        /**
         * Resolves effective bounds against a world's live Paper/{@code server.properties} baseline.
         *
         * <p>Invariants:
         * <ul>
         *   <li>When {@code configuredMax <= 0} ({@link #AUTO_MAX_DISTANCE}), uses the world's real
         *       {@code serverBaseline} as the recovery ceiling so a {@code sim=10} server recovers
         *       all the way back to {@code 10}.</li>
         *   <li>Even when a positive {@code configuredMax} is provided, caps at
         *       {@code Math.min(configuredMax, serverBaseline)} and clamps {@code min <= max} so a
         *       {@code sim=3} server is <b>never</b> raised above its configured baseline.</li>
         * </ul>
         */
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
        for (final Map.Entry<String, WorldScalerState> entry : this.worldStates.entrySet()) {
            final WorldBounds resolved = worldBoundsResolver != null ? worldBoundsResolver.apply(entry.getKey()) : null;
            entry.getValue().reconcileConfig(validated, resolved != null ? resolved : defaults);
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
        final WorldScalerState state = this.worldStates.computeIfAbsent(key, ignored -> new WorldScalerState(bounds));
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
        final WorldScalerState state = this.worldStates.computeIfAbsent(GLOBAL_WORLD_KEY, ignored -> new WorldScalerState(bounds));
        return state.recordAndMaybeEvaluate(tickDurationNanos, cfg, bounds, this.nanoTimeSupplier, simDistanceCallback, viewDistanceCallback);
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
            final WorldBounds fallback = cfg.defaultWorldBounds();
            return new ScalerSnapshot(0.0, 0.0, 1.0, fallback.maxSimDistance(), fallback.maxViewDistance());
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
     * Removes cached state when a world unloads to prevent memory leaks.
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

        WorldScalerState(final WorldBounds bounds) {
            this.simulationDistance = bounds.maxSimDistance();
            this.previousSimDistance = bounds.maxSimDistance();
            this.viewDistance = bounds.maxViewDistance();
            this.previousViewDistance = bounds.maxViewDistance();
        }

        synchronized void reconcileConfig(final Config cfg, final WorldBounds bounds) {
            this.lastAction = LastAction.NONE;
            if (!cfg.enabled() || !bounds.enabled()) {
                this.trackingMultiplier = 1.0;
                this.previousTrackingMultiplier = 1.0;
                this.simulationDistance = bounds.maxSimDistance();
                this.previousSimDistance = this.simulationDistance;
                this.viewDistance = bounds.maxViewDistance();
                this.previousViewDistance = this.viewDistance;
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

            // Clamp active distances into any updated per-world bounds before evaluation.
            this.simulationDistance = clampInt(this.simulationDistance, bounds.minSimDistance(), bounds.maxSimDistance());
            this.previousSimDistance = clampInt(this.previousSimDistance, bounds.minSimDistance(), bounds.maxSimDistance());
            this.viewDistance = clampInt(this.viewDistance, bounds.minViewDistance(), bounds.maxViewDistance());
            this.previousViewDistance = clampInt(this.previousViewDistance, bounds.minViewDistance(), bounds.maxViewDistance());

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
            final WorldBounds bounds,
            final long nowNs,
            final @Nullable IntConsumer simDistanceCallback,
            final @Nullable IntConsumer viewDistanceCallback
        ) {
            final boolean overloaded = this.meanMspt > cfg.degradeMspt() || this.p95Mspt > cfg.degradeP95Mspt();
            final boolean healthy = this.meanMspt < cfg.recoverMspt() && this.p95Mspt < cfg.recoverP95Mspt();

            if (overloaded) {
                // Fast snap-back if the immediately preceding check had just stepped up a parameter.
                if (cfg.revertIncreaseIfOverloaded() && isRecoveryAction(this.lastAction)) {
                    return revertLastRecovery(nowNs, cfg, bounds, simDistanceCallback, viewDistanceCallback);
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
                if (cfg.simDistanceEnabled() && this.simulationDistance > bounds.minSimDistance()) {
                    final int nextSim = Math.max(bounds.minSimDistance(), this.simulationDistance - cfg.simStepDown());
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
                if (bounds.viewDistanceEnabled()
                    && bounds.minViewDistance() < bounds.maxViewDistance()
                    && this.viewDistance > bounds.minViewDistance()) {
                    final int nextView = Math.max(bounds.minViewDistance(), this.viewDistance - cfg.viewStepDown());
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

            // Every non-overloaded check (both healthy and neutral deadband) confirms the previous
            // recovery held cleanly, so clear any pending immediate-revert marker first.
            if (isRecoveryAction(this.lastAction)) {
                this.lastAction = LastAction.NONE;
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
                if (bounds.viewDistanceEnabled()
                    && bounds.minViewDistance() < bounds.maxViewDistance()
                    && this.viewDistance < bounds.maxViewDistance()) {
                    this.previousViewDistance = this.viewDistance;
                    final int nextView = Math.min(bounds.maxViewDistance(), this.viewDistance + cfg.viewStepUp());
                    if (nextView != this.viewDistance) {
                        this.viewDistance = nextView;
                        markRecovered(nowNs, LastAction.RECOVERED_VIEW);
                        if (viewDistanceCallback != null) {
                            viewDistanceCallback.accept(nextView);
                        }
                        return true;
                    }
                }

                if (cfg.simDistanceEnabled() && this.simulationDistance < bounds.maxSimDistance()) {
                    this.previousSimDistance = this.simulationDistance;
                    final int nextSim = Math.min(bounds.maxSimDistance(), this.simulationDistance + cfg.simStepUp());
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

            return false;
        }

        private boolean revertLastRecovery(
            final long nowNs,
            final Config cfg,
            final WorldBounds bounds,
            final @Nullable IntConsumer simDistanceCallback,
            final @Nullable IntConsumer viewDistanceCallback
        ) {
            final LastAction action = this.lastAction;
            markDegraded(nowNs);
            return switch (action) {
                case RECOVERED_TRACKING -> {
                    this.trackingMultiplier = clamp(this.previousTrackingMultiplier, cfg.minTrackingMultiplier(), 1.0);
                    yield true;
                }
                case RECOVERED_SIM -> {
                    this.simulationDistance = clampInt(this.previousSimDistance, bounds.minSimDistance(), bounds.maxSimDistance());
                    if (simDistanceCallback != null) {
                        simDistanceCallback.accept(this.simulationDistance);
                    }
                    yield true;
                }
                case RECOVERED_VIEW -> {
                    this.viewDistance = clampInt(this.previousViewDistance, bounds.minViewDistance(), bounds.maxViewDistance());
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
