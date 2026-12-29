/*
 * SoraPaper — High-Performance Paper 26.2 Fork
 * Copyright (C) 2026 SoraMC / Adminmikun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package dev.soramc.sorapaper;

import dev.soramc.sorapaper.config.SoraConfigBootstrap;
import dev.soramc.sorapaper.config.SoraRuntimeConfig;
import dev.soramc.sorapaper.config.SoraWorldConfig;
import net.caffeinemc.mods.lithium.common.block.entity.SleepingBlockEntity;
import net.caffeinemc.mods.lithium.common.hopper.ComparatorUpdatePattern;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class HopperVanillaParityTest {

    @AfterEach
    void tearDown() {
        System.clearProperty(SoraConfigBootstrap.CONFIG_PATH_PROPERTY);
        SoraWorldConfig.clearCacheForTesting();
        SoraConfigBootstrap.resetForTesting();
    }

    @Test
    void sleepingBlockEntitySentinelHasNullPosAndSafeNoopTick() {
        final TickingBlockEntity sentinel = SleepingBlockEntity.SLEEPING_BLOCK_ENTITY_TICKER;
        assertNotNull(sentinel);
        // Level.java.patch guards tickerPos == null specifically for this Lithium sentinel!
        assertNull(sentinel.getPos(), "Sleeping ticker sentinel returns null pos so Level chunk-cache check must guard null");
        assertFalse(sentinel.isRemoved(), "Sleeping ticker must never self-remove from blockEntityTickers");
        assertEquals("<lithium_sleeping>", sentinel.getType());
        assertDoesNotThrow(sentinel::tick);
    }

    @Test
    void defaultHopperFullPushCooldownIsZeroForVanillaImpulseSvSorterParity(@TempDir final Path tempDir) {
        final Path cfgFile = tempDir.resolve("config/sorapaper.yml");
        System.setProperty(SoraConfigBootstrap.CONFIG_PATH_PROPERTY, cfgFile.toString());
        SoraConfigBootstrap.resetForTesting();
        SoraConfigBootstrap.initBeforeMinecraftBootstrap();

        assertEquals(0, SoraRuntimeConfig.get().hopperFullPushCooldownTicks());
        assertEquals(0, SoraWorldConfig.forWorld("world").hopperFullPushCooldownTicks());
        assertEquals(0, SoraWorldConfig.forWorld("world_nether").hopperFullPushCooldownTicks());
    }

    @Test
    void negativeHopperPushCooldownClampsToZeroWhilePositivePerWorldOverrideApplies(@TempDir final Path tempDir) throws Exception {
        final Path cfgFile = tempDir.resolve("sorapaper.yml");
        Files.writeString(cfgFile, """
            config-version: 1
            opt:
              hopper-full-push-cooldown-ticks: -5
            worlds:
              world_farm:
                opt:
                  hopper-full-push-cooldown-ticks: 4
            """, StandardCharsets.UTF_8);

        SoraConfigBootstrap.loadFromPath(cfgFile, false);
        assertEquals(0, SoraRuntimeConfig.get().hopperFullPushCooldownTicks());
        assertEquals(0, SoraWorldConfig.forWorld("world").hopperFullPushCooldownTicks());
        assertEquals(4, SoraWorldConfig.forWorld("world_farm").hopperFullPushCooldownTicks());
    }

    @Test
    void lithiumComparatorUpdatePatternsPreserveRedstoneSignalSemantics() {
        assertEquals(ComparatorUpdatePattern.UPDATE, ComparatorUpdatePattern.NO_UPDATE.thenUpdate());
        assertEquals(ComparatorUpdatePattern.DECREMENT_UPDATE_INCREMENT_UPDATE, ComparatorUpdatePattern.NO_UPDATE.thenDecrementUpdateIncrementUpdate());
        assertEquals(ComparatorUpdatePattern.UPDATE_DECREMENT_UPDATE_INCREMENT_UPDATE, ComparatorUpdatePattern.UPDATE.thenDecrementUpdateIncrementUpdate());
        assertEquals(ComparatorUpdatePattern.UPDATE, ComparatorUpdatePattern.UPDATE.thenUpdate());
        assertFalse(ComparatorUpdatePattern.DECREMENT_UPDATE_INCREMENT_UPDATE.isChainable());
        assertFalse(ComparatorUpdatePattern.UPDATE_DECREMENT_UPDATE_INCREMENT_UPDATE.isChainable());
    }
}
