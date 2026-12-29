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
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import org.dreeam.leaf.async.path.NodeEvaluatorCache;

/**
 * Cleanup and main-thread snapshot helpers for async pathfinding in {@code PathFinder}.
 */
public final class AsyncPathCleanupHelper {

    private AsyncPathCleanupHelper() {
    }

    /**
     * Releases resources from a pooled {@link NodeEvaluator} whose main-thread preparation failed
     * before an {@code AsyncPath} was constructed, discarding it from {@link NodeEvaluatorCache}
     * rather than returning a half-initialized evaluator back into the shared pool.
     */
    public static void discardBrokenEvaluator(final NodeEvaluator evaluator) {
        if (evaluator == null) {
            return;
        }
        try {
            evaluator.done();
        } catch (Throwable ignored) {
            // Preserve root exception; still clear nodes and detach from cache map.
        }
        try {
            evaluator.clearNodes();
        } catch (Throwable ignored) {
            // Preserve root exception; still detach from cache map.
        }
        NodeEvaluatorCache.removeNodeEvaluator(evaluator);
    }

    /**
     * Captures an immutable copy of an entity's starting {@link BlockPos} on the main thread so
     * worker-thread error fallbacks never read mutable {@code Entity} state off-thread.
     */
    public static BlockPos snapshotStartPos(final BlockPos entityPos) {
        return entityPos.immutable();
    }

    /**
     * Formats a compact, immutable entity identifier on the main thread for worker-thread error
     * logging without invoking {@code Entity#toString()} off-thread.
     */
    public static String formatEntitySnapshot(final String entityTypeKey, final int entityId, final BlockPos startPos) {
        return entityTypeKey + "#" + entityId + "@(" + startPos.getX() + "," + startPos.getY() + "," + startPos.getZ() + ")";
    }
}
