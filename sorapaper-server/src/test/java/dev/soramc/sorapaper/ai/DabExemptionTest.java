package dev.soramc.sorapaper.ai;

import dev.soramc.sorapaper.config.SoraConfigBootstrap;
import dev.soramc.sorapaper.config.SoraWorldConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class DabExemptionTest {

    @AfterEach
    void tearDown() {
        SoraWorldConfig.clearCacheForTesting();
        SoraConfigBootstrap.resetForTesting();
    }

    @Test
    void allayIsDefaultBlacklistedAndNamedOrPdcEntitiesAreExempt(@TempDir final Path tempDir) {
        SoraConfigBootstrap.loadFromPath(tempDir.resolve("sorapaper.yml"), true);
        SoraWorldConfig worldCfg = SoraWorldConfig.forWorld("world");

        // Allay, Warden, Copper Golem, Creaking, and Breeze MUST be exempt by default (both short and namespaced forms)
        assertTrue(DabExemptionHelper.isEntityExempt("minecraft:allay", false, false, false, false, false, false, worldCfg));
        assertTrue(DabExemptionHelper.isEntityExempt("allay", false, false, false, false, false, false, worldCfg));
        assertTrue(DabExemptionHelper.isEntityExempt("minecraft:warden", false, false, false, false, false, false, worldCfg));
        assertTrue(DabExemptionHelper.isEntityExempt("minecraft:copper_golem", false, false, false, false, false, false, worldCfg));
        assertTrue(DabExemptionHelper.isEntityExempt("minecraft:creaking", false, false, false, false, false, false, worldCfg));
        assertTrue(DabExemptionHelper.isEntityExempt("minecraft:breeze", false, false, false, false, false, false, worldCfg));

        // Plain piglin/camel/armadillo without tags/name remain eligible for DAB
        assertFalse(DabExemptionHelper.isEntityExempt("minecraft:piglin", false, false, false, false, false, false, worldCfg));
        assertFalse(DabExemptionHelper.isEntityExempt("minecraft:camel", false, false, false, false, false, false, worldCfg));
        assertFalse(DabExemptionHelper.isEntityExempt("minecraft:armadillo", false, false, false, false, false, false, worldCfg));

        // Custom-named / foreign-PDC / scoreboard-tagged bosses (EliteMobs / MythicMobs / SoraPet) MUST be exempt
        assertTrue(DabExemptionHelper.isEntityExempt("minecraft:piglin", true, false, false, false, false, false, worldCfg));
        assertTrue(DabExemptionHelper.isEntityExempt("minecraft:camel", false, true, false, false, false, false, worldCfg));
        assertTrue(DabExemptionHelper.isEntityExempt("minecraft:armadillo", false, false, true, false, false, false, worldCfg));

        // Non-aquatic mob in water MUST be exempt when dont-enable-if-in-water=true; aquatic mob still eligible
        assertTrue(DabExemptionHelper.isEntityExempt("minecraft:piglin", false, false, false, true, false, false, worldCfg));
        assertFalse(DabExemptionHelper.isEntityExempt("minecraft:tadpole", false, false, false, true, true, false, worldCfg));

        // Explicit API exemption always wins
        assertTrue(DabExemptionHelper.isEntityExempt("minecraft:piglin", false, false, false, false, false, true, worldCfg));
    }

    @Test
    void defaultActivatedPriorityIsOneAndZeroMaxTickFreqNeverDividesByZero(@TempDir final Path tempDir) throws Exception {
        assertEquals(1, DabExemptionHelper.DEFAULT_ACTIVATED_PRIORITY);
        assertEquals(1, DabExemptionHelper.clampMaxTickFreq(0));
        assertEquals(1, DabExemptionHelper.clampMaxTickFreq(-5));
        assertEquals(20, DabExemptionHelper.clampMaxTickFreq(20));

        // Modulo guard must never throw ArithmeticException even if a caller passes 0 or negative
        assertTrue(DabExemptionHelper.shouldTickBrain(0, 0));
        assertTrue(DabExemptionHelper.shouldTickBrain(7, -1));
        assertTrue(DabExemptionHelper.shouldTickBrain(7, 1));
        assertTrue(DabExemptionHelper.shouldTickBrain(10, 5));
        assertFalse(DabExemptionHelper.shouldTickBrain(11, 5));

        Path cfgFile = tempDir.resolve("sorapaper.yml");
        Files.writeString(cfgFile, """
            ai:
              dab:
                start-distance: 12
                max-tick-freq: 0
                activation-dist-mod: 8
            """, StandardCharsets.UTF_8);
        SoraConfigBootstrap.loadFromPath(cfgFile, false);
        SoraWorldConfig.WorldSnapshot snap = SoraWorldConfig.forWorld("world").get();

        int prio = DabExemptionHelper.computeActivatedPriority(40.0 * 40.0, 1, false, snap);
        assertEquals(1, prio, "Clamped max-tick-freq=1 must produce activatedPriority=1");
    }

    @Test
    void distanceScalingUsesClosestPlayerGolfScore(@TempDir final Path tempDir) {
        SoraConfigBootstrap.loadFromPath(tempDir.resolve("sorapaper.yml"), true);
        SoraWorldConfig.WorldSnapshot snap = SoraWorldConfig.forWorld("world").get();

        // Within start-distance (12 blocks -> 144 sq): priority = 1
        assertEquals(1, DabExemptionHelper.computeActivatedPriority(100.0, 20, false, snap));
        assertEquals(1, DabExemptionHelper.computeActivatedPriority(144.0, 20, false, snap));

        // 32 blocks away -> 1024 >> 8 = 4
        int farPrio = DabExemptionHelper.computeActivatedPriority(32.0 * 32.0, 1, false, snap);
        assertEquals(4, farPrio);

        // Closer second player in same tick (alreadyResetThisTick = true) lowers golf score to 1
        int closerPrio = DabExemptionHelper.computeActivatedPriority(10.0 * 10.0, farPrio, true, snap);
        assertEquals(1, closerPrio);

        // Very distant mob (100 blocks -> 10000 >> 8 = 39) clamped to max-tick-freq = 20
        int cappedPrio = DabExemptionHelper.computeActivatedPriority(100.0 * 100.0, 1, false, snap);
        assertEquals(20, cappedPrio);
    }
}
