/*
 * SoraPaper — High-Performance Paper 26.2 Fork
 * Copyright (C) 2026 SoraMC / Adminmikun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package dev.soramc.sorapaper;

import dev.soramc.sorapaper.perf.ChunkDrawCallCaps;
import dev.soramc.sorapaper.perf.ChunkDrawCallCaps.CapType;
import dev.soramc.sorapaper.perf.ChunkDrawCallCaps.Limits;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChunkDrawCallCapsTest {

    @Test
    void enforcesEntityCapsWhileLeavingBlockEntityCapsDisabledByDefault() {
        final Limits defaults = Limits.defaults(); // 96, 96, 64, -1, -1, -1, exemptForeignPdc=true

        assertFalse(ChunkDrawCallCaps.shouldBlock(CapType.ITEM_FRAME, 95, false, false, defaults));
        assertTrue(ChunkDrawCallCaps.shouldBlock(CapType.ITEM_FRAME, 96, false, false, defaults));

        assertFalse(ChunkDrawCallCaps.shouldBlock(CapType.ARMOR_STAND, 95, false, false, defaults));
        assertTrue(ChunkDrawCallCaps.shouldBlock(CapType.ARMOR_STAND, 96, false, false, defaults));

        assertFalse(ChunkDrawCallCaps.shouldBlock(CapType.FALLING_BLOCK, 63, false, false, defaults));
        assertTrue(ChunkDrawCallCaps.shouldBlock(CapType.FALLING_BLOCK, 64, false, false, defaults));

        // BlockEntity caps default to -1 (disabled) to protect survival storage halls & Litematica.
        assertFalse(ChunkDrawCallCaps.shouldBlock(CapType.CHEST, 500, false, false, defaults));
        assertFalse(ChunkDrawCallCaps.shouldBlock(CapType.SIGN, 500, false, false, defaults));
        assertFalse(ChunkDrawCallCaps.shouldBlock(CapType.BANNER, 500, false, false, defaults));
    }

    @Test
    void respectsForeignPdcExemptionAndBypassPermission() {
        final Limits limits = new Limits(64, 64, 32, 128, 64, 64, true);

        assertFalse(ChunkDrawCallCaps.shouldBlock(CapType.ARMOR_STAND, 200, false, true, limits));
        assertFalse(ChunkDrawCallCaps.shouldBlock(CapType.ITEM_FRAME, 200, true, false, limits));
        assertTrue(ChunkDrawCallCaps.shouldBlock(CapType.CHEST, 128, false, false, limits));
        assertFalse(ChunkDrawCallCaps.shouldBlock(CapType.CHEST, 128, true, false, limits));
    }
}
