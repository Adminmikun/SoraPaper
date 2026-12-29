/*
 * SoraPaper — High-Performance Paper 26.2 Fork
 * Copyright (C) 2026 SoraMC / Adminmikun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package dev.soramc.sorapaper.perf;

import dev.soramc.sorapaper.command.SoraPaperCommand;
import dev.soramc.sorapaper.config.SoraRuntimeConfig;
import dev.soramc.sorapaper.config.SoraWorldConfig;
import dev.soramc.sorapaper.network.BedrockDetector;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Runtime coordinator bridging {@link SoraRuntimeConfig}, {@link SoraAdaptiveScaler},
 * {@link ParticleThrottleBucket.Config}, {@link BedrockDetector}, and {@link SoraPaperCommand}.
 */
public final class SoraAdaptiveScalerManager {

    private record BaselineDistances(int simDistance, int viewDistance) {
    }

    private static final ConcurrentHashMap<String, BaselineDistances> worldBaselines = new ConcurrentHashMap<>();
    private static volatile SoraAdaptiveScaler scaler = new SoraAdaptiveScaler(buildScalerConfig(SoraRuntimeConfig.get()));
    private static volatile ParticleThrottleBucket.Config particleConfig = buildParticleConfig(SoraRuntimeConfig.get());

    private SoraAdaptiveScalerManager() {
    }

    public static SoraAdaptiveScaler scaler() {
        return scaler;
    }

    public static ParticleThrottleBucket.Config particleConfig() {
        return particleConfig;
    }

    public static void reloadFromConfig(final SoraRuntimeConfig.Snapshot snapshot) {
        BedrockDetector.configure(snapshot.bedrockUuidPrefix());
        particleConfig = buildParticleConfig(snapshot);
        final SoraAdaptiveScaler.Config newScalerCfg = buildScalerConfig(snapshot);
        final SoraAdaptiveScaler current = scaler;
        if (current == null) {
            scaler = new SoraAdaptiveScaler(newScalerCfg);
        } else {
            current.updateConfig(newScalerCfg, worldName -> {
                if (SoraAdaptiveScaler.GLOBAL_WORLD_KEY.equals(worldName)) {
                    return resolveGlobalBoundsFromCachedBaselines(snapshot);
                }
                final BaselineDistances baseline = worldBaselines.get(worldName);
                if (baseline == null) {
                    return newScalerCfg.defaultWorldBounds();
                }
                final SoraWorldConfig.WorldSnapshot worldCfg = SoraWorldConfig.forWorld(worldName).get();
                return buildWorldBounds(worldCfg, baseline);
            });
        }
    }

    /**
     * Evicts per-world scaler state and cached baseline distances when a world is unloaded.
     */
    public static void removeWorld(final String worldName) {
        if (worldName != null) {
            worldBaselines.remove(worldName);
        }
        scaler.removeWorld(worldName);
    }

    /**
     * Registers live telemetry providers on {@link SoraPaperCommand} during server initialization.
     */
    public static void registerCommandProviders() {
        SoraPaperCommand.setAdaptiveScalerProvider(() -> {
            final Map<String, SoraAdaptiveScaler.ScalerSnapshot> snapshots = scaler.getAllSnapshots();
            if (snapshots.isEmpty()) {
                return Map.of();
            }
            final Map<String, SoraPaperCommand.AdaptiveScalerView> views = new LinkedHashMap<>(snapshots.size());
            for (final Map.Entry<String, SoraAdaptiveScaler.ScalerSnapshot> entry : snapshots.entrySet()) {
                final SoraAdaptiveScaler.ScalerSnapshot s = entry.getValue();
                views.put(entry.getKey(), new SoraPaperCommand.AdaptiveScalerView(
                    s.meanMspt(),
                    s.p95Mspt(),
                    s.trackingMultiplier(),
                    s.simulationDistance(),
                    s.viewDistance()
                ));
            }
            return views;
        });
        SoraPaperCommand.setWorldTickDataProvider((level, now, nsPerTick) -> new SoraPaperCommand.WorldTickDataView(
            level.sorapaper$generateTickReport5s(now, nsPerTick),
            level.sorapaper$generateTickReport10s(now, nsPerTick),
            level.sorapaper$generateTickReport1m(now, nsPerTick)
        ));
    }

    private static BaselineDistances captureBaseline(final ServerLevel level, final String worldName) {
        return worldBaselines.computeIfAbsent(worldName, ignored -> {
            final var chunkLoader = level.moonrise$getPlayerChunkLoader();
            final int simDist = chunkLoader.getAPITickDistance();
            final int viewDist = chunkLoader.getAPIViewDistance();
            return new BaselineDistances(simDist, viewDist);
        });
    }

