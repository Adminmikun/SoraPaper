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
     * Feeds a completed world tick into {@link SoraAdaptiveScaler}, applying Stage 2
     * simulation-distance and Stage 3 view-distance adjustments via Moonrise's player chunk loader.
     */
    public static void recordWorldTick(final ServerLevel level, final long tickDurationNanos) {
        final SoraRuntimeConfig.Snapshot global = SoraRuntimeConfig.get();
        if (!global.adaptiveScalerEnabled()) {
            return;
        }
        final String worldName = level.getWorld().getName();
        final SoraWorldConfig.WorldSnapshot worldCfg = SoraWorldConfig.forWorld(worldName).get();
        if (!worldCfg.adaptiveScalerEnabled()) {
            return;
        }
        scaler.recordTick(
            worldName,
            tickDurationNanos,
            newSimDist -> {
                final int clamped = Math.max(worldCfg.adaptiveSimDistMin(), Math.min(worldCfg.adaptiveSimDistMax(), newSimDist));
                level.moonrise$getPlayerChunkLoader().setTickDistance(clamped);
            },
            newViewDist -> {
                if (worldCfg.adaptiveViewDistEnabled() && worldCfg.adaptiveViewDistMin() < worldCfg.adaptiveViewDistMax()) {
                    final int clamped = Math.max(worldCfg.adaptiveViewDistMin(), Math.min(worldCfg.adaptiveViewDistMax(), newViewDist));
                    level.moonrise$getPlayerChunkLoader().setLoadDistance(clamped + 1);
                    level.moonrise$getPlayerChunkLoader().setSendDistance(clamped);
                }
            }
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
