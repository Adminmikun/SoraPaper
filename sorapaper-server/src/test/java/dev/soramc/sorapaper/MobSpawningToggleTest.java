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
import dev.soramc.sorapaper.config.SoraWorldConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MobSpawningToggleTest {

    @AfterEach
    void tearDown() {
        System.clearProperty(SoraConfigBootstrap.CONFIG_PATH_PROPERTY);
        SoraWorldConfig.clearCacheForTesting();
        SoraConfigBootstrap.resetForTesting();
    }

    @Test
    void optimizeMobSpawningChunksDefaultsTrueAndCanBeDisabledForVanillaParity(@TempDir final Path tempDir) throws Exception {
        final Path defaultFile = tempDir.resolve("default-sorapaper.yml");
        assertTrue(SoraConfigBootstrap.loadFromPath(defaultFile, true));
        assertTrue(SoraConfigBootstrap.getBool("opt.optimize-mob-spawning-chunks", false),
            "Default generated config must enable opt.optimize-mob-spawning-chunks");
        assertTrue(SoraConfigBootstrap.defaultYamlContent().contains("optimize-mob-spawning-chunks: true"));

        final Path vanillaFile = tempDir.resolve("vanilla-spawn-sorapaper.yml");
        Files.writeString(vanillaFile, """
            config-version: 1
            opt:
              optimize-mob-spawning-chunks: false
            """, StandardCharsets.UTF_8);

        assertTrue(SoraConfigBootstrap.loadFromPath(vanillaFile, false));
        assertFalse(SoraConfigBootstrap.getBool("opt.optimize-mob-spawning-chunks", true),
            "Setting opt.optimize-mob-spawning-chunks: false must disable NatureSpawnChunkMap");
    }
}