    /**
     * Feeds a completed per-world tick into {@link SoraAdaptiveScaler} when
     * {@code use-per-world-mspt: true}. When {@code use-per-world-mspt: false}, this is a no-op
     * because {@link #recordGlobalTick(MinecraftServer, long)} feeds the global server tick once
     * per tick.
     */
    public static void recordWorldTick(final ServerLevel level, final long tickDurationNanos) {
        final SoraRuntimeConfig.Snapshot global = SoraRuntimeConfig.get();
        if (!global.adaptiveScalerEnabled() || !global.adaptiveScalerUsePerWorldMspt()) {
            return;
        }
        final String worldName = level.getWorld().getName();
        final SoraWorldConfig.WorldSnapshot worldCfg = SoraWorldConfig.forWorld(worldName).get();
        if (!worldCfg.adaptiveScalerEnabled()) {
            return;
        }
        final BaselineDistances baseline = captureBaseline(level, worldName);
        final SoraAdaptiveScaler.WorldBounds bounds = buildWorldBounds(worldCfg, baseline);
        scaler.recordTick(
            worldName,
            tickDurationNanos,
            bounds,
            newSimDist -> applySimulationDistance(level, bounds, newSimDist),
            newViewDist -> applyViewDistance(level, bounds, newViewDist)
        );
    }

    /**
     * Feeds a single global server tick into {@link SoraAdaptiveScaler} when
     * {@code use-per-world-mspt: false}, computing relative reduction steps from the server's
     * widest active baseline so each world degrades and recovers cleanly against its own
     * {@code server.properties}/Paper baseline.
     */
    public static void recordGlobalTick(final MinecraftServer server, final long tickDurationNanos) {
        final SoraRuntimeConfig.Snapshot global = SoraRuntimeConfig.get();
        if (!global.adaptiveScalerEnabled() || global.adaptiveScalerUsePerWorldMspt()) {
            return;
        }
        int widestBaselineSim = 0;
        int widestBaselineView = 0;
        for (final ServerLevel level : server.getAllLevels()) {
            final String worldName = level.getWorld().getName();
            final BaselineDistances baseline = captureBaseline(level, worldName);
            widestBaselineSim = Math.max(widestBaselineSim, baseline.simDistance());
            widestBaselineView = Math.max(widestBaselineView, baseline.viewDistance());
        }
        if (widestBaselineSim <= 0) {
            return;
        }
        final SoraAdaptiveScaler.WorldBounds globalBounds = SoraAdaptiveScaler.WorldBounds.resolve(
            global.adaptiveScalerEnabled(),
            global.adaptiveSimDistMin(),
            global.adaptiveSimDistMax(),
            widestBaselineSim,
            global.adaptiveViewDistEnabled(),
            global.adaptiveViewDistMin(),
            global.adaptiveViewDistMax(),
            widestBaselineView
        );
        scaler.recordGlobalTick(
            tickDurationNanos,
            globalBounds,
            newGlobalSimDist -> {
                final int simStepsDown = Math.max(0, globalBounds.maxSimDistance() - newGlobalSimDist);
                for (final ServerLevel level : server.getAllLevels()) {
                    final String worldName = level.getWorld().getName();
                    final SoraWorldConfig.WorldSnapshot worldCfg = SoraWorldConfig.forWorld(worldName).get();
                    if (worldCfg.adaptiveScalerEnabled()) {
                        final SoraAdaptiveScaler.WorldBounds bounds = buildWorldBounds(worldCfg, captureBaseline(level, worldName));
                        final int targetSim = Math.max(bounds.minSimDistance(), bounds.maxSimDistance() - simStepsDown);
                        applySimulationDistance(level, bounds, targetSim);
                    }
                }
            },
            newGlobalViewDist -> {
                final int viewStepsDown = Math.max(0, globalBounds.maxViewDistance() - newGlobalViewDist);
                for (final ServerLevel level : server.getAllLevels()) {
                    final String worldName = level.getWorld().getName();
                    final SoraWorldConfig.WorldSnapshot worldCfg = SoraWorldConfig.forWorld(worldName).get();
                    if (worldCfg.adaptiveScalerEnabled()) {
                        final SoraAdaptiveScaler.WorldBounds bounds = buildWorldBounds(worldCfg, captureBaseline(level, worldName));
                        final int targetView = Math.max(bounds.minViewDistance(), bounds.maxViewDistance() - viewStepsDown);
                        applyViewDistance(level, bounds, targetView);
                    }
                }
            }
        );
    }

    private static SoraAdaptiveScaler.WorldBounds resolveGlobalBoundsFromCachedBaselines(final SoraRuntimeConfig.Snapshot global) {
        int widestSim = 0;
        int widestView = 0;
        for (final BaselineDistances baseline : worldBaselines.values()) {
            widestSim = Math.max(widestSim, baseline.simDistance());
            widestView = Math.max(widestView, baseline.viewDistance());
        }
        if (widestSim <= 0) {
            return buildScalerConfig(global).defaultWorldBounds();
        }
        return SoraAdaptiveScaler.WorldBounds.resolve(
            global.adaptiveScalerEnabled(),
            global.adaptiveSimDistMin(),
            global.adaptiveSimDistMax(),
            widestSim,
            global.adaptiveViewDistEnabled(),
            global.adaptiveViewDistMin(),
            global.adaptiveViewDistMax(),
            widestView
        );
    }

