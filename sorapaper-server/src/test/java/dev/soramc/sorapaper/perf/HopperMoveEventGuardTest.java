/*
 * SoraPaper — High-Performance Paper 26.2 Fork
 * Copyright (C) 2026 SoraMC / Adminmikun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package dev.soramc.sorapaper.perf;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HopperMoveEventGuardTest {

    @Test
    void restoresOriginalStackCountEvenWhenEventListenerThrows() {
        final AtomicInteger stackCount = new AtomicInteger(64);
        final AtomicInteger observedCountDuringEvent = new AtomicInteger(-1);

        final RuntimeException thrown = assertThrows(RuntimeException.class, () ->
            HopperMoveEventGuard.invokeWithSingleCount(
                stackCount,
                AtomicInteger::get,
                AtomicInteger::set,
                s -> {
                    observedCountDuringEvent.set(s.get());
                    throw new RuntimeException("buggy plugin InventoryMoveItemEvent listener");
                }
            )
        );

        assertEquals("buggy plugin InventoryMoveItemEvent listener", thrown.getMessage());
        assertEquals(1, observedCountDuringEvent.get(), "Event mirror must see count=1 during callback");
        assertEquals(64, stackCount.get(), "try/finally MUST restore original stack count after listener exception");
    }

    @Test
    void restoresOriginalStackCountOnCancelledAndAllowedMoveEvents() {
        final AtomicInteger stackCount = new AtomicInteger(17);

        // Cancelled move event returns null, stack count restored to 17
        final String cancelled = HopperMoveEventGuard.invokeWithSingleCount(
            stackCount, AtomicInteger::get, AtomicInteger::set, s -> {
                assertEquals(1, s.get());
                return null;
            }
        );
        assertNull(cancelled);
        assertEquals(17, stackCount.get());

        // Allowed move event returns replacement, stack count restored to 17
        final String replaced = HopperMoveEventGuard.invokeWithSingleCount(
            stackCount, AtomicInteger::get, AtomicInteger::set, s -> {
                assertEquals(1, s.get());
                return "replacement-item";
            }
        );
        assertEquals("replacement-item", replaced);
        assertEquals(17, stackCount.get());
    }

    @Test
    void cancelledPushEventNeverTriggersFullContainerPushCooldownOrModCountCache() {
        // When event cancels push: MUST skip sorapaper$pushCooldown and MUST NOT cache modCount as "target full"
        assertEquals(0, HopperMoveEventGuard.resolveFullPushCooldownTicks(true, 5, 4));
        assertFalse(HopperMoveEventGuard.shouldCacheFailedPushModCount(true));

        // When target container is genuinely full (not cancelled): applies configured cooldown & caches modCount
        assertEquals(4, HopperMoveEventGuard.resolveFullPushCooldownTicks(false, 5, 4));
        assertEquals(0, HopperMoveEventGuard.resolveFullPushCooldownTicks(false, 0, 4));
        assertEquals(0, HopperMoveEventGuard.resolveFullPushCooldownTicks(false, 5, 0));
        assertTrue(HopperMoveEventGuard.shouldCacheFailedPushModCount(false));
    }

    @Test
    void emptyExtractedStackGuardSkipsSlotWithoutAssertionError() {
        assertTrue(HopperMoveEventGuard.shouldSkipEmptyTakenStack(true),
            "Empty stack returned by from.removeItem(fromSlot, 1) must be skipped safely even without -ea");
        assertFalse(HopperMoveEventGuard.shouldSkipEmptyTakenStack(false));
    }
}
