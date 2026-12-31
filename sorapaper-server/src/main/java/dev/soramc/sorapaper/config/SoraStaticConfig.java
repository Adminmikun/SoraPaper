package dev.soramc.sorapaper.config;

/**
 * Zero-overhead {@code public static final} configuration toggles for hot paths and startup-only
 * async subsystems.
 *
 * <p>Because every field here is {@code static final} and initialized once before
 * {@code Bootstrap.bootStrap()}, HotSpot C2 JIT performs constant folding and dead-branch
 * elimination in per-entity / per-block / per-packet loops.</p>
 */
public final class SoraStaticConfig {
    // Layer 1: Hot paths, zero-allocation & SIMD
    public static final boolean SKIP_DELTA_DISTANCE_CHECK;
    public static final boolean LITHIUM_SLEEPING_BLOCK_ENTITIES;
    public static final boolean MUTABLE_BLOCKPOS_RANDOM_TICK;
    public static final boolean C2ME_DENSITY_COMPILER;
    public static final boolean FASTER_RANDOM;
    public static final boolean FASTER_RANDOM_WORLDGEN;
    public static final boolean SIMD_VECTOR_API;
    public static final int PATH_TYPE_CACHE_SIZE;

    // Layer 2: AI & offloading
    public static final boolean DAB_ENABLED;
    public static final boolean ASYNC_MOB_SPAWNING;
    public static final boolean OPTIMIZE_MOB_SPAWNING_CHUNKS;
    public static final boolean ASYNC_PATHFINDING;

    // Layer 4 & Section 5: Network & FPS protection
    public static final boolean NETWORK_PRIORITY_FLUSH;
    public static final boolean NETWORK_LAZY_EXECUTE_NON_FLUSH;
    public static final boolean NETWORK_IO_URING;
    public static final boolean SAFE_REDUCE_USELESS_PACKETS;

    // Layer 3: Heavy multithreading (opt-in, default false)
    public static final boolean ASYNC_ENTITY_TRACKER;
    public static final boolean PARALLEL_WORLD_TICKING;

    // Diagnostics telemetry
    public static final boolean DIAGNOSTICS_CACHE_COUNTERS;

    static {
        SoraConfigBootstrap.ensureLoaded();

        SKIP_DELTA_DISTANCE_CHECK = SoraConfigBootstrap.getBool("opt.skip-delta-distance-check", true);
        LITHIUM_SLEEPING_BLOCK_ENTITIES = SoraConfigBootstrap.getBool("opt.lithium-sleeping-block-entities", true);
        MUTABLE_BLOCKPOS_RANDOM_TICK = SoraConfigBootstrap.getBool("opt.mutable-blockpos-random-tick", false);
        C2ME_DENSITY_COMPILER = SoraConfigBootstrap.getBool("opt.c2me-density-compiler", true);
        FASTER_RANDOM = SoraConfigBootstrap.getBool("opt.faster-random.enabled", true);
        FASTER_RANDOM_WORLDGEN = SoraConfigBootstrap.getBool("opt.faster-random.use-for-worldgen", false);
        SIMD_VECTOR_API = SoraConfigBootstrap.getBool("opt.simd-vector-api", false);
        PATH_TYPE_CACHE_SIZE = SoraConfigBootstrap.getPowerOfTwo("opt.path-type-cache-size", 32768, 4096, 65536);

        DAB_ENABLED = SoraConfigBootstrap.getBool("ai.dab.enabled", true);
        ASYNC_MOB_SPAWNING = SoraConfigBootstrap.getBool("async.mob-spawning.enabled", true);
        OPTIMIZE_MOB_SPAWNING_CHUNKS = SoraConfigBootstrap.getBool("opt.optimize-mob-spawning-chunks", true);
        ASYNC_PATHFINDING = SoraConfigBootstrap.getBool("async.pathfinding.enabled", false);

        NETWORK_PRIORITY_FLUSH = SoraConfigBootstrap.getBool("network.priority-flush.enabled", true);
        NETWORK_LAZY_EXECUTE_NON_FLUSH = SoraConfigBootstrap.getBool("network.lazy-execute-non-flush", true);
        NETWORK_IO_URING = SoraConfigBootstrap.getBool("network.io-uring.enabled", false);
        SAFE_REDUCE_USELESS_PACKETS = SoraConfigBootstrap.getBool("fps.reduce-useless-packets.enabled", true);

        ASYNC_ENTITY_TRACKER = SoraConfigBootstrap.getBool("async.entity-tracker.enabled", false);
        PARALLEL_WORLD_TICKING = SoraConfigBootstrap.getBool("async.parallel-world-ticking.enabled", false);

        DIAGNOSTICS_CACHE_COUNTERS = SoraConfigBootstrap.getBool("diagnostics.cache-counters", true);
    }

    private SoraStaticConfig() {
    }
}