    private static void applySimulationDistance(
        final ServerLevel level,
        final SoraAdaptiveScaler.WorldBounds bounds,
        final int targetSimDist
    ) {
        final int clamped = Math.max(bounds.minSimDistance(), Math.min(bounds.maxSimDistance(), targetSimDist));
        level.moonrise$getPlayerChunkLoader().setTickDistance(clamped);
    }

    private static void applyViewDistance(
        final ServerLevel level,
        final SoraAdaptiveScaler.WorldBounds bounds,
        final int targetViewDist
    ) {
        if (!bounds.viewDistanceEnabled() || bounds.minViewDistance() >= bounds.maxViewDistance()) {
            return;
        }
        final int clamped = Math.max(bounds.minViewDistance(), Math.min(bounds.maxViewDistance(), targetViewDist));
        final int loadDist = Math.min(SoraAdaptiveScaler.MAX_CHUNK_DISTANCE, clamped + 1);
        level.moonrise$getPlayerChunkLoader().setLoadDistance(loadDist);
        level.moonrise$getPlayerChunkLoader().setSendDistance(clamped);
        level.getChunkSource().chunkMap.setServerViewDistance(clamped);
    }

    private static SoraAdaptiveScaler.WorldBounds buildWorldBounds(
        final SoraWorldConfig.WorldSnapshot w,
        final BaselineDistances baseline
    ) {
        return SoraAdaptiveScaler.WorldBounds.resolve(
            w.adaptiveScalerEnabled(),
            w.adaptiveSimDistMin(),
            w.adaptiveSimDistMax(),
            baseline.simDistance(),
            w.adaptiveViewDistEnabled(),
            w.adaptiveViewDistMin(),
            w.adaptiveViewDistMax(),
            baseline.viewDistance()
        );
    }

    public static double getEffectiveTrackingMultiplier(final String worldName) {
        return scaler.getTrackingMultiplier(worldName);
    }

    public static SoraAdaptiveScaler.Config buildScalerConfig(final SoraRuntimeConfig.Snapshot s) {
        return new SoraAdaptiveScaler.Config(
            s.adaptiveScalerEnabled(),
            s.adaptiveScalerCheckIntervalTicks(),
            s.adaptiveScalerDegradeMspt(),
            s.adaptiveScalerDegradeP95Mspt(),
            s.adaptiveScalerRecoverMspt(),
            s.adaptiveScalerRecoverP95Mspt(),
            s.adaptiveScalerDegradeCooldownSeconds(),
            s.adaptiveScalerRecoverCooldownSeconds(),
            s.adaptiveScalerRevertIncreaseIfOverloaded(),
            s.adaptiveScalerUsePerWorldMspt(),
            s.adaptiveTrackingScaleEnabled(),
            s.adaptiveTrackingScaleMinMultiplier(),
            s.adaptiveTrackingScaleStepDown(),
            s.adaptiveTrackingScaleStepUp(),
            s.adaptiveSimDistEnabled(),
            s.adaptiveSimDistMin(),
            s.adaptiveSimDistMax(),
            s.adaptiveSimDistStepDown(),
            s.adaptiveSimDistStepUp(),
            s.adaptiveViewDistEnabled(),
            s.adaptiveViewDistMin(),
            s.adaptiveViewDistMax(),
            1,
            1
        );
    }

    public static ParticleThrottleBucket.Config buildParticleConfig(final SoraRuntimeConfig.Snapshot s) {
        return new ParticleThrottleBucket.Config(
            s.particleThrottleEnabled(),
            s.particleFullFidelityDistance(),
            s.particleHardCapDistance(),
            s.particleMaxPerTickJava(),
            s.particleMaxPerTickBedrock(),
            s.particleExemptIds()
        );
    }

    public static TrackingRangeSplit.Ranges buildTrackingRanges(final SoraWorldConfig.WorldSnapshot w) {
        return new TrackingRangeSplit.Ranges(
            w.trackingRangePlayers(),
            w.trackingRangeProjectiles(),
            w.trackingRangeMonsters(),
            w.trackingRangeAnimals(),
            w.trackingRangeDisplay(),
            w.trackingRangeDecoration(),
            w.trackingRangeItems(),
            -1
        );
    }

    public static ChunkDrawCallCaps.Limits buildDrawCallLimits(final SoraWorldConfig.WorldSnapshot w) {
        return new ChunkDrawCallCaps.Limits(
            w.chunkCapItemFrame(),
            w.chunkCapArmorStand(),
            w.chunkCapFallingBlock(),
            w.chunkCapChest(),
            w.chunkCapSign(),
            w.chunkCapBanner(),
            w.chunkCapExemptForeignPdc()
        );
    }
}
