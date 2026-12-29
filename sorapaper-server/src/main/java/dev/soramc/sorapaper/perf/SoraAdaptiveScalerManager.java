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

/**
 * Runtime coordinator bridging {@link SoraRuntimeConfig}, {@link SoraAdaptiveScaler},
 * {@link ParticleThrottleBucket.Config}, {@link BedrockDetector}, and {@link SoraPaperCommand}.
 */
public final class SoraAdaptiveScalerManager {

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
        final SoraAdaptiveScaler current = scaler;
        if (current == null) {
            scaler = new SoraAdaptiveScaler(buildScalerConfig(snapshot));
        } else {
            current.updateConfig(buildScalerConfig(snapshot));
        }
    }

    /**
     * Evicts per-world scaler state when a world is unloaded to prevent memory leaks.
     */
    public static void removeWorld(final String worldName) {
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
        SoraPaperCommand.setWorldTickDataProvider(level -> new SoraPaperCommand.WorldTickDataView(
            level.sorapaper$tickTimes5s,
            level.sorapaper$tickTimes10s,
            level.sorapaper$tickTimes1m
        ));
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
        final SoraAdaptiveScaler.WorldBounds bounds = buildWorldBounds(worldCfg);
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
     * {@code use-per-world-mspt: false}, applying Stage 2 and Stage 3 adjustments uniformly across
     * all loaded eligible worlds.
     */
    public static void recordGlobalTick(final MinecraftServer server, final long tickDurationNanos) {
        final SoraRuntimeConfig.Snapshot global = SoraRuntimeConfig.get();
        if (!global.adaptiveScalerEnabled() || global.adaptiveScalerUsePerWorldMspt()) {
            return;
        }
        scaler.recordGlobalTick(
            tickDurationNanos,
            newSimDist -> {
                for (final ServerLevel level : server.getAllLevels()) {
                    final SoraWorldConfig.WorldSnapshot worldCfg = SoraWorldConfig.forWorld(level.getWorld().getName()).get();
                    if (worldCfg.adaptiveScalerEnabled()) {
                        applySimulationDistance(level, buildWorldBounds(worldCfg), newSimDist);
                    }
                }
            },
            newViewDist -> {
                for (final ServerLevel level : server.getAllLevels()) {
                    final SoraWorldConfig.WorldSnapshot worldCfg = SoraWorldConfig.forWorld(level.getWorld().getName()).get();
                    if (worldCfg.adaptiveScalerEnabled()) {
                        applyViewDistance(level, buildWorldBounds(worldCfg), newViewDist);
                    }
                }
            }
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

    private static SoraAdaptiveScaler.WorldBounds buildWorldBounds(final SoraWorldConfig.WorldSnapshot w) {
        return new SoraAdaptiveScaler.WorldBounds(
            w.adaptiveScalerEnabled(),
            w.adaptiveSimDistMin(),
            w.adaptiveSimDistMax(),
            w.adaptiveViewDistEnabled(),
            w.adaptiveViewDistMin(),
            w.adaptiveViewDistMax()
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
            w.trackingRangeMonsters()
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
