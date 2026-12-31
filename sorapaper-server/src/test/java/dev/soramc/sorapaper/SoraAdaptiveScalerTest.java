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

    private static void feedWindow(
        final SoraAdaptiveScaler scaler,
        final String world,
        final int ticks,
        final long durationNs,
        final SoraAdaptiveScaler.WorldBounds bounds,
        final AtomicInteger simDistanceOut,
        final AtomicInteger viewDistanceOut
    ) {
        for (int i = 0; i < ticks; i++) {
            scaler.recordTick(world, durationNs, bounds, simDistanceOut::set, viewDistanceOut::set);
        }
    }

    @Test
    void enforcesSlowRecoveryHysteresisAndRevertsImmediateOverload() {
        final AtomicLong clock = new AtomicLong(1_000L * SEC);
        final SoraAdaptiveScaler.Config cfg = SoraAdaptiveScaler.Config.defaults();
        final SoraAdaptiveScaler.WorldBounds soramcBounds = cfg.resolveWorldBounds(4, 7);
        assertEquals(3, soramcBounds.minSimDistance());
        assertEquals(4, soramcBounds.maxSimDistance());
        assertEquals(6, soramcBounds.minViewDistance());
        assertEquals(7, soramcBounds.maxViewDistance());

        final SoraAdaptiveScaler scaler = new SoraAdaptiveScaler(cfg, clock::get);
        final AtomicInteger simDist = new AtomicInteger(soramcBounds.maxSimDistance());
        final AtomicInteger viewDist = new AtomicInteger(soramcBounds.maxViewDistance());

        // Degrade tracking down to floor (1.0 -> 0.90 -> 0.80 -> 0.70 -> 0.65) then simDist 4 -> 3
        for (int step = 0; step < 5; step++) {
            clock.addAndGet(11L * SEC);
            feedWindow(scaler, "world", 100, 42L * MS, soramcBounds, simDist, viewDist);
        }
        assertEquals(0.65, scaler.getTrackingMultiplier("world"), 1e-4);
        assertEquals(3, simDist.get());

        // Healthy tick after only 20s (< 45s recover cooldown): must NOT recover yet.
        clock.addAndGet(20L * SEC);
        feedWindow(scaler, "world", 100, 15L * MS, soramcBounds, simDist, viewDist);
        assertEquals(3, simDist.get());
        assertEquals(0.65, scaler.getTrackingMultiplier("world"), 1e-4);

        // Healthy tick after 46s total: recovers simulationDistance first (3 -> 4).
        clock.addAndGet(26L * SEC);
        feedWindow(scaler, "world", 100, 15L * MS, soramcBounds, simDist, viewDist);
        assertEquals(4, simDist.get());
        assertEquals(0.65, scaler.getTrackingMultiplier("world"), 1e-4);

        // Immediately overloaded 2s later (< 10s degrade cooldown!): revert-increase-if-overloaded
        // must snap simulationDistance straight back to 3 without waiting for degrade cooldown!
        clock.addAndGet(2L * SEC);
        feedWindow(scaler, "world", 100, 44L * MS, soramcBounds, simDist, viewDist);
        assertEquals(3, simDist.get());
        assertEquals(0.65, scaler.getTrackingMultiplier("world"), 1e-4);
    }

    @Test
    void autoDetectsHighServerBaselineAndRecoversAllTheWayBackToTen() {
        final AtomicLong clock = new AtomicLong(1_000L * SEC);
        final SoraAdaptiveScaler.Config cfg = SoraAdaptiveScaler.Config.defaults();
        assertEquals(SoraAdaptiveScaler.AUTO_MAX_DISTANCE, cfg.maxSimDistance());
        assertEquals(SoraAdaptiveScaler.AUTO_MAX_DISTANCE, cfg.maxViewDistance());

        // Server configured with simulation-distance=10, view-distance=10 in server.properties
        final SoraAdaptiveScaler.WorldBounds sim10Bounds = cfg.resolveWorldBounds(10, 10);
        assertEquals(3, sim10Bounds.minSimDistance());
        assertEquals(10, sim10Bounds.maxSimDistance());

        final SoraAdaptiveScaler scaler = new SoraAdaptiveScaler(cfg, clock::get);
        final AtomicInteger simDist = new AtomicInteger(10);
        final AtomicInteger viewDist = new AtomicInteger(10);

        // 4 tracking degrade steps (1.0 -> 0.65) + 7 simDistance degrade steps (10 -> 3)
        for (int step = 0; step < 11; step++) {
            clock.addAndGet(11L * SEC);
            feedWindow(scaler, "world", 100, 45L * MS, sim10Bounds, simDist, viewDist);
        }
        assertEquals(0.65, scaler.getTrackingMultiplier("world"), 1e-4);
        assertEquals(3, simDist.get());
        assertEquals(10, viewDist.get());

        // Sustained healthy recovery: MUST climb all the way back to 10 (NOT stuck at 4!)
        for (int step = 0; step < 7; step++) {
            clock.addAndGet(46L * SEC);
            feedWindow(scaler, "world", 100, 15L * MS, sim10Bounds, simDist, viewDist);
        }
        assertEquals(10, simDist.get(), "Server with baseline sim=10 must recover all the way back to 10");
        assertEquals(10, scaler.getSnapshot("world").simulationDistance());

        // After simDistance hits baseline 10, tracking multiplier recovers cleanly back to 1.0
        for (int step = 0; step < 7; step++) {
            clock.addAndGet(46L * SEC);
            feedWindow(scaler, "world", 100, 15L * MS, sim10Bounds, simDist, viewDist);
        }
        assertEquals(1.0, scaler.getTrackingMultiplier("world"), 1e-4);
        assertEquals(10, simDist.get());
    }

    @Test
    void neverRaisesLowBaselineServerAboveConfiguredSimDistance() {
        final AtomicLong clock = new AtomicLong(1_000L * SEC);
        final SoraAdaptiveScaler.Config autoCfg = SoraAdaptiveScaler.Config.defaults();

        // Case 1: max=-1 (auto) on a server configured with sim=3 -> bounds MUST be [3, 3]
        final SoraAdaptiveScaler.WorldBounds autoSim3 = autoCfg.resolveWorldBounds(3, 6);
        assertEquals(3, autoSim3.minSimDistance());
        assertEquals(3, autoSim3.maxSimDistance());

        // Case 2: explicit max=8, min=3 on a server configured with sim=3 -> MUST cap at server baseline 3!
        final SoraAdaptiveScaler.WorldBounds explicitCappedSim3 = SoraAdaptiveScaler.WorldBounds.resolve(
            true, 3, 8, 3, true, 6, 10, 5
        );
        assertEquals(3, explicitCappedSim3.minSimDistance());
        assertEquals(3, explicitCappedSim3.maxSimDistance());
        assertEquals(5, explicitCappedSim3.minViewDistance());
        assertEquals(5, explicitCappedSim3.maxViewDistance());

        // Case 3: server configured with sim=2 while min=3 -> clamps min down to 2 so it never raises to 3!
        final SoraAdaptiveScaler.WorldBounds clampedSim2 = autoCfg.resolveWorldBounds(2, 4);
        assertEquals(2, clampedSim2.minSimDistance());
        assertEquals(2, clampedSim2.maxSimDistance());

        final SoraAdaptiveScaler scaler = new SoraAdaptiveScaler(autoCfg, clock::get);
        final AtomicInteger simDist = new AtomicInteger(3);
        final AtomicInteger simCallbackCount = new AtomicInteger(0);
        final AtomicInteger viewDist = new AtomicInteger(6);

        // Overloaded windows followed by many healthy windows: simDistance callback must NEVER raise above 3
        for (int step = 0; step < 6; step++) {
            clock.addAndGet(11L * SEC);
            for (int t = 0; t < 100; t++) {
                scaler.recordTick("world", 45L * MS, autoSim3, v -> {
                    simCallbackCount.incrementAndGet();
                    simDist.set(v);
                }, viewDist::set);
            }
        }
        for (int step = 0; step < 10; step++) {
            clock.addAndGet(46L * SEC);
            for (int t = 0; t < 100; t++) {
                scaler.recordTick("world", 10L * MS, autoSim3, v -> {
                    simCallbackCount.incrementAndGet();
                    simDist.set(v);
                }, viewDist::set);
            }
        }
        assertEquals(3, simDist.get(), "sim=3 server must NEVER be raised to 4");
        assertEquals(0, simCallbackCount.get(), "sim=3 server with min=3 should never trigger a simDistance change");
        assertEquals(3, scaler.getSnapshot("world").simulationDistance());
    }

    @Test
    void globalModeScalesWorldsRelativeToOwnBaselineAndReloadPreservesBaselines() {
        final AtomicLong clock = new AtomicLong(1_000L * SEC);
        final SoraAdaptiveScaler.Config globalCfg = new SoraAdaptiveScaler.Config(
            true, 100,
            38.0, 48.0, 28.0, 36.0,
            10, 45, true, false, // usePerWorldMspt = false
            false, 1.0, 0.10, 0.05,
            true, 3, SoraAdaptiveScaler.AUTO_MAX_DISTANCE, 1, 1,
            false, 6, SoraAdaptiveScaler.AUTO_MAX_DISTANCE, 1, 1
        );
        final SoraAdaptiveScaler scaler = new SoraAdaptiveScaler(globalCfg, clock::get);

        // Simulate 3 worlds: overworld baseline=10, nether baseline=6, end baseline=3
        final SoraAdaptiveScaler.WorldBounds overworldBounds = globalCfg.resolveWorldBounds(10, 10);
        final SoraAdaptiveScaler.WorldBounds netherBounds = globalCfg.resolveWorldBounds(6, 8);
        final SoraAdaptiveScaler.WorldBounds endBounds = globalCfg.resolveWorldBounds(3, 6);
        final SoraAdaptiveScaler.WorldBounds globalBounds = globalCfg.resolveWorldBounds(10, 10);

        final AtomicInteger overworldSim = new AtomicInteger(10);
        final AtomicInteger netherSim = new AtomicInteger(6);
        final AtomicInteger endSim = new AtomicInteger(3);

        final java.util.function.IntConsumer applyRelative = newGlobalSim -> {
            final int stepsDown = Math.max(0, globalBounds.maxSimDistance() - newGlobalSim);
            overworldSim.set(Math.max(overworldBounds.minSimDistance(), overworldBounds.maxSimDistance() - stepsDown));
            netherSim.set(Math.max(netherBounds.minSimDistance(), netherBounds.maxSimDistance() - stepsDown));
            endSim.set(Math.max(endBounds.minSimDistance(), endBounds.maxSimDistance() - stepsDown));
        };

        // 2 degrade steps: global 10 -> 8 => overworld 8, nether 4, end stays 3
        for (int step = 0; step < 2; step++) {
            clock.addAndGet(11L * SEC);
            for (int t = 0; t < 100; t++) {
                scaler.recordGlobalTick(45L * MS, globalBounds, applyRelative, null);
            }
        }
        assertEquals(8, overworldSim.get());
        assertEquals(4, netherSim.get());
        assertEquals(3, endSim.get());

        // 2 recover steps: global 8 -> 10 => overworld returns to 10, nether returns to 6, end stays 3
        for (int step = 0; step < 2; step++) {
            clock.addAndGet(46L * SEC);
            for (int t = 0; t < 100; t++) {
                scaler.recordGlobalTick(12L * MS, globalBounds, applyRelative, null);
            }
        }
        assertEquals(10, overworldSim.get());
        assertEquals(6, netherSim.get());
        assertEquals(3, endSim.get());

        // Reload config using a per-world baseline resolver: per-world state keeps its real baseline!
        final SoraAdaptiveScaler perWorld = new SoraAdaptiveScaler(SoraAdaptiveScaler.Config.defaults(), clock::get);
        final SoraAdaptiveScaler.WorldBounds b10 = SoraAdaptiveScaler.Config.defaults().resolveWorldBounds(10, 10);
        feedWindow(perWorld, "world", 100, 15L * MS, b10, new AtomicInteger(10), new AtomicInteger(10));
        assertEquals(10, perWorld.getSnapshot("world").simulationDistance());

        final SoraAdaptiveScaler.Config reloaded = new SoraAdaptiveScaler.Config(
            true, 100,
            38.0, 48.0, 28.0, 36.0,
            10, 45, true, true,
            true, 0.65, 0.10, 0.05,
            true, 3, 8, 1, 1,
            false, 6, SoraAdaptiveScaler.AUTO_MAX_DISTANCE, 1, 1
        );
        perWorld.updateConfig(reloaded, name -> reloaded.resolveWorldBounds(10, 10));
        assertEquals(8, perWorld.getSnapshot("world").simulationDistance(), "Reload with max=8 clamps baseline=10 world to 8");
    }

    @Test
    void isolatesPerWorldScalingSoHealthyWorldsAreUntouched() {
        final AtomicLong clock = new AtomicLong(1_000L * SEC);
        final SoraAdaptiveScaler.Config cfg = SoraAdaptiveScaler.Config.defaults();
        final SoraAdaptiveScaler.WorldBounds bounds = cfg.resolveWorldBounds(4, 7);
        final SoraAdaptiveScaler scaler = new SoraAdaptiveScaler(cfg, clock::get);
        final AtomicInteger overworldSim = new AtomicInteger(4);
        final AtomicInteger netherSim = new AtomicInteger(4);
        final AtomicInteger noopView = new AtomicInteger(7);

        feedWindow(scaler, "world", 100, 45L * MS, bounds, overworldSim, noopView);
        feedWindow(scaler, "world_nether", 100, 12L * MS, bounds, netherSim, noopView);

        assertEquals(0.90, scaler.getTrackingMultiplier("world"), 1e-4);
        assertEquals(1.0, scaler.getTrackingMultiplier("world_nether"), 1e-4);
        assertTrue(scaler.getAllSnapshots().containsKey("world"));
        assertTrue(scaler.getAllSnapshots().containsKey("world_nether"));
    }

    @Test
    void neverTouchesViewDistanceWhenStage3Disabled() {
        final AtomicLong clock = new AtomicLong(1_000L * SEC);
        final SoraAdaptiveScaler.Config cfg = SoraAdaptiveScaler.Config.defaults();
        final SoraAdaptiveScaler.WorldBounds bounds = cfg.resolveWorldBounds(4, 7);
        final SoraAdaptiveScaler scaler = new SoraAdaptiveScaler(cfg, clock::get);
        final AtomicInteger simDist = new AtomicInteger(4);
        final AtomicInteger viewDist = new AtomicInteger(7);

        for (int step = 0; step < 8; step++) {
            clock.addAndGet(15L * SEC);
            feedWindow(scaler, "world", 100, 50L * MS, bounds, simDist, viewDist);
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
        final SoraAdaptiveScaler.WorldBounds bounds = cfg.resolveWorldBounds(4, 7);
        final SoraAdaptiveScaler scaler = new SoraAdaptiveScaler(cfg, clock::get);
        final AtomicInteger simDist = new AtomicInteger(bounds.maxSimDistance());
        final AtomicInteger viewDist = new AtomicInteger(bounds.maxViewDistance());

        // Degrade tracking to 0.65 floor (4 steps) + simDist 4 -> 3 (5th step)
        for (int step = 0; step < 5; step++) {
            clock.addAndGet(11L * SEC);
            feedWindow(scaler, "world", 100, 42L * MS, bounds, simDist, viewDist);
        }
        assertEquals(0.65, scaler.getTrackingMultiplier("world"), 1e-4);
        assertEquals(3, simDist.get());

        // Recover simDist 3 -> 4 after 46s
        clock.addAndGet(46L * SEC);
        feedWindow(scaler, "world", 100, 15L * MS, bounds, simDist, viewDist);
        assertEquals(4, simDist.get());

        // Next check 10s later is STILL healthy (on 45s recover cooldown) -> MUST clear lastAction=NONE!
        clock.addAndGet(10L * SEC);
        feedWindow(scaler, "world", 100, 15L * MS, bounds, simDist, viewDist);
        assertEquals(4, simDist.get());

        // Also recover tracking slightly (46s later): 0.65 -> 0.70, then one healthy check clears lastAction
        clock.addAndGet(46L * SEC);
        feedWindow(scaler, "world", 100, 15L * MS, bounds, simDist, viewDist);
        assertEquals(0.70, scaler.getTrackingMultiplier("world"), 1e-4);
        clock.addAndGet(5L * SEC);
        feedWindow(scaler, "world", 100, 15L * MS, bounds, simDist, viewDist);

        // Unrelated spike 11s later: must degrade Stage 1 (tracking 0.70 -> 0.65) cleanly, NOT snap simDist!
        clock.addAndGet(11L * SEC);
        feedWindow(scaler, "world", 100, 44L * MS, bounds, simDist, viewDist);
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

    @Test
    void stateMachineTransitionsNormalDegradedRecoveringAndRecordsReasons() {
        final AtomicLong clock = new AtomicLong(1_000L * SEC);
        final SoraAdaptiveScaler.Config cfg = SoraAdaptiveScaler.Config.defaults();
        final SoraAdaptiveScaler.WorldBounds bounds = cfg.resolveWorldBounds(4, 7);
        final SoraAdaptiveScaler scaler = new SoraAdaptiveScaler(cfg, clock::get);
        final AtomicInteger simDist = new AtomicInteger(4);
        final AtomicInteger viewDist = new AtomicInteger(7);

        // Initial state before samples
        assertEquals(SoraAdaptiveScaler.ScalerState.NORMAL, scaler.getSnapshot("world").state());

        // Overload window -> transitions NORMAL -> DEGRADED with explicit reason
        feedWindow(scaler, "world", 100, 45L * MS, bounds, simDist, viewDist);
        final SoraAdaptiveScaler.ScalerSnapshot degraded = scaler.getSnapshot("world");
        assertEquals(SoraAdaptiveScaler.ScalerState.DEGRADED, degraded.state());
        assertEquals(1L, degraded.degradeCount());
        assertEquals(45.0, degraded.p50Mspt(), 0.05);
        assertEquals(45.0, degraded.p99Mspt(), 0.05);
        assertTrue(degraded.lastAdjustmentReason().contains("degraded tracking"), degraded.lastAdjustmentReason());

        // Healthy window while still inside 45s recover cooldown -> transitions DEGRADED -> RECOVERING
        clock.addAndGet(20L * SEC);
        feedWindow(scaler, "world", 100, 15L * MS, bounds, simDist, viewDist);
        final SoraAdaptiveScaler.ScalerSnapshot recoveringWait = scaler.getSnapshot("world");
        assertEquals(SoraAdaptiveScaler.ScalerState.RECOVERING, recoveringWait.state());
        assertEquals(0.90, recoveringWait.trackingMultiplier(), 1e-4);

        // Past 45s recover cooldown -> steps up tracking 0.90 -> 0.95 (still RECOVERING)
        clock.addAndGet(26L * SEC);
        feedWindow(scaler, "world", 100, 15L * MS, bounds, simDist, viewDist);
        final SoraAdaptiveScaler.ScalerSnapshot recoveringStep = scaler.getSnapshot("world");
        assertEquals(SoraAdaptiveScaler.ScalerState.RECOVERING, recoveringStep.state());
        assertEquals(0.95, recoveringStep.trackingMultiplier(), 1e-4);
        assertEquals(1L, recoveringStep.recoverCount());
        assertTrue(recoveringStep.lastAdjustmentReason().contains("recovered tracking"), recoveringStep.lastAdjustmentReason());

        // Final step up 0.95 -> 1.00 -> returns cleanly to NORMAL
        clock.addAndGet(46L * SEC);
        feedWindow(scaler, "world", 100, 15L * MS, bounds, simDist, viewDist);
        final SoraAdaptiveScaler.ScalerSnapshot normal = scaler.getSnapshot("world");
        assertEquals(SoraAdaptiveScaler.ScalerState.NORMAL, normal.state());
        assertEquals(1.0, normal.trackingMultiplier(), 1e-4);
        assertEquals(2L, normal.recoverCount());
    }

    @Test
    void p99SpikesTriggerDegradeAndGateRecoveryIndependentlyOfP95() {
        final AtomicLong clock = new AtomicLong(1_000L * SEC);
        final SoraAdaptiveScaler.Config cfg = SoraAdaptiveScaler.Config.defaults().withP99Thresholds(60.0, 40.0);
        final SoraAdaptiveScaler.WorldBounds bounds = cfg.resolveWorldBounds(4, 7);
        final SoraAdaptiveScaler scaler = new SoraAdaptiveScaler(cfg, clock::get);
        final AtomicInteger simDist = new AtomicInteger(4);
        final AtomicInteger viewDist = new AtomicInteger(7);

        // 98 ticks at 18ms + 2 ticks at 70ms -> mean=19.04 (<38), p95=18 (<48), p99=70 (>60) => overload!
        for (int i = 0; i < 98; i++) {
            scaler.recordTick("world", 18L * MS, bounds, simDist::set, viewDist::set);
        }
        for (int i = 0; i < 2; i++) {
            scaler.recordTick("world", 70L * MS, bounds, simDist::set, viewDist::set);
        }
        final SoraAdaptiveScaler.ScalerSnapshot s1 = scaler.getSnapshot("world");
        assertEquals(SoraAdaptiveScaler.ScalerState.DEGRADED, s1.state());
        assertEquals(18.0, s1.p50Mspt(), 0.05);
        assertEquals(18.0, s1.p95Mspt(), 0.05);
        assertEquals(70.0, s1.p99Mspt(), 0.05);
        assertEquals(0.90, s1.trackingMultiplier(), 1e-4);
        assertTrue(s1.lastAdjustmentReason().contains("p99="), s1.lastAdjustmentReason());

        // After 50s cooldown: 98 ticks at 12ms + 2 ticks at 45ms -> mean=12.66 (<28), p95=12 (<36), BUT p99=45 (>=40) => recovery gated!
        clock.addAndGet(50L * SEC);
        for (int i = 0; i < 98; i++) {
            scaler.recordTick("world", 12L * MS, bounds, simDist::set, viewDist::set);
        }
        for (int i = 0; i < 2; i++) {
            scaler.recordTick("world", 45L * MS, bounds, simDist::set, viewDist::set);
        }
        assertEquals(0.90, scaler.getTrackingMultiplier("world"), 1e-4, "p99 >= recoverP99 must gate recovery");

        // Clean window (all 12ms, p99=12 < 40) -> recovers tracking 0.90 -> 0.95
        clock.addAndGet(50L * SEC);
        feedWindow(scaler, "world", 100, 12L * MS, bounds, simDist, viewDist);
        assertEquals(0.95, scaler.getTrackingMultiplier("world"), 1e-4);
    }

    @Test
    void observeOnlyTracksStateAndReasonsWithoutMutatingTrackingOrDistances() {
        final AtomicLong clock = new AtomicLong(1_000L * SEC);
        final SoraAdaptiveScaler.Config observeCfg = SoraAdaptiveScaler.Config.defaults().withObserveOnly(true);
        final SoraAdaptiveScaler.WorldBounds bounds = observeCfg.resolveWorldBounds(6, 8);
        final SoraAdaptiveScaler scaler = new SoraAdaptiveScaler(observeCfg, clock::get);

        final AtomicInteger simCallbackCount = new AtomicInteger();
        final AtomicInteger viewCallbackCount = new AtomicInteger();

        // Repeated heavy overload windows in observe-only mode
        for (int step = 0; step < 6; step++) {
            clock.addAndGet(15L * SEC);
            for (int t = 0; t < 100; t++) {
                final boolean mutated = scaler.recordTick(
                    "world", 48L * MS, bounds,
                    v -> simCallbackCount.incrementAndGet(),
                    v -> viewCallbackCount.incrementAndGet()
                );
                assertFalse(mutated, "observe-only mode must never report a live mutation");
            }
        }

        final SoraAdaptiveScaler.ScalerSnapshot observed = scaler.getSnapshot("world");
        assertTrue(observed.observeOnly());
        assertEquals(SoraAdaptiveScaler.ScalerState.DEGRADED, observed.state());
        assertEquals(1.0, scaler.getTrackingMultiplier("world"), 1e-4, "observe-only must keep tracking multiplier at 1.0");
        assertEquals(1.0, observed.trackingMultiplier(), 1e-4);
        assertEquals(6, observed.simulationDistance());
        assertEquals(8, observed.viewDistance());
        assertEquals(0, simCallbackCount.get(), "observe-only must never invoke simulationDistance callback");
        assertEquals(0, viewCallbackCount.get(), "observe-only must never invoke viewDistance callback");
        assertTrue(observed.degradeCount() >= 1L);
        assertTrue(observed.lastAdjustmentReason().startsWith("[observe-only]"), observed.lastAdjustmentReason());

        // Healthy window inside cooldown transitions to RECOVERING; past cooldown transitions back to NORMAL
        clock.addAndGet(20L * SEC);
        feedWindow(scaler, "world", 100, 14L * MS, bounds, new AtomicInteger(6), new AtomicInteger(8));
        assertEquals(SoraAdaptiveScaler.ScalerState.RECOVERING, scaler.getSnapshot("world").state());

        clock.addAndGet(30L * SEC);
        feedWindow(scaler, "world", 100, 14L * MS, bounds, new AtomicInteger(6), new AtomicInteger(8));
        assertEquals(SoraAdaptiveScaler.ScalerState.NORMAL, scaler.getSnapshot("world").state());
        assertEquals(1L, scaler.getSnapshot("world").recoverCount());
    }

    @Test
    void reloadingIntoObserveOnlyRestoresBaselineImmediately() {
        final AtomicLong clock = new AtomicLong(1_000L * SEC);
        final SoraAdaptiveScaler.Config activeCfg = SoraAdaptiveScaler.Config.defaults();
        final SoraAdaptiveScaler.WorldBounds bounds = activeCfg.resolveWorldBounds(5, 8);
        final SoraAdaptiveScaler scaler = new SoraAdaptiveScaler(activeCfg, clock::get);
        final AtomicInteger simDist = new AtomicInteger(5);
        final AtomicInteger viewDist = new AtomicInteger(8);

        // Degrade tracking + simDist in active mode
        for (int step = 0; step < 5; step++) {
            clock.addAndGet(11L * SEC);
            feedWindow(scaler, "world", 100, 46L * MS, bounds, simDist, viewDist);
        }
        assertEquals(0.65, scaler.getTrackingMultiplier("world"), 1e-4);
        assertEquals(4, simDist.get());
        assertEquals(SoraAdaptiveScaler.ScalerState.DEGRADED, scaler.getSnapshot("world").state());

        // Hot-reload into observe-only mode -> restores baseline state immediately
        final SoraAdaptiveScaler.Config observeCfg = activeCfg.withObserveOnly(true);
        scaler.updateConfig(observeCfg, w -> observeCfg.resolveWorldBounds(5, 8));
        final SoraAdaptiveScaler.ScalerSnapshot restored = scaler.getSnapshot("world");
        assertEquals(SoraAdaptiveScaler.ScalerState.NORMAL, restored.state());
        assertTrue(restored.observeOnly());
        assertEquals(1.0, scaler.getTrackingMultiplier("world"), 1e-4);
        assertEquals(5, restored.simulationDistance());
        assertEquals(8, restored.viewDistance());
    }
}
