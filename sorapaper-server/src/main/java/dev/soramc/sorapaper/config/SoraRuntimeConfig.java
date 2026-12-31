package dev.soramc.sorapaper.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Reloadable global runtime configuration for SoraPaper.
 *
 * <p>Uses an immutable volatile {@link Snapshot} swapped atomically on {@link #reloadFromBootstrap()}
 * so concurrent readers (main tick thread, Netty I/O, async workers) never observe torn reloads.</p>
 */
public final class SoraRuntimeConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger("SoraPaperConfig");

    public static final List<String> DEFAULT_DAB_BLACKLIST = List.of(
        "minecraft:allay",
        "minecraft:villager",
        "minecraft:axolotl",
        "minecraft:hoglin",
        "minecraft:zombified_piglin",
        "minecraft:goat",
        "minecraft:warden",
        "minecraft:copper_golem",
        "minecraft:creaking",
        "minecraft:breeze"
    );

    public static final List<String> DEFAULT_EXEMPT_PARTICLES = List.of(
        "minecraft:dragon_breath",
        "minecraft:sonic_boom"
    );

    public enum DeploymentMode {
        PROXY,
        STANDALONE;

        public static DeploymentMode parse(final String raw) {
            if (raw != null && "standalone".equalsIgnoreCase(raw.trim())) {
                return STANDALONE;
            }
            return PROXY;
        }
    }

    public enum UnsafeReadPolicy {
        STRICT,
        BUFFERED;

        public static UnsafeReadPolicy parse(final String raw) {
            if (raw != null && "buffered".equalsIgnoreCase(raw.trim())) {
                return BUFFERED;
            }
            return STRICT;
        }
    }

    public enum PoolRole {
        MOONRISE_IO,
        MOONRISE_WORKER,
        NETTY_IO,
        ASYNC_MOB_SPAWNING,
        ASYNC_PATHFINDING,
        ASYNC_ENTITY_TRACKER,
        PARALLEL_WORLD_TICKING
    }

    private static volatile Snapshot current = loadSnapshot();

    static {
        dev.soramc.sorapaper.network.BedrockDetector.configure(current.bedrockUuidPrefix());
    }

    private SoraRuntimeConfig() {
    }

    public static Snapshot get() {
        return current;
    }

    public static void reloadFromBootstrap() {
        final Snapshot reloaded = loadSnapshot();
        current = reloaded;
        dev.soramc.sorapaper.network.BedrockDetector.configure(reloaded.bedrockUuidPrefix());
        dev.soramc.sorapaper.perf.SoraAdaptiveScalerManager.reloadFromConfig(reloaded);
    }

    /**
     * Resolves a thread pool size where {@code configured <= 0} triggers physical-core-aware
     * auto-sizing with strict anti-oversubscription ceilings so servers scale cleanly from
     * 7-thread containers up to 32+ core dedicated hosts (500+ players).
     */
    public static int resolveThreadCount(
        final int configured,
        final PoolRole role,
        final int availableProcessors,
        final DeploymentMode mode
    ) {
        if (configured > 0) {
            return configured;
        }
        int logical = Math.max(1, availableProcessors);
        // Estimate physical cores conservatively on SMT hosts (>=4 vCPUs); always reserve 1 core for Main Tick Thread.
        int physical = logical >= 4 ? Math.max(2, logical / 2) : logical;
        int auxCores = Math.max(1, physical - 1);

        return switch (role) {
            case MOONRISE_IO -> physical >= 12 ? 2 : 1;
            case MOONRISE_WORKER -> Math.max(1, Math.min(4, auxCores / 2));
            case NETTY_IO -> mode == DeploymentMode.STANDALONE
                ? Math.max(2, Math.min(8, physical / 2))
                : Math.max(2, Math.min(4, Math.max(2, auxCores / 2)));
            case ASYNC_MOB_SPAWNING -> 1;
            case ASYNC_PATHFINDING -> Math.max(1, Math.min(4, physical / 4));
            case ASYNC_ENTITY_TRACKER -> Math.max(1, Math.min(4, Math.max(1, physical / 4)));
            case PARALLEL_WORLD_TICKING -> Math.max(2, Math.min(4, auxCores / 2));
        };
    }

    /**
     * Guards Netty {@code io_uring} activation: LeafMC/Netty docs require both
     * {@code use-native-transport=true} AND {@code network-compression-threshold=-1}.
     * Logs a warning and falls back to {@code epoll} whenever compression is active.
     */
    public static boolean shouldEnableIoUring(
        final boolean requestedInConfig,
        final boolean useNativeTransport,
        final int networkCompressionThreshold
    ) {
        if (!requestedInConfig) {
            return false;
        }
        if (!useNativeTransport) {
            LOGGER.warn("network.io-uring.enabled=true ignored because use-native-transport=false; falling back to NIO/epoll");
            return false;
        }
        if (networkCompressionThreshold != -1) {
            LOGGER.warn(
                "network.io-uring.enabled=true requires network-compression-threshold=-1 (found {}); falling back to epoll",
                networkCompressionThreshold
            );
            return false;
        }
        return true;
    }

    public static Set<String> normalizeResourceIdSet(final List<String> entries) {
        Set<String> set = new LinkedHashSet<>(entries.size());
        for (String entry : entries) {
            if (entry == null) {
                continue;
            }
            String trimmed = entry.trim().toLowerCase(Locale.ROOT);
            if (trimmed.isEmpty()) {
                continue;
            }
            if (trimmed.indexOf(':') < 0) {
                trimmed = "minecraft:" + trimmed;
            }
            set.add(trimmed);
        }
        return Collections.unmodifiableSet(set);
    }

    /**
     * Parses a tracking-range override where {@code <= 0} means inherit from {@code spigot.yml}
     * ({@code -1}) and positive values are clamped to {@code >= minPositive}.
     */
    public static int parseTrackingRangeOverride(final int raw, final int minPositive) {
        if (raw <= 0) {
            return -1;
        }
        return Math.max(minPositive, raw);
    }

    /**
     * Parses an adaptive max distance where {@code <= 0} means auto-detect from each world's
     * configured Paper/{@code server.properties} baseline ({@code -1}) and positive values are
     * clamped to {@code [minDist, 32]}.
     */
    public static int parseAdaptiveMaxDistance(final int raw, final int minDist) {
        if (raw <= 0) {
            return -1;
        }
        return Math.max(minDist, Math.min(32, raw));
    }

    private static Snapshot loadSnapshot() {
        SoraConfigBootstrap.ensureLoaded();
        int procs = Runtime.getRuntime().availableProcessors();

        DeploymentMode mode = DeploymentMode.parse(SoraConfigBootstrap.getString("deployment.mode", "proxy"));
        String bedrockPrefix = SoraConfigBootstrap.getString("deployment.bedrock-uuid-prefix", "00000000-0000-0000-");

        int moonriseIo = resolveThreadCount(SoraConfigBootstrap.getInt("threads.moonrise-io", 1), PoolRole.MOONRISE_IO, procs, mode);
        int moonriseWorker = resolveThreadCount(SoraConfigBootstrap.getInt("threads.moonrise-worker", 0), PoolRole.MOONRISE_WORKER, procs, mode);
        int nettyIo = resolveThreadCount(SoraConfigBootstrap.getInt("threads.netty-io", 0), PoolRole.NETTY_IO, procs, mode);
        int asyncMobSpawnThreads = resolveThreadCount(SoraConfigBootstrap.getInt("threads.async-mob-spawning", 1), PoolRole.ASYNC_MOB_SPAWNING, procs, mode);
        int asyncPathThreads = resolveThreadCount(SoraConfigBootstrap.getInt("threads.async-pathfinding", 1), PoolRole.ASYNC_PATHFINDING, procs, mode);
        int asyncTrackerThreads = resolveThreadCount(SoraConfigBootstrap.getInt("threads.async-entity-tracker", 2), PoolRole.ASYNC_ENTITY_TRACKER, procs, mode);
        int pwtThreads = resolveThreadCount(SoraConfigBootstrap.getInt("threads.parallel-world-ticking", 2), PoolRole.PARALLEL_WORLD_TICKING, procs, mode);

        int hopperPushCooldown = Math.max(0, SoraConfigBootstrap.getInt("opt.hopper-full-push-cooldown-ticks", 0));

        // DAB
        int dabStartDist = Math.max(1, SoraConfigBootstrap.getInt("ai.dab.start-distance", 12));
        int dabMaxTickFreq = Math.max(1, SoraConfigBootstrap.getInt("ai.dab.max-tick-freq", 20));
        int dabDistMod = Math.max(1, SoraConfigBootstrap.getInt("ai.dab.activation-dist-mod", 8));
        boolean dabDontWater = SoraConfigBootstrap.getBool("ai.dab.dont-enable-if-in-water", true);
        boolean dabExemptNamedPdc = SoraConfigBootstrap.getBool("ai.dab.exempt-named-and-pdc-entities", true);
        Set<String> dabBlacklist = normalizeResourceIdSet(
            SoraConfigBootstrap.getStringList("ai.dab.blacklisted-entities", DEFAULT_DAB_BLACKLIST)
        );

        // Async pathfinding
        int pathQueueSize = Math.max(16, SoraConfigBootstrap.getInt("async.pathfinding.queue-size", 256));
        String rawRejectPolicy = SoraConfigBootstrap.getString("async.pathfinding.reject-policy", "CALLER_RUNS").trim().toUpperCase(Locale.ROOT);
        if (!"CALLER_RUNS".equals(rawRejectPolicy)) {
            LOGGER.warn("async.pathfinding.reject-policy='{}' is disallowed (FLUSH_ALL causes main-thread MSPT spikes); enforcing CALLER_RUNS", rawRejectPolicy);
        }
        String pathRejectPolicy = "CALLER_RUNS";
        int pathMinAsyncDist = Math.max(0, SoraConfigBootstrap.getInt("async.pathfinding.min-async-distance", 8));
        int pathMaxVisited = Math.max(32, SoraConfigBootstrap.getInt("async.pathfinding.max-visited-nodes", 200));

        // Async entity tracker & PWT
        int trackerQueueSize = Math.max(64, SoraConfigBootstrap.getInt("async.entity-tracker.queue-size", 1024));
        long trackerTimeoutMs = Math.max(250L, SoraConfigBootstrap.getInt("async.entity-tracker.tick-end-timeout-ms", 5000));
        boolean trackerProtoLibFix = SoraConfigBootstrap.getBool("async.entity-tracker.protocol-lib-bundle-fix", false);

        long pwtTimeoutMs = Math.max(1000L, SoraConfigBootstrap.getInt("async.parallel-world-ticking.timeout-ms", 30000));
        UnsafeReadPolicy pwtPolicy = UnsafeReadPolicy.parse(
            SoraConfigBootstrap.getString("async.parallel-world-ticking.unsafe-read-policy", "STRICT")
        );

        // Network
        int standaloneCompThreshold = SoraConfigBootstrap.getInt("network.standalone-compression-threshold", 256);
        int standaloneCompLevel = Math.max(1, Math.min(9, SoraConfigBootstrap.getInt("network.standalone-compression-level", 4)));

        // FPS (-1 = inherit from spigot.yml / Paper defaults)
        int trackPlayers = parseTrackingRangeOverride(SoraConfigBootstrap.getInt("fps.tracking-range.players", -1), 16);
        int trackProjectiles = parseTrackingRangeOverride(SoraConfigBootstrap.getInt("fps.tracking-range.projectiles", -1), 16);
        int trackMonsters = parseTrackingRangeOverride(SoraConfigBootstrap.getInt("fps.tracking-range.monsters", -1), 16);
        int trackAnimals = parseTrackingRangeOverride(SoraConfigBootstrap.getInt("fps.tracking-range.animals", -1), 16);
        int trackDisplay = parseTrackingRangeOverride(SoraConfigBootstrap.getInt("fps.tracking-range.display", -1), 16);
        int trackDecoration = parseTrackingRangeOverride(SoraConfigBootstrap.getInt("fps.tracking-range.decoration", 32), 8);
        int trackItems = parseTrackingRangeOverride(SoraConfigBootstrap.getInt("fps.tracking-range.items", 28), 8);

        int capItemFrame = SoraConfigBootstrap.getInt("fps.chunk-caps.item-frame", 128);
        int capArmorStand = SoraConfigBootstrap.getInt("fps.chunk-caps.armor-stand", 96);
        int capFallingBlock = SoraConfigBootstrap.getInt("fps.chunk-caps.falling-block", 64);
        int capChest = SoraConfigBootstrap.getInt("fps.chunk-caps.chest", -1);
        int capSign = SoraConfigBootstrap.getInt("fps.chunk-caps.sign", -1);
        int capBanner = SoraConfigBootstrap.getInt("fps.chunk-caps.banner", -1);
        boolean capExemptForeignPdc = SoraConfigBootstrap.getBool("fps.chunk-caps.exempt-foreign-pdc", true);

        boolean chunkResendEnabled = SoraConfigBootstrap.getBool("fps.chunk-resend.enabled", true);
        int chunkResendThreshold = Math.max(64, SoraConfigBootstrap.getInt("fps.chunk-resend.block-change-threshold", 512));

        boolean particleEnabled = SoraConfigBootstrap.getBool("fps.particle-throttle.enabled", true);
        double particleFullDist = Math.max(1.0, SoraConfigBootstrap.getDouble("fps.particle-throttle.full-fidelity-distance", 16.0));
        double particleHardDist = Math.max(particleFullDist, SoraConfigBootstrap.getDouble("fps.particle-throttle.hard-cap-distance", 32.0));
        int particleMaxJava = Math.max(1, SoraConfigBootstrap.getInt("fps.particle-throttle.max-per-tick-java", 60));
        int particleMaxBedrock = Math.max(1, SoraConfigBootstrap.getInt("fps.particle-throttle.max-per-tick-bedrock", 30));
        Set<String> particleExempt = normalizeResourceIdSet(
            SoraConfigBootstrap.getStringList("fps.particle-throttle.exempt-particles", DEFAULT_EXEMPT_PARTICLES)
        );

        // Adaptive Scaler (-1 max = auto-detect each world's server.properties/Paper baseline)
        boolean scalerEnabled = SoraConfigBootstrap.getBool("adaptive-scaler.enabled", true);
        boolean scalerObserveOnly = SoraConfigBootstrap.getBool("adaptive-scaler.observe-only", true);
        int scalerInterval = Math.max(20, SoraConfigBootstrap.getInt("adaptive-scaler.check-interval-ticks", 100));
        double scalerDegradeMspt = SoraConfigBootstrap.getDouble("adaptive-scaler.degrade-mspt", 38.0);
        double scalerDegradeP95 = SoraConfigBootstrap.getDouble("adaptive-scaler.degrade-p95-mspt", 48.0);
        double scalerDegradeP99 = SoraConfigBootstrap.getDouble("adaptive-scaler.degrade-p99-mspt", 65.0);
        double scalerRecoverMspt = SoraConfigBootstrap.getDouble("adaptive-scaler.recover-mspt", 28.0);
        double scalerRecoverP95 = SoraConfigBootstrap.getDouble("adaptive-scaler.recover-p95-mspt", 36.0);
        double scalerRecoverP99 = SoraConfigBootstrap.getDouble("adaptive-scaler.recover-p99-mspt", 45.0);
        int scalerDegradeCooldown = Math.max(1, SoraConfigBootstrap.getInt("adaptive-scaler.degrade-cooldown-seconds", 10));
        int scalerRecoverCooldown = Math.max(1, SoraConfigBootstrap.getInt("adaptive-scaler.recover-cooldown-seconds", 45));
        boolean scalerRevertOverloaded = SoraConfigBootstrap.getBool("adaptive-scaler.revert-increase-if-overloaded", true);
        boolean scalerPerWorldMspt = SoraConfigBootstrap.getBool("adaptive-scaler.use-per-world-mspt", true);

        boolean trackScaleEnabled = SoraConfigBootstrap.getBool("adaptive-scaler.tracking-scale.enabled", true);
        double trackScaleMin = Math.max(0.25, Math.min(1.0, SoraConfigBootstrap.getDouble("adaptive-scaler.tracking-scale.min-multiplier", 0.65)));
        double trackScaleStepDown = Math.max(0.01, SoraConfigBootstrap.getDouble("adaptive-scaler.tracking-scale.step-down", 0.10));
        double trackScaleStepUp = Math.max(0.01, SoraConfigBootstrap.getDouble("adaptive-scaler.tracking-scale.step-up", 0.05));

        // Explicit opt-in so simulation-distance is never reduced silently without admin consent
        boolean simDistEnabled = SoraConfigBootstrap.getBool("adaptive-scaler.simulation-distance.enabled", false);
        int simDistMin = Math.max(2, Math.min(32, SoraConfigBootstrap.getInt("adaptive-scaler.simulation-distance.min", 3)));
        int simDistMax = parseAdaptiveMaxDistance(SoraConfigBootstrap.getInt("adaptive-scaler.simulation-distance.max", -1), simDistMin);
        int simDistStepDown = Math.max(1, SoraConfigBootstrap.getInt("adaptive-scaler.simulation-distance.step-down", 1));
        int simDistStepUp = Math.max(1, SoraConfigBootstrap.getInt("adaptive-scaler.simulation-distance.step-up", 1));

        boolean viewDistEnabled = SoraConfigBootstrap.getBool("adaptive-scaler.view-distance.enabled", false);
        int viewDistMin = Math.max(2, Math.min(32, SoraConfigBootstrap.getInt("adaptive-scaler.view-distance.min", 6)));
        int viewDistMax = parseAdaptiveMaxDistance(SoraConfigBootstrap.getInt("adaptive-scaler.view-distance.max", -1), viewDistMin);

        // Diagnostics telemetry
        boolean diagnosticsEnabled = SoraConfigBootstrap.getBool("diagnostics.enabled", true);

        return new Snapshot(
            mode, bedrockPrefix,
            moonriseIo, moonriseWorker, nettyIo, asyncMobSpawnThreads, asyncPathThreads, asyncTrackerThreads, pwtThreads,
            hopperPushCooldown,
            dabStartDist, (double) dabStartDist * dabStartDist, dabMaxTickFreq, dabDistMod, dabDontWater, dabExemptNamedPdc, dabBlacklist,
            pathQueueSize, pathRejectPolicy, pathMinAsyncDist, pathMinAsyncDist * pathMinAsyncDist, pathMaxVisited,
            trackerQueueSize, trackerTimeoutMs, trackerProtoLibFix,
            pwtTimeoutMs, pwtPolicy,
            standaloneCompThreshold, standaloneCompLevel,
            trackPlayers, trackProjectiles, trackMonsters, trackAnimals, trackDisplay, trackDecoration, trackItems,
            capItemFrame, capArmorStand, capFallingBlock, capChest, capSign, capBanner, capExemptForeignPdc,
            chunkResendEnabled, chunkResendThreshold,
            particleEnabled, particleFullDist, particleHardDist, particleMaxJava, particleMaxBedrock, particleExempt,
            scalerEnabled, scalerObserveOnly, scalerInterval,
            scalerDegradeMspt, scalerDegradeP95, scalerDegradeP99,
            scalerRecoverMspt, scalerRecoverP95, scalerRecoverP99,
            scalerDegradeCooldown, scalerRecoverCooldown, scalerRevertOverloaded, scalerPerWorldMspt,
            trackScaleEnabled, trackScaleMin, trackScaleStepDown, trackScaleStepUp,
            simDistEnabled, simDistMin, simDistMax, simDistStepDown, simDistStepUp,
            viewDistEnabled, viewDistMin, viewDistMax,
            diagnosticsEnabled
        );
    }

    public record Snapshot(
        DeploymentMode deploymentMode,
        String bedrockUuidPrefix,
        int moonriseIoThreads,
        int moonriseWorkerThreads,
        int nettyIoThreads,
        int asyncMobSpawningThreads,
        int asyncPathfindingThreads,
        int asyncEntityTrackerThreads,
        int parallelWorldTickingThreads,
        int hopperFullPushCooldownTicks,
        int dabStartDistance,
        double dabStartDistanceSquared,
        int dabMaxTickFreq,
        int dabActivationDistMod,
        boolean dabDontEnableIfInWater,
        boolean dabExemptNamedAndPdcEntities,
        Set<String> dabBlacklistedEntities,
        int asyncPathfindingQueueSize,
        String asyncPathfindingRejectPolicy,
        int asyncPathfindingMinDistance,
        int asyncPathfindingMinDistanceSquared,
        int asyncPathfindingMaxVisitedNodes,
        int asyncTrackerQueueSize,
        long asyncTrackerTickEndTimeoutMs,
        boolean asyncTrackerProtocolLibBundleFix,
        long pwtTimeoutMs,
        UnsafeReadPolicy pwtUnsafeReadPolicy,
        int standaloneCompressionThreshold,
        int standaloneCompressionLevel,
        int trackingRangePlayers,
        int trackingRangeProjectiles,
        int trackingRangeMonsters,
        int trackingRangeAnimals,
        int trackingRangeDisplay,
        int trackingRangeDecoration,
        int trackingRangeItems,
        int chunkCapItemFrame,
        int chunkCapArmorStand,
        int chunkCapFallingBlock,
        int chunkCapChest,
        int chunkCapSign,
        int chunkCapBanner,
        boolean chunkCapExemptForeignPdc,
        boolean chunkResendEnabled,
        int chunkResendBlockThreshold,
        boolean particleThrottleEnabled,
        double particleFullFidelityDistance,
        double particleHardCapDistance,
        int particleMaxPerTickJava,
        int particleMaxPerTickBedrock,
        Set<String> particleExemptIds,
        boolean adaptiveScalerEnabled,
        boolean adaptiveScalerObserveOnly,
        int adaptiveScalerCheckIntervalTicks,
        double adaptiveScalerDegradeMspt,
        double adaptiveScalerDegradeP95Mspt,
        double adaptiveScalerDegradeP99Mspt,
        double adaptiveScalerRecoverMspt,
        double adaptiveScalerRecoverP95Mspt,
        double adaptiveScalerRecoverP99Mspt,
        int adaptiveScalerDegradeCooldownSeconds,
        int adaptiveScalerRecoverCooldownSeconds,
        boolean adaptiveScalerRevertIncreaseIfOverloaded,
        boolean adaptiveScalerUsePerWorldMspt,
        boolean adaptiveTrackingScaleEnabled,
        double adaptiveTrackingScaleMinMultiplier,
        double adaptiveTrackingScaleStepDown,
        double adaptiveTrackingScaleStepUp,
        boolean adaptiveSimDistEnabled,
        int adaptiveSimDistMin,
        int adaptiveSimDistMax,
        int adaptiveSimDistStepDown,
        int adaptiveSimDistStepUp,
        boolean adaptiveViewDistEnabled,
        int adaptiveViewDistMin,
        int adaptiveViewDistMax,
        boolean diagnosticsEnabled
    ) {
        public boolean isProxyMode() {
            return this.deploymentMode == DeploymentMode.PROXY;
        }

        public boolean isStandaloneMode() {
            return this.deploymentMode == DeploymentMode.STANDALONE;
        }
    }
}
