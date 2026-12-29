/*
 * SoraPaper — High-Performance Paper 26.2 Fork
 * Copyright (C) 2026 SoraMC / Adminmikun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package dev.soramc.sorapaper;

import dev.soramc.sorapaper.perf.SoraAdaptiveScaler;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SoraAdaptiveScalerTest {

    private static final long MS = 1_000_000L;
    private static final long SEC = 1_000_000_000L;

    private static void feedWindow(
        final SoraAdaptiveScaler scaler,
        final String world,
        final int ticks,
        final long durationNs,
        final AtomicInteger simDistanceOut,
        final AtomicInteger viewDistanceOut
    ) {
        for (int i = 0; i < ticks; i++) {
            scaler.recordTick(world, durationNs, simDistanceOut::set, viewDistanceOut::set);
        }
    }

    @Test
    void computesAccurateMeanAndP95AndDegradesInStrictStageOrder() {
        final AtomicLong clock = new AtomicLong(1_000L * SEC);
        final SoraAdaptiveScaler.Config cfg = new SoraAdaptiveScaler.Config(
            true, 100,
            38.0, 48.0,
            28.0, 36.0,
            10, 45,
            true, true,
            true, 0.70, 0.15, 0.05,
            true, 3, 5, 1, 1,
            true, 6, 7, 1, 1
        );
        final SoraAdaptiveScaler scaler = new SoraAdaptiveScaler(cfg, clock::get);
        final AtomicInteger simDist = new AtomicInteger(5);
        final AtomicInteger viewDist = new AtomicInteger(7);

        // 94 ticks at 20ms + 6 spike ticks at 55ms -> mean = 22.1ms (<38), p95 = 55ms (>48) => overload!
        for (int i = 0; i < 94; i++) {
            scaler.recordTick("world", 20L * MS, simDist::set, viewDist::set);
        }
        for (int i = 0; i < 6; i++) {
            scaler.recordTick("world", 55L * MS, simDist::set, viewDist::set);
        }

        final SoraAdaptiveScaler.ScalerSnapshot s1 = scaler.getSnapshot("world");
        assertEquals(22.1, s1.meanMspt(), 0.05);
        assertEquals(55.0, s1.p95Mspt(), 0.05);
        // Stage 1 only: trackingMultiplier lowered 1.0 -> 0.85, simulation/view untouched.
        assertEquals(0.85, s1.trackingMultiplier(), 1e-4);
        assertEquals(5, simDist.get());
        assertEquals(7, viewDist.get());

        // Within degrade cooldown (5s < 10s): must NOT degrade again.
        clock.addAndGet(5L * SEC);
        feedWindow(scaler, "world", 100, 45L * MS, simDist, viewDist);
        assertEquals(0.85, scaler.getTrackingMultiplier("world"), 1e-4);
        assertEquals(5, simDist.get());

        // Past degrade cooldown (+6s => 11s): Stage 1 hits floor 0.70; simDistance still untouched.
        clock.addAndGet(6L * SEC);
        feedWindow(scaler, "world", 100, 45L * MS, simDist, viewDist);
        assertEquals(0.70, scaler.getTrackingMultiplier("world"), 1e-4);
        assertEquals(5, simDist.get());

        // Next degrade (+11s): Stage 2 lowers simulationDistance 5 -> 4, viewDistance still 7.
        clock.addAndGet(11L * SEC);
        feedWindow(scaler, "world", 100, 45L * MS, simDist, viewDist);
        assertEquals(0.70, scaler.getTrackingMultiplier("world"), 1e-4);
        assertEquals(4, simDist.get());
        assertEquals(7, viewDist.get());

        // Next degrade (+11s): Stage 2 hits floor 3.
        clock.addAndGet(11L * SEC);
        feedWindow(scaler, "world", 100, 45L * MS, simDist, viewDist);
        assertEquals(3, simDist.get());
        assertEquals(7, viewDist.get());

        // Next degrade (+11s): Stage 3 finally lowers viewDistance 7 -> 6.
        clock.addAndGet(11L * SEC);
        feedWindow(scaler, "world", 100, 45L * MS, simDist, viewDist);
        assertEquals(3, simDist.get());
        assertEquals(6, viewDist.get());
    }

    @Test
    void enforcesSlowRecoveryHysteresisAndRevertsImmediateOverload() {
        final AtomicLong clock = new AtomicLong(1_000L * SEC);
        final SoraAdaptiveScaler.Config cfg = SoraAdaptiveScaler.Config.defaults();
        final SoraAdaptiveScaler scaler = new SoraAdaptiveScaler(cfg, clock::get);
        final AtomicInteger simDist = new AtomicInteger(cfg.maxSimDistance());
        final AtomicInteger viewDist = new AtomicInteger(cfg.maxViewDistance());

        // Degrade tracking down to floor (1.0 -> 0.90 -> 0.80 -> 0.70 -> 0.65) then simDist 4 -> 3
        for (int step = 0; step < 5; step++) {
            clock.addAndGet(11L * SEC);
            feedWindow(scaler, "world", 100, 42L * MS, simDist, viewDist);
        }
        assertEquals(0.65, scaler.getTrackingMultiplier("world"), 1e-4);
        assertEquals(3, simDist.get());

        // Healthy tick after only 20s (< 45s recover cooldown): must NOT recover yet.
        clock.addAndGet(20L * SEC);
        feedWindow(scaler, "world", 100, 15L * MS, simDist, viewDist);
        assertEquals(3, simDist.get());
        assertEquals(0.65, scaler.getTrackingMultiplier("world"), 1e-4);

        // Healthy tick after 46s total: recovers simulationDistance first (3 -> 4).
        clock.addAndGet(26L * SEC);
        feedWindow(scaler, "world", 100, 15L * MS, simDist, viewDist);
        assertEquals(4, simDist.get());
        assertEquals(0.65, scaler.getTrackingMultiplier("world"), 1e-4);

        // Immediately overloaded 2s later (< 10s degrade cooldown!): revert-increase-if-overloaded
        // must snap simulationDistance straight back to 3 without waiting for degrade cooldown!
        clock.addAndGet(2L * SEC);
        feedWindow(scaler, "world", 100, 44L * MS, simDist, viewDist);
        assertEquals(3, simDist.get());
        assertEquals(0.65, scaler.getTrackingMultiplier("world"), 1e-4);
    }

    @Test
    void isolatesPerWorldScalingSoHealthyWorldsAreUntouched() {
        final AtomicLong clock = new AtomicLong(1_000L * SEC);
        final SoraAdaptiveScaler scaler = new SoraAdaptiveScaler(SoraAdaptiveScaler.Config.defaults(), clock::get);
        final AtomicInteger overworldSim = new AtomicInteger(4);
        final AtomicInteger netherSim = new AtomicInteger(4);
        final AtomicInteger noopView = new AtomicInteger(7);

        feedWindow(scaler, "world", 100, 45L * MS, overworldSim, noopView);
        feedWindow(scaler, "world_nether", 100, 12L * MS, netherSim, noopView);

        assertEquals(0.90, scaler.getTrackingMultiplier("world"), 1e-4);
        assertEquals(1.0, scaler.getTrackingMultiplier("world_nether"), 1e-4);
        assertTrue(scaler.getAllSnapshots().containsKey("world"));
        assertTrue(scaler.getAllSnapshots().containsKey("world_nether"));
    }

    @Test
    void neverTouchesViewDistanceWhenStage3Disabled() {
        final AtomicLong clock = new AtomicLong(1_000L * SEC);
        final SoraAdaptiveScaler scaler = new SoraAdaptiveScaler(SoraAdaptiveScaler.Config.defaults(), clock::get);
        final AtomicInteger simDist = new AtomicInteger(4);
        final AtomicInteger viewDist = new AtomicInteger(7);

        for (int step = 0; step < 8; step++) {
            clock.addAndGet(15L * SEC);
            feedWindow(scaler, "world", 100, 50L * MS, simDist, viewDist);
        }

        assertEquals(0.65, scaler.getTrackingMultiplier("world"), 1e-4);
        assertEquals(3, simDist.get());
        assertEquals(7, viewDist.get());
        assertFalse(scaler.getConfig().viewDistanceEnabled());
    }

    @Test
    void healthyCheckDuringRecoverCooldownClearsLastActionSoLaterSpikeUsesStage1() {
        final AtomicLong clock = new AtomicLong(1_000L * SEC);
        final SoraAdaptiveScaler.Config cfg = SoraAdaptiveScaler.Config.defaults();
        final SoraAdaptiveScaler scaler = new SoraAdaptiveScaler(cfg, clock::get);
        final AtomicInteger simDist = new AtomicInteger(cfg.maxSimDistance());
        final AtomicInteger viewDist = new AtomicInteger(cfg.maxViewDistance());

        // Degrade tracking to 0.65 floor (4 steps) + simDist 4 -> 3 (5th step)
        for (int step = 0; step < 5; step++) {
            clock.addAndGet(11L * SEC);
            feedWindow(scaler, "world", 100, 42L * MS, simDist, viewDist);
        }
        assertEquals(0.65, scaler.getTrackingMultiplier("world"), 1e-4);
        assertEquals(3, simDist.get());

        // Recover simDist 3 -> 4 after 46s
        clock.addAndGet(46L * SEC);
        feedWindow(scaler, "world", 100, 15L * MS, simDist, viewDist);
        assertEquals(4, simDist.get());

        // Next check 10s later is STILL healthy (on 45s recover cooldown) -> MUST clear lastAction=NONE!
        clock.addAndGet(10L * SEC);
        feedWindow(scaler, "world", 100, 15L * MS, simDist, viewDist);
        assertEquals(4, simDist.get());

        // Also recover tracking slightly (46s later): 0.65 -> 0.70, then one healthy check clears lastAction
        clock.addAndGet(46L * SEC);
        feedWindow(scaler, "world", 100, 15L * MS, simDist, viewDist);
        assertEquals(0.70, scaler.getTrackingMultiplier("world"), 1e-4);
        clock.addAndGet(5L * SEC);
        feedWindow(scaler, "world", 100, 15L * MS, simDist, viewDist);

        // Unrelated spike 11s later: must degrade Stage 1 (tracking 0.70 -> 0.65) cleanly, NOT snap simDist!
        clock.addAndGet(11L * SEC);
        feedWindow(scaler, "world", 100, 44L * MS, simDist, viewDist);
        assertEquals(0.65, scaler.getTrackingMultiplier("world"), 1e-4);
        assertEquals(4, simDist.get());
    }

    @Test
    void clampsDistancesToMax32AndReconcileConfigClearsPendingRevert() {
        final AtomicLong clock = new AtomicLong(1_000L * SEC);
        final SoraAdaptiveScaler.Config extreme = new SoraAdaptiveScaler.Config(
            true, 100,
            38.0, 48.0, 28.0, 36.0,
            10, 45, true, true,
            false, 1.0, 0.10, 0.05,
            true, 1, 99, 1, 1,
            true, 0, 128, 1, 1
        );
        assertEquals(SoraAdaptiveScaler.MIN_CHUNK_DISTANCE, extreme.minSimDistance());
        assertEquals(SoraAdaptiveScaler.MAX_CHUNK_DISTANCE, extreme.maxSimDistance());
        assertEquals(SoraAdaptiveScaler.MIN_CHUNK_DISTANCE, extreme.minViewDistance());
        assertEquals(SoraAdaptiveScaler.MAX_CHUNK_DISTANCE, extreme.maxViewDistance());

        final SoraAdaptiveScaler.WorldBounds clampedBounds = new SoraAdaptiveScaler.WorldBounds(true, 1, 64, true, 1, 64);
        assertEquals(32, clampedBounds.maxSimDistance());
        assertEquals(32, clampedBounds.maxViewDistance());

        // Degrade simDist from 8 -> 7, recover 7 -> 8, then reload narrower bounds [4, 6]
        final SoraAdaptiveScaler.Config initial = new SoraAdaptiveScaler.Config(
            true, 100,
            38.0, 48.0, 28.0, 36.0,
            10, 45, true, true,
            false, 1.0, 0.10, 0.05,
            true, 4, 8, 1, 1,
            false, 6, 7, 1, 1
        );
        final SoraAdaptiveScaler scaler = new SoraAdaptiveScaler(initial, clock::get);
        final AtomicInteger simDist = new AtomicInteger(8);
        final AtomicInteger viewDist = new AtomicInteger(7);

        feedWindow(scaler, "world", 100, 45L * MS, simDist, viewDist);
        assertEquals(7, simDist.get());
        clock.addAndGet(50L * SEC);
        feedWindow(scaler, "world", 100, 15L * MS, simDist, viewDist);
        assertEquals(8, simDist.get());

        // Reload config with maxSim=6 and degradeCooldown=60s -> must clamp current & previous to 6 and clear lastAction
        final SoraAdaptiveScaler.Config narrowed = new SoraAdaptiveScaler.Config(
            true, 100,
            38.0, 48.0, 28.0, 36.0,
            60, 45, true, true,
            false, 1.0, 0.10, 0.05,
            true, 4, 6, 1, 1,
            false, 6, 7, 1, 1
        );
        scaler.updateConfig(narrowed);
        assertEquals(6, scaler.getSnapshot("world").simulationDistance());

        // Spike 2s later (52s < 60s degradeCooldown): because reconcileConfig cleared lastAction,
        // it must NOT snap back or bypass degradeCooldown -> simulationDistance remains clamped at 6!
        clock.addAndGet(2L * SEC);
        feedWindow(scaler, "world", 100, 45L * MS, simDist, viewDist);
        assertEquals(6, scaler.getSnapshot("world").simulationDistance());
    }

    @Test
    void globalTickModeSharesSingleWindowAndRemoveWorldEvictsState() {
        final AtomicLong clock = new AtomicLong(1_000L * SEC);
        final SoraAdaptiveScaler.Config globalCfg = new SoraAdaptiveScaler.Config(
            true, 100,
            38.0, 48.0, 28.0, 36.0,
            10, 45, true, false, // usePerWorldMspt = false
            true, 0.65, 0.10, 0.05,
            true, 3, 4, 1, 1,
            false, 6, 7, 1, 1
        );
        final SoraAdaptiveScaler scaler = new SoraAdaptiveScaler(globalCfg, clock::get);
        for (int i = 0; i < 100; i++) {
            scaler.recordGlobalTick(45L * MS, null, null);
        }
        // Both worlds read the single __global__ scaled multiplier
        assertEquals(0.90, scaler.getTrackingMultiplier("world"), 1e-4);
        assertEquals(0.90, scaler.getTrackingMultiplier("world_nether"), 1e-4);
        assertEquals(1, scaler.getAllSnapshots().size());

        // Verify per-world removeWorld cleans cached state completely
        final SoraAdaptiveScaler perWorld = new SoraAdaptiveScaler(SoraAdaptiveScaler.Config.defaults(), clock::get);
        final AtomicInteger noop = new AtomicInteger();
        feedWindow(perWorld, "temp_arena", 100, 45L * MS, noop, noop);
        assertTrue(perWorld.getAllSnapshots().containsKey("temp_arena"));
        perWorld.removeWorld("temp_arena");
        assertFalse(perWorld.getAllSnapshots().containsKey("temp_arena"));
        assertEquals(1.0, perWorld.getTrackingMultiplier("temp_arena"), 1e-4);
    }
}
