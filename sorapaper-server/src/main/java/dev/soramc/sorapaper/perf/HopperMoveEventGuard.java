/*
 * SoraPaper — High-Performance Paper 26.2 Fork
 * Copyright (C) 2026 SoraMC / Adminmikun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package dev.soramc.sorapaper.perf;

import org.jspecify.annotations.Nullable;

import java.util.function.Function;
import java.util.function.ObjIntConsumer;
import java.util.function.ToIntFunction;

/**
 * Runtime guards for {@code HopperBlockEntity#lithiumInsert} and {@code lithiumExtract} around
 * Bukkit {@code InventoryMoveItemEvent} handling.
 */
public final class HopperMoveEventGuard {

    private HopperMoveEventGuard() {
    }

    /**
     * Temporarily sets a stack's count to {@code 1} for {@code InventoryMoveItemEvent} mirroring
     * and guarantees restoring the original count in {@code finally} even if a plugin listener
     * throws an exception.
     */
    public static <S, R> @Nullable R invokeWithSingleCount(
        final S stack,
        final ToIntFunction<S> getCount,
        final ObjIntConsumer<S> setCount,
        final Function<S, @Nullable R> eventInvoker
    ) {
        final int originalCount = getCount.applyAsInt(stack);
        setCount.accept(stack, 1);
        try {
            return eventInvoker.apply(stack);
        } finally {
            setCount.accept(stack, originalCount);
        }
    }

    /**
     * Computes the dedicated full-container push cooldown ticks. A push cancelled by a plugin
     * {@code InventoryMoveItemEvent} listener must never be treated as a full target container.
     */
    public static int resolveFullPushCooldownTicks(
        final boolean cancelledByEvent,
        final int occupiedSlots,
        final int configuredCooldownTicks
    ) {
        if (cancelledByEvent || occupiedSlots <= 0 || configuredCooldownTicks <= 0) {
            return 0;
        }
        return configuredCooldownTicks;
    }

    /**
     * Returns {@code true} only when failed push modCounts may be cached (i.e., destination was
     * genuinely unable to accept items rather than blocked by a cancelled plugin event).
     */
    public static boolean shouldCacheFailedPushModCount(final boolean cancelledByEvent) {
        return !cancelledByEvent;
    }

    /**
     * Runtime replacement for {@code assert !takenItem.isEmpty()} (which is inactive on production
     * JVMs without {@code -ea}): safely skips to the next slot when {@code removeItem} returned empty.
     */
    public static boolean shouldSkipEmptyTakenStack(final boolean takenItemIsEmpty) {
        return takenItemIsEmpty;
    }
}
