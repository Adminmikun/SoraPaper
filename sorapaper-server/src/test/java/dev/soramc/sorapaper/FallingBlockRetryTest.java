/*
 * SoraPaper — High-Performance Paper 26.2 Fork
 * Copyright (C) 2026 SoraMC / Adminmikun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package dev.soramc.sorapaper;

import dev.soramc.sorapaper.perf.FallingBlockRetryHelper;
import me.samsuik.sakura.entity.FallingBlockColumnLimits;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.PriorityQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FallingBlockRetryTest {

    private record ScheduledRetry(BlockPos pos, int delayTicks) {
    }

    @Test
    void reschedulesCappedFallWithoutDuplicatingExistingTick() {
        final BlockPos pos = new BlockPos(4, 174, -2);
        final List<ScheduledRetry> scheduled = new ArrayList<>();

        // When chunk allows spawn, fall proceeds immediately and schedules nothing.
        assertTrue(FallingBlockRetryHelper.evaluateChunkCapOrReschedule(
            true, pos, false, (p, d) -> scheduled.add(new ScheduledRetry(p, d))
        ));
        assertTrue(scheduled.isEmpty());

        // When chunk cap is hit and no retry tick is scheduled yet -> schedules CHUNK_CAP_RETRY_DELAY_TICKS (4).
        assertFalse(FallingBlockRetryHelper.evaluateChunkCapOrReschedule(
            false, pos, false, (p, d) -> scheduled.add(new ScheduledRetry(p, d))
        ));
        assertEquals(1, scheduled.size());
        assertEquals(pos, scheduled.getFirst().pos());
        assertEquals(FallingBlockRetryHelper.CHUNK_CAP_RETRY_DELAY_TICKS, scheduled.getFirst().delayTicks());

        // If a retry tick is already scheduled on pos -> does NOT schedule duplicate tick.
        assertFalse(FallingBlockRetryHelper.evaluateChunkCapOrReschedule(
            false, pos, true, (p, d) -> scheduled.add(new ScheduledRetry(p, d))
        ));
        assertEquals(1, scheduled.size());
    }

    @Test
    void defersColumnBurstAboveOnlyWhenAboveIsFallingBlock() {
        final BlockPos pos = new BlockPos(0, 173, 0);
        final List<ScheduledRetry> scheduled = new ArrayList<>();

        // Below limit -> no throttle
        assertFalse(FallingBlockRetryHelper.evaluateColumnBurst(
            64, 63, pos, true, (p, d) -> scheduled.add(new ScheduledRetry(p, d))
        ));
        assertTrue(scheduled.isEmpty());

        // Disabled / limit <= 1 -> no throttle
        assertFalse(FallingBlockRetryHelper.evaluateColumnBurst(
            -1, 64, pos, true, (p, d) -> scheduled.add(new ScheduledRetry(p, d))
        ));
        assertTrue(scheduled.isEmpty());

        // At limit with non-falling block above (e.g. air or redstone) -> throttled, does not schedule above
        assertTrue(FallingBlockRetryHelper.evaluateColumnBurst(
            64, 64, pos, false, (p, d) -> scheduled.add(new ScheduledRetry(p, d))
        ));
        assertTrue(scheduled.isEmpty());

        // At limit with falling block above -> reschedules pos.above() by COLUMN_BURST_RETRY_DELAY_TICKS (2)
        assertTrue(FallingBlockRetryHelper.evaluateColumnBurst(
            64, 64, pos, true, (p, d) -> scheduled.add(new ScheduledRetry(p, d))
        ));
        assertEquals(1, scheduled.size());
        assertEquals(pos.above(), scheduled.getFirst().pos());
        assertEquals(FallingBlockRetryHelper.COLUMN_BURST_RETRY_DELAY_TICKS, scheduled.getFirst().delayTicks());
    }

    @Test
    void columnLimitsTrackSeventyBlockColumnAndResetCleanly() {
        final FallingBlockColumnLimits limits = new FallingBlockColumnLimits();
        for (int i = 0; i < 70; i++) {
            assertEquals(i + 1, limits.count(new BlockPos(0, 110 + i, 0)));
        }
        // Adjacent column is independent
        assertEquals(1, limits.count(new BlockPos(1, 110, 0)));
        // Non-contiguous Y jump resets column counter to 0
        assertEquals(0, limits.count(new BlockPos(0, 200, 0)));
        // Clear resets all columns
        limits.clear();
        assertEquals(1, limits.count(new BlockPos(0, 110, 0)));
    }

    @Test
    void seventyBlockSandColumnSettlesCompletelyUnderCap64WithZeroFloatingBlocks() {
        record PendingTick(int tick, int y) implements Comparable<PendingTick> {
            @Override
            public int compareTo(final PendingTick o) {
                int cmp = Integer.compare(this.tick, o.tick);
                return cmp != 0 ? cmp : Integer.compare(this.y, o.y);
            }
        }

        final int totalBlocks = 70;
        final int chunkCap = 64;
        final int fallDurationTicks = 8;

        final boolean[] stillSolid = new boolean[totalBlocks];
        final boolean[] hasPending = new boolean[totalBlocks];
        final PriorityQueue<PendingTick> blockTicks = new PriorityQueue<>();
        final PriorityQueue<Integer> landingTicks = new PriorityQueue<>();
        final FallingBlockColumnLimits columnLimits = new FallingBlockColumnLimits();

        // /fill schedules all 70 blocks for tick 2
        for (int i = 0; i < totalBlocks; i++) {
            stillSolid[i] = true;
            hasPending[i] = true;
            blockTicks.add(new PendingTick(2, i));
        }

        int landed = 0;
        int maxConcurrentFalling = 0;

        for (int tick = 0; tick < 200; tick++) {
            columnLimits.clear();
            while (!landingTicks.isEmpty() && landingTicks.peek() <= tick) {
                landingTicks.poll();
                landed++;
            }

            while (!blockTicks.isEmpty() && blockTicks.peek().tick() == tick) {
                final PendingTick pt = blockTicks.poll();
                final int idx = pt.y();
                hasPending[idx] = false;
                if (!stillSolid[idx]) {
                    continue;
                }
                // Block can only fall if nothing solid is directly beneath it
                if (idx > 0 && stillSolid[idx - 1]) {
                    continue;
                }

                final BlockPos pos = new BlockPos(0, 110 + idx, 0);
                final int currentTick = tick;
                final boolean allowed = FallingBlockRetryHelper.evaluateChunkCapOrReschedule(
                    landingTicks.size() < chunkCap,
                    pos,
                    hasPending[idx],
                    (p, delay) -> {
                        hasPending[idx] = true;
                        blockTicks.add(new PendingTick(currentTick + delay, idx));
                    }
                );
                if (!allowed) {
                    continue;
                }

                final int colCount = columnLimits.count(pos);
                final boolean hasAbove = idx + 1 < totalBlocks && stillSolid[idx + 1];
                FallingBlockRetryHelper.evaluateColumnBurst(
                    chunkCap,
                    colCount,
                    pos,
                    hasAbove,
                    (abovePos, delay) -> {
                        final int aboveIdx = idx + 1;
                        blockTicks.removeIf(t -> t.y() == aboveIdx);
                        hasPending[aboveIdx] = true;
                        blockTicks.add(new PendingTick(currentTick + delay, aboveIdx));
                    }
                );

                // Spawn falling entity & clear block -> triggers neighbor update on block above
                stillSolid[idx] = false;
                landingTicks.add(tick + fallDurationTicks);
                maxConcurrentFalling = Math.max(maxConcurrentFalling, landingTicks.size());
                if (hasAbove && !hasPending[idx + 1]) {
                    hasPending[idx + 1] = true;
                    blockTicks.add(new PendingTick(tick + 2, idx + 1));
                }
            }
        }

        assertEquals(totalBlocks, landed, "All 70 sand blocks must land cleanly with zero floating blocks");
        assertTrue(maxConcurrentFalling <= chunkCap, "Concurrent FallingBlockEntity count must never exceed cap 64");
        for (int i = 0; i < totalBlocks; i++) {
            assertFalse(stillSolid[i], "No sand block should remain suspended in air at index " + i);
        }
    }
}
