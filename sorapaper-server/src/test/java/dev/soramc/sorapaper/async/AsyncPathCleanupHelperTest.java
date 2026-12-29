/*
 * SoraPaper — High-Performance Paper 26.2 Fork
 * Copyright (C) 2026 SoraMC / Adminmikun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package dev.soramc.sorapaper.async;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.pathfinder.Node;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.PathfindingContext;
import net.minecraft.world.level.pathfinder.Target;
import org.dreeam.leaf.async.path.NodeEvaluatorCache;
import org.dreeam.leaf.async.path.NodeEvaluatorGenerator;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AsyncPathCleanupHelperTest {

    private static final class StubNodeEvaluator extends NodeEvaluator {
        final AtomicBoolean doneCalled = new AtomicBoolean(false);
        final AtomicBoolean clearNodesCalled = new AtomicBoolean(false);
        final boolean throwInDone;

        StubNodeEvaluator(final boolean throwInDone) {
            this.throwInDone = throwInDone;
        }

        @Override
        public void done() {
            this.doneCalled.set(true);
            if (this.throwInDone) {
                throw new IllegalStateException("simulated done() error on half-initialized evaluator");
            }
            super.done();
        }

        @Override
        public void clearNodes() {
            this.clearNodesCalled.set(true);
            super.clearNodes();
        }

        @Override
        public Node getStart() {
            return null;
        }

        @Override
        public Target getTarget(final double x, final double y, final double z) {
            return null;
        }

        @Override
        public int getNeighbors(final Node[] neighbors, final Node pos) {
            return 0;
        }

        @Override
        public PathType getPathTypeOfMob(final PathfindingContext context, final int x, final int y, final int z, final Mob mob) {
            return PathType.OPEN;
        }

        @Override
        public PathType getPathType(final PathfindingContext context, final int x, final int y, final int z) {
            return PathType.OPEN;
        }
    }

    @Test
    void discardBrokenEvaluatorCallsDoneClearNodesAndRemovesFromCacheWithoutPooling() {
        final AtomicInteger generated = new AtomicInteger(0);
        final NodeEvaluatorGenerator generator = features -> {
            generated.incrementAndGet();
            return new StubNodeEvaluator(false);
        };
        final StubNodeEvaluator template = new StubNodeEvaluator(false);

        final StubNodeEvaluator taken = (StubNodeEvaluator) NodeEvaluatorCache.takeNodeEvaluator(generator, template);
        assertEquals(1, generated.get());

        // Simulate early failure in prepare()/leaf$prepareAsync()/getTarget():
        // MUST call done(), clearNodes(), and removeNodeEvaluator (NEVER return broken instance to pool!)
        AsyncPathCleanupHelper.discardBrokenEvaluator(taken);

        assertTrue(taken.doneCalled.get(), "done() must be invoked to clear context/mob references");
        assertTrue(taken.clearNodesCalled.get(), "clearNodes() must be invoked to clear partial nodes");

        // Next take MUST generate a fresh instance instead of reusing the discarded half-initialized one!
        final StubNodeEvaluator next = (StubNodeEvaluator) NodeEvaluatorCache.takeNodeEvaluator(generator, template);
        try {
            assertNotSame(taken, next, "Discarded broken evaluator must NOT be returned to the pool");
            assertEquals(2, generated.get());
        } finally {
            NodeEvaluatorCache.removeNodeEvaluator(next);
        }
    }

    @Test
    void discardBrokenEvaluatorStillRemovesFromCacheEvenIfDoneThrows() {
        final NodeEvaluatorGenerator generator = features -> new StubNodeEvaluator(true);
        final StubNodeEvaluator template = new StubNodeEvaluator(false);
        final StubNodeEvaluator broken = (StubNodeEvaluator) NodeEvaluatorCache.takeNodeEvaluator(generator, template);

        // Even when done() throws on a half-initialized evaluator, clearNodes() & removeNodeEvaluator must still run
        AsyncPathCleanupHelper.discardBrokenEvaluator(broken);
        assertTrue(broken.doneCalled.get());
        assertTrue(broken.clearNodesCalled.get());

        // Verify pool stayed clean by taking & returning a healthy evaluator
        final NodeEvaluator fresh = NodeEvaluatorCache.takeNodeEvaluator(generator, template);
        assertNotSame(broken, fresh);
        NodeEvaluatorCache.returnNodeEvaluator(fresh);
        final NodeEvaluator pooled = NodeEvaluatorCache.takeNodeEvaluator(generator, template);
        try {
            assertSame(fresh, pooled, "Healthy returned evaluator should still pool normally");
        } finally {
            NodeEvaluatorCache.removeNodeEvaluator(pooled);
        }
    }

    @Test
    void snapshotsImmutableStartPosAndCompactEntityDescriptorOnMainThread() {
        final BlockPos.MutableBlockPos mutable = new BlockPos.MutableBlockPos(12, 64, -34);
        final BlockPos snapshotPos = AsyncPathCleanupHelper.snapshotStartPos(mutable);
        final String desc = AsyncPathCleanupHelper.formatEntitySnapshot("minecraft:zombie", 42, snapshotPos);

        // Mutating original BlockPos after main-thread snapshot must NOT affect captured fallback BlockPos
        mutable.set(999, 1, 999);
        assertEquals(new BlockPos(12, 64, -34), snapshotPos);
        assertEquals("minecraft:zombie#42@(12,64,-34)", desc);
    }
}
