/*
 * SoraPaper — High-Performance Paper 26.2 Fork
 * Copyright (C) 2026 SoraMC / Adminmikun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package dev.soramc.sorapaper.perf;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Fallable;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.ScaffoldingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/**
 * Throttling and tick-rescheduling helper for {@code FallingBlockEntity#fall}.
 *
 * <p>When a chunk temporarily exceeds {@code fps.chunk-caps.falling-block} concurrent falling
 * entities (or a single vertical column bursts past its per-tick limit), this helper reschedules
 * a delayed block tick instead of silently dropping the fall permanently — protecting client FPS
 * against sand/gravel lag machines while guaranteeing zero permanently floating blocks.</p>
 */
public final class FallingBlockRetryHelper {

    /** Retry delay (ticks) when the chunk's concurrent FallingBlockEntity cap is reached. */
    public static final int CHUNK_CAP_RETRY_DELAY_TICKS = 4;

    /** Retry delay (ticks) when a single vertical falling-block column hits its per-tick burst cap. */
    public static final int COLUMN_BURST_RETRY_DELAY_TICKS = 2;

    @FunctionalInterface
    public interface TickScheduler {
        void schedule(BlockPos pos, int delayTicks);
    }

    private FallingBlockRetryHelper() {
    }

    /**
     * Schedules a delayed retry tick on {@code pos} when spawning a {@code FallingBlockEntity}
     * was deferred by the per-chunk draw-call cap.
     */
    public static void rescheduleDeferredFall(
        final ServerLevel serverLevel,
        final BlockPos pos,
        final BlockState state
    ) {
        final Block block = state.getBlock();
        if (!serverLevel.getBlockTicks().hasScheduledTick(pos, block)) {
            serverLevel.scheduleTick(pos, block, CHUNK_CAP_RETRY_DELAY_TICKS);
        }
    }

    /**
     * Throttles a tall vertical column of falling blocks by deferring the immediate next tick of
     * {@code pos.above()} by {@link #COLUMN_BURST_RETRY_DELAY_TICKS} instead of permanently
     * clearing it, so tall sand/gravel/suspicious-sand/scaffolding columns settle in smooth waves
     * without floating mid-air and without touching unrelated redstone ticks on top of the column.
     */
    public static void deferColumnAbove(
        final ServerLevel serverLevel,
        final BlockPos pos
    ) {
        final BlockPos abovePos = pos.above();
        final BlockState aboveState = serverLevel.getBlockState(abovePos);
        final Block aboveBlock = aboveState.getBlock();
        if (aboveBlock instanceof FallingBlock || aboveBlock instanceof Fallable || aboveBlock instanceof ScaffoldingBlock) {
            serverLevel.getBlockTicks().clearArea(new BoundingBox(abovePos));
            serverLevel.scheduleTick(abovePos, aboveBlock, COLUMN_BURST_RETRY_DELAY_TICKS);
        }
    }

    /**
     * Pure decision helper for unit testing: returns {@code true} if the fall should proceed now,
     * or {@code false} after invoking {@code scheduler} with {@link #CHUNK_CAP_RETRY_DELAY_TICKS}
     * when the chunk cap has been reached.
     */
    public static boolean evaluateChunkCapOrReschedule(
        final boolean chunkAllowsSpawn,
        final BlockPos pos,
        final boolean alreadyScheduled,
        final TickScheduler scheduler
    ) {
        if (chunkAllowsSpawn) {
            return true;
        }
        if (!alreadyScheduled) {
            scheduler.schedule(pos, CHUNK_CAP_RETRY_DELAY_TICKS);
        }
        return false;
    }

    /**
     * Pure decision helper for unit testing vertical column burst throttling: when
     * {@code columnCount >= fallingLimit} and the block above is a falling block, reschedules
     * {@code pos.above()} by {@link #COLUMN_BURST_RETRY_DELAY_TICKS}.
     */
    public static boolean evaluateColumnBurst(
        final int fallingLimit,
        final int columnCount,
        final BlockPos pos,
        final boolean aboveIsFallingBlock,
        final TickScheduler scheduler
    ) {
        if (fallingLimit <= 1 || columnCount < fallingLimit) {
            return false;
        }
        if (aboveIsFallingBlock) {
            scheduler.schedule(pos.above(), COLUMN_BURST_RETRY_DELAY_TICKS);
        }
        return true;
    }
}
