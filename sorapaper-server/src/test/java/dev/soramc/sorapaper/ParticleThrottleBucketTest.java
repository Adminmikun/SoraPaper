/*
 * SoraPaper — High-Performance Paper 26.2 Fork
 * Copyright (C) 2026 SoraMC / Adminmikun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package dev.soramc.sorapaper;

import dev.soramc.sorapaper.network.BedrockDetector;
import dev.soramc.sorapaper.perf.ParticleThrottleBucket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ParticleThrottleBucketTest {

    @AfterEach
    void restoreBedrockPrefix() {
        BedrockDetector.configure(BedrockDetector.DEFAULT_FLOODGATE_PREFIX);
    }

    @Test
    void preservesFullFidelityUnder16Blocks() {
        final ParticleThrottleBucket bucket = new ParticleThrottleBucket();
        final ParticleThrottleBucket.Config cfg = ParticleThrottleBucket.Config.defaults();

        // 10 blocks away (distSq = 100 < 256): never shrunk or dropped even beyond budget.
        assertEquals(50, bucket.evaluate(1L, 100.0, 50, "minecraft:flame", false, cfg));
        assertEquals(50, bucket.evaluate(1L, 100.0, 50, "minecraft:flame", false, cfg));
        assertEquals(0, bucket.getRemainingBudget());
    }

    @Test
    void scalesCountProportionallyBetween16And32BlocksWhileKeepingTelegraphsVisible() {
        final ParticleThrottleBucket bucket = new ParticleThrottleBucket();
        final ParticleThrottleBucket.Config cfg = ParticleThrottleBucket.Config.defaults();

        // 24 blocks away (midpoint of 16..32): factor = 0.625 -> 20 * 0.625 = 13 (rounded)
        final int scaled = bucket.evaluate(10L, 24.0 * 24.0, 20, "minecraft:crit", false, cfg);
        assertEquals(13, scaled);

        // Single-particle boss telegraph at 31 blocks must stay >= 1 while budget remains.
        final int telegraph = bucket.evaluate(10L, 31.0 * 31.0, 1, "minecraft:end_rod", false, cfg);
        assertEquals(1, telegraph);

        // Directional/colored count==0 packet stays 0 when allowed.
        final int directional = bucket.evaluate(10L, 24.0 * 24.0, 0, "minecraft:dust", false, cfg);
        assertEquals(0, directional);
    }

    @Test
    void enforcesHardCapBeyond32BlocksWithStricterBedrockBudgetViaFloodgateUuid() {
        final ParticleThrottleBucket.Config cfg = ParticleThrottleBucket.Config.defaults();
        final UUID javaUuid = UUID.fromString("8667ba71-b85a-4004-af54-457a9734eed7");
        final UUID bedrockUuid = UUID.fromString("00000000-0000-0000-0009-01f3a8c4e912");
        final double distSqFar = 40.0 * 40.0; // > 32 blocks

        final ParticleThrottleBucket javaBucket = new ParticleThrottleBucket();
        assertEquals(60, javaBucket.evaluate(5L, distSqFar, 100, "minecraft:smoke", javaUuid, cfg));
        assertEquals(ParticleThrottleBucket.DECISION_DROP, javaBucket.evaluate(5L, distSqFar, 10, "minecraft:smoke", javaUuid, cfg));

        // Next tick resets budget cleanly.
        assertEquals(15, javaBucket.evaluate(6L, distSqFar, 15, "minecraft:smoke", javaUuid, cfg));

        final ParticleThrottleBucket bedrockBucket = new ParticleThrottleBucket();
        assertEquals(30, bedrockBucket.evaluate(5L, distSqFar, 100, "minecraft:smoke", bedrockUuid, cfg));
        assertEquals(ParticleThrottleBucket.DECISION_DROP, bedrockBucket.evaluate(5L, distSqFar, 5, "minecraft:smoke", bedrockUuid, cfg));
    }

    @Test
    void neverThrottlesExemptParticlesEvenFarAwayWithZeroRemainingBudget() {
        final ParticleThrottleBucket bucket = new ParticleThrottleBucket();
        final ParticleThrottleBucket.Config cfg = ParticleThrottleBucket.Config.defaults();
        final double distSqFar = 48.0 * 48.0;

        // Exhaust Bedrock budget completely first.
        assertEquals(30, bucket.evaluate(20L, distSqFar, 100, "minecraft:flame", true, cfg));
        assertEquals(ParticleThrottleBucket.DECISION_DROP, bucket.evaluate(20L, distSqFar, 5, "minecraft:flame", true, cfg));

        // Exempt particles still pass unmodified (both with and without minecraft: namespace).
        assertEquals(80, bucket.evaluate(20L, distSqFar, 80, "minecraft:dragon_breath", true, cfg));
        assertEquals(40, bucket.evaluate(20L, distSqFar, 40, "sonic_boom", true, cfg));
        assertTrue(cfg.isExempt("MINECRAFT:SONIC_BOOM"));
    }

    @Test
    void concurrentEvaluateNeverProducesNegativeCountOrExceedsBudget() throws Exception {
        final ParticleThrottleBucket bucket = new ParticleThrottleBucket();
        final ParticleThrottleBucket.Config cfg = ParticleThrottleBucket.Config.defaults(); // java max = 60
        final double distSqFar = 40.0 * 40.0;
        final int threads = 8;
        final int callsPerThread = 50;

        final java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        final java.util.concurrent.CountDownLatch startGate = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicInteger totalAllowed = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger invalidReturn = new java.util.concurrent.atomic.AtomicInteger();
        try {
            final java.util.List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>(threads);
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    try {
                        startGate.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    for (int i = 0; i < callsPerThread; i++) {
                        final int res = bucket.evaluate(99L, distSqFar, 7, "minecraft:flame", false, cfg);
                        if (res == ParticleThrottleBucket.DECISION_DROP) {
                            continue;
                        }
                        if (res <= 0) {
                            invalidReturn.incrementAndGet();
                        } else {
                            totalAllowed.addAndGet(res);
                        }
                    }
                }));
            }
            startGate.countDown();
            for (java.util.concurrent.Future<?> f : futures) {
                f.get();
            }
            assertEquals(0, invalidReturn.get());
            assertEquals(60, totalAllowed.get());
            assertTrue(bucket.getRemainingBudget() >= 0);
        } finally {
            pool.shutdownNow();
        }
    }
}
