package dev.soramc.sorapaper.config;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class SoraStaticConfigInitTest {

    @AfterEach
    void tearDown() {
        System.clearProperty(SoraConfigBootstrap.CONFIG_PATH_PROPERTY);
        SoraWorldConfig.clearCacheForTesting();
        SoraConfigBootstrap.resetForTesting();
    }

    @Test
    void createsDefaultCommentedConfigAndMarksLoadedBeforeBootstrap(@TempDir final Path tempDir) {
        Path cfgFile = tempDir.resolve("config/sorapaper.yml");
        System.setProperty(SoraConfigBootstrap.CONFIG_PATH_PROPERTY, cfgFile.toString());
        SoraConfigBootstrap.resetForTesting();

        assertFalse(SoraConfigBootstrap.isLoaded());
        assertFalse(SoraConfigBootstrap.wasLoadedBeforeBootstrap());

        SoraConfigBootstrap.initBeforeMinecraftBootstrap();

        assertTrue(SoraConfigBootstrap.isLoaded());
        assertTrue(SoraConfigBootstrap.wasLoadedBeforeBootstrap());
        assertTrue(Files.exists(cfgFile), "Default sorapaper.yml must be generated on first boot");

        // Verify SoraMC-safe default values match implementation_plan.md
        SoraRuntimeConfig.Snapshot rt = SoraRuntimeConfig.get();
        assertEquals(SoraRuntimeConfig.DeploymentMode.PROXY, rt.deploymentMode());
        assertTrue(rt.isProxyMode());
        assertEquals("00000000-0000-0000-", rt.bedrockUuidPrefix());
        assertEquals(1, rt.moonriseIoThreads());
        assertEquals(2, rt.moonriseWorkerThreads());
        assertEquals(2, rt.nettyIoThreads());
        assertEquals(0, rt.hopperFullPushCooldownTicks());
        assertEquals("CALLER_RUNS", rt.asyncPathfindingRejectPolicy());
        assertEquals(8, rt.asyncPathfindingMinDistance());
        assertEquals(SoraRuntimeConfig.UnsafeReadPolicy.STRICT, rt.pwtUnsafeReadPolicy());
        assertTrue(rt.dabBlacklistedEntities().contains("minecraft:allay"));
        assertTrue(rt.dabExemptNamedAndPdcEntities());
        assertTrue(rt.dabDontEnableIfInWater());
        assertEquals(128, rt.chunkCapItemFrame());
        assertEquals(96, rt.chunkCapArmorStand());
        assertEquals(64, rt.chunkCapFallingBlock());
        assertEquals(-1, rt.chunkCapChest());
        assertEquals(-1, rt.chunkCapSign());
        assertEquals(-1, rt.chunkCapBanner());
        assertEquals(-1, rt.trackingRangePlayers());
        assertEquals(-1, rt.trackingRangeProjectiles());
        assertEquals(-1, rt.trackingRangeMonsters());
        assertEquals(-1, rt.trackingRangeAnimals());
        assertEquals(-1, rt.trackingRangeDisplay());
        assertEquals(32, rt.trackingRangeDecoration());
        assertEquals(28, rt.trackingRangeItems());
        assertTrue(rt.adaptiveScalerObserveOnly());
        assertEquals(65.0, rt.adaptiveScalerDegradeP99Mspt(), 1e-6);
        assertEquals(45.0, rt.adaptiveScalerRecoverP99Mspt(), 1e-6);
        assertFalse(rt.adaptiveSimDistEnabled());
        assertEquals(-1, rt.adaptiveSimDistMax());
        assertEquals(-1, rt.adaptiveViewDistMax());
        assertTrue(rt.diagnosticsEnabled());

        // Touch SoraStaticConfig to verify class initialization succeeds cleanly
        assertTrue(SoraStaticConfig.SKIP_DELTA_DISTANCE_CHECK);
        assertTrue(SoraStaticConfig.LITHIUM_SLEEPING_BLOCK_ENTITIES);
        assertTrue(SoraStaticConfig.OPTIMIZE_MOB_SPAWNING_CHUNKS);
        assertFalse(SoraStaticConfig.MUTABLE_BLOCKPOS_RANDOM_TICK);
        assertFalse(SoraStaticConfig.SIMD_VECTOR_API);
        assertTrue(SoraStaticConfig.NETWORK_PRIORITY_FLUSH);
        assertTrue(SoraStaticConfig.NETWORK_LAZY_EXECUTE_NON_FLUSH);
        assertFalse(SoraStaticConfig.NETWORK_IO_URING);
        assertFalse(SoraStaticConfig.ASYNC_ENTITY_TRACKER);
        assertFalse(SoraStaticConfig.PARALLEL_WORLD_TICKING);
        assertTrue(SoraStaticConfig.DIAGNOSTICS_CACHE_COUNTERS);
        assertEquals(32768, SoraStaticConfig.PATH_TYPE_CACHE_SIZE);

        // Verify io_uring safety fallback requires both use-native-transport=true AND compression=-1
        assertFalse(SoraRuntimeConfig.shouldEnableIoUring(false, true, -1));
        assertFalse(SoraRuntimeConfig.shouldEnableIoUring(true, false, -1));
        assertFalse(SoraRuntimeConfig.shouldEnableIoUring(true, true, 256));
        assertTrue(SoraRuntimeConfig.shouldEnableIoUring(true, true, -1));
    }

    @Test
    void enforcesCallerRunsAndReloadsRuntimeAndWorldOverrides(@TempDir final Path tempDir) throws Exception {
        Path cfgFile = tempDir.resolve("sorapaper.yml");
        Files.writeString(cfgFile, """
            config-version: 1
            deployment:
              mode: standalone
              bedrock-uuid-prefix: "00000000-0000-0000-"
            threads:
              moonrise-io: 0
              moonrise-worker: 0
              netty-io: 0
            opt:
              hopper-full-push-cooldown-ticks: 0
            ai:
              dab:
                start-distance: 16
                max-tick-freq: 0
            async:
              pathfinding:
                reject-policy: FLUSH_ALL
                min-async-distance: 10
            worlds:
              world_nether:
                opt:
                  hopper-full-push-cooldown-ticks: 4
                ai:
                  dab:
                    start-distance: 20
            """, StandardCharsets.UTF_8);

        SoraConfigBootstrap.loadFromPath(cfgFile, false);
        SoraRuntimeConfig.Snapshot rt = SoraRuntimeConfig.get();

        assertEquals(SoraRuntimeConfig.DeploymentMode.STANDALONE, rt.deploymentMode());
        assertTrue(rt.isStandaloneMode());
        assertEquals("CALLER_RUNS", rt.asyncPathfindingRejectPolicy(), "FLUSH_ALL must be rejected and coerced to CALLER_RUNS");
        assertEquals(1, rt.dabMaxTickFreq(), "max-tick-freq=0 must clamp to >= 1 to prevent division by zero");
        assertEquals(10, rt.asyncPathfindingMinDistance());
        assertEquals(100, rt.asyncPathfindingMinDistanceSquared());

        SoraWorldConfig overworld = SoraWorldConfig.forWorld("world");
        SoraWorldConfig nether = SoraWorldConfig.forWorld("world_nether");
        assertEquals(0, overworld.hopperFullPushCooldownTicks());
        assertEquals(16, overworld.dabStartDistance());
        assertEquals(4, nether.hopperFullPushCooldownTicks());
        assertEquals(20, nether.dabStartDistance());

        // Modify YAML and reload runtime values
        Files.writeString(cfgFile, """
            config-version: 1
            deployment:
              mode: proxy
            ai:
              dab:
                start-distance: 14
                max-tick-freq: 15
            """, StandardCharsets.UTF_8);

        assertTrue(SoraConfigBootstrap.reload(), "Valid YAML reload must return true");
        assertEquals(SoraRuntimeConfig.DeploymentMode.PROXY, SoraRuntimeConfig.get().deploymentMode());
        assertEquals(14, SoraRuntimeConfig.get().dabStartDistance());
        assertEquals(15, SoraRuntimeConfig.get().dabMaxTickFreq());
        assertEquals(14, overworld.dabStartDistance());
    }

    @Test
    void malformedYamlReloadPreservesLiveConfigAndSupportsDottedAndCaseInsensitiveWorldOverrides(@TempDir final Path tempDir) throws Exception {
        Path cfgFile = tempDir.resolve("sorapaper.yml");
        Files.writeString(cfgFile, """
            config-version: 1
            deployment:
              mode: standalone
            ai:
              dab:
                start-distance: 18
                max-tick-freq: 12
            worlds:
              world_arena:
                ai:
                  dab:
                    blacklisted-entities:
                      - minecraft:piglin
              "world.season1":
                opt:
                  hopper-full-push-cooldown-ticks: 6
                ai:
                  dab:
                    blacklisted-entities:
                      - minecraft:sniffer
            """, StandardCharsets.UTF_8);

        assertTrue(SoraConfigBootstrap.loadFromPath(cfgFile, false));
        assertEquals(18, SoraRuntimeConfig.get().dabStartDistance());
        assertEquals(12, SoraRuntimeConfig.get().dabMaxTickFreq());

        // Case-insensitive lookup for world_arena via mixed-case World_Arena
        SoraWorldConfig arena = SoraWorldConfig.forWorld("World_Arena");
        assertTrue(arena.dabBlacklistedEntities().contains("minecraft:piglin"));
        assertFalse(arena.dabBlacklistedEntities().contains("minecraft:allay"));

        // World name containing literal dots must resolve directly without splitting worldName on '.'
        SoraWorldConfig dotted = SoraWorldConfig.forWorld("world.season1");
        assertEquals(6, dotted.hopperFullPushCooldownTicks());
        assertTrue(dotted.dabBlacklistedEntities().contains("minecraft:sniffer"));
        assertFalse(dotted.dabBlacklistedEntities().contains("minecraft:allay"));

        // Eviction removes world entry so subsequent lookup builds a fresh instance
        SoraWorldConfig.evict("world.season1");
        assertNotSame(dotted, SoraWorldConfig.forWorld("world.season1"));

        // Corrupt the YAML file with a syntax error and reload -> MUST return false & preserve live values!
        Files.writeString(cfgFile, "ai:\n  dab:\n    start-distance: [unterminated\n", StandardCharsets.UTF_8);
        assertFalse(SoraConfigBootstrap.reload(), "Malformed YAML reload must return false");
        assertEquals(SoraRuntimeConfig.DeploymentMode.STANDALONE, SoraRuntimeConfig.get().deploymentMode(), "Live mode must be preserved");
        assertEquals(18, SoraRuntimeConfig.get().dabStartDistance(), "Live DAB start-distance must be preserved");
        assertEquals(12, SoraRuntimeConfig.get().dabMaxTickFreq(), "Live DAB max-tick-freq must be preserved");
        assertEquals(6, SoraWorldConfig.forWorld("world.season1").hopperFullPushCooldownTicks(), "Live world override must be preserved");

        // Non-mapping root (plain scalar) must also fail reload and preserve live config
        Files.writeString(cfgFile, "just-a-string-not-a-map\n", StandardCharsets.UTF_8);
        assertFalse(SoraConfigBootstrap.reload(), "Non-map YAML root must return false");
        assertEquals(18, SoraRuntimeConfig.get().dabStartDistance());
    }

    @Test
    void powerOfTwoClampingAndPhysicalCoreAutoSizingAreBounded() {
        assertEquals(4096, SoraConfigBootstrap.clampPowerOfTwo(100, 4096, 65536));
        assertEquals(4096, SoraConfigBootstrap.clampPowerOfTwo(4096, 4096, 65536));
        assertEquals(8192, SoraConfigBootstrap.clampPowerOfTwo(5000, 4096, 65536));
        assertEquals(32768, SoraConfigBootstrap.clampPowerOfTwo(32768, 4096, 65536));
        assertEquals(65536, SoraConfigBootstrap.clampPowerOfTwo(999999, 4096, 65536));

        // 7-thread Pterodactyl proxy host: no oversubscription
        int worker7 = SoraRuntimeConfig.resolveThreadCount(0, SoraRuntimeConfig.PoolRole.MOONRISE_WORKER, 7, SoraRuntimeConfig.DeploymentMode.PROXY);
        int netty7 = SoraRuntimeConfig.resolveThreadCount(0, SoraRuntimeConfig.PoolRole.NETTY_IO, 7, SoraRuntimeConfig.DeploymentMode.PROXY);
        assertTrue(worker7 >= 1 && worker7 <= 2, "Expected 1..2 moonrise workers on 7 vCPUs, got " + worker7);
        assertEquals(2, netty7);

        // 32-vCPU (16 physical core) standalone host: scales cleanly within caps
        int worker32 = SoraRuntimeConfig.resolveThreadCount(0, SoraRuntimeConfig.PoolRole.MOONRISE_WORKER, 32, SoraRuntimeConfig.DeploymentMode.STANDALONE);
        int netty32 = SoraRuntimeConfig.resolveThreadCount(0, SoraRuntimeConfig.PoolRole.NETTY_IO, 32, SoraRuntimeConfig.DeploymentMode.STANDALONE);
        int path32 = SoraRuntimeConfig.resolveThreadCount(0, SoraRuntimeConfig.PoolRole.ASYNC_PATHFINDING, 32, SoraRuntimeConfig.DeploymentMode.STANDALONE);
        assertEquals(4, worker32);
        assertEquals(8, netty32);
        assertEquals(4, path32);
    }

    @Test
    void omittedThreadKeysAutoSizeFromPhysicalCores(@TempDir final Path tempDir) throws Exception {
        Path cfgFile = tempDir.resolve("minimal.yml");
        Files.writeString(cfgFile, """
            config-version: 1
            deployment:
              mode: standalone
            """, StandardCharsets.UTF_8);

        assertTrue(SoraConfigBootstrap.loadFromPath(cfgFile, false));
        final SoraRuntimeConfig.Snapshot rt = SoraRuntimeConfig.get();
        final int procs = Runtime.getRuntime().availableProcessors();
        assertEquals(
            SoraRuntimeConfig.resolveThreadCount(0, SoraRuntimeConfig.PoolRole.MOONRISE_WORKER, procs, SoraRuntimeConfig.DeploymentMode.STANDALONE),
            rt.moonriseWorkerThreads(),
            "Omitted threads.moonrise-worker must default to 0 (auto-size)"
        );
        assertEquals(
            SoraRuntimeConfig.resolveThreadCount(0, SoraRuntimeConfig.PoolRole.NETTY_IO, procs, SoraRuntimeConfig.DeploymentMode.STANDALONE),
            rt.nettyIoThreads(),
            "Omitted threads.netty-io must default to 0 (auto-size)"
        );
    }
}
