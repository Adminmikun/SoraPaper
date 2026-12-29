package dev.soramc.sorapaper.config;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-world reloadable configuration view inheriting defaults from {@link SoraRuntimeConfig}
 * and applying optional {@code worlds.<worldName>.* } overrides from {@code config/sorapaper.yml}.
 */
public final class SoraWorldConfig {
    private static final ConcurrentHashMap<String, SoraWorldConfig> WORLD_CACHE = new ConcurrentHashMap<>();

    private final String worldName;
    private volatile WorldSnapshot snapshot;
    private volatile dev.soramc.sorapaper.perf.TrackingRangeSplit.Ranges trackingRanges;
    private volatile dev.soramc.sorapaper.perf.ChunkDrawCallCaps.Limits drawCallLimits;

    private SoraWorldConfig(final String worldName) {
        this.worldName = worldName;
        applySnapshot(buildSnapshot(worldName, SoraRuntimeConfig.get()));
    }

    private void applySnapshot(final WorldSnapshot next) {
        this.snapshot = next;
        this.trackingRanges = dev.soramc.sorapaper.perf.SoraAdaptiveScalerManager.buildTrackingRanges(next);
        this.drawCallLimits = dev.soramc.sorapaper.perf.SoraAdaptiveScalerManager.buildDrawCallLimits(next);
    }

    public static SoraWorldConfig forWorld(final String worldName) {
        String key = worldName == null ? "default" : worldName;
        return WORLD_CACHE.computeIfAbsent(key, SoraWorldConfig::new);
    }

    public static void reloadAll() {
        SoraRuntimeConfig.Snapshot global = SoraRuntimeConfig.get();
        for (SoraWorldConfig cfg : WORLD_CACHE.values()) {
            cfg.applySnapshot(buildSnapshot(cfg.worldName, global));
        }
    }

    public static void evict(final String worldName) {
        if (worldName != null) {
            WORLD_CACHE.remove(worldName);
        }
    }

    public static void clearCacheForTesting() {
        WORLD_CACHE.clear();
    }

    public String worldName() {
        return this.worldName;
    }

    public WorldSnapshot get() {
        return this.snapshot;
    }

    public dev.soramc.sorapaper.perf.TrackingRangeSplit.Ranges trackingRanges() {
        return this.trackingRanges;
    }

    public dev.soramc.sorapaper.perf.ChunkDrawCallCaps.Limits drawCallLimits() {
        return this.drawCallLimits;
    }

    // Direct convenience accessors for hot callers
    public int hopperFullPushCooldownTicks() { return this.snapshot.hopperFullPushCooldownTicks(); }
    public int dabStartDistance() { return this.snapshot.dabStartDistance(); }
    public double dabStartDistanceSquared() { return this.snapshot.dabStartDistanceSquared(); }
    public int dabMaxTickFreq() { return this.snapshot.dabMaxTickFreq(); }
    public int dabActivationDistMod() { return this.snapshot.dabActivationDistMod(); }
    public boolean dabDontEnableIfInWater() { return this.snapshot.dabDontEnableIfInWater(); }
    public boolean dabExemptNamedAndPdcEntities() { return this.snapshot.dabExemptNamedAndPdcEntities(); }
    public Set<String> dabBlacklistedEntities() { return this.snapshot.dabBlacklistedEntities(); }

    private static WorldSnapshot buildSnapshot(final String world, final SoraRuntimeConfig.Snapshot g) {
        int hopperPushCooldown = Math.max(0, SoraConfigBootstrap.getWorldInt(world, "opt.hopper-full-push-cooldown-ticks", g.hopperFullPushCooldownTicks()));

        int dabStart = Math.max(1, SoraConfigBootstrap.getWorldInt(world, "ai.dab.start-distance", g.dabStartDistance()));
        int dabMaxFreq = Math.max(1, SoraConfigBootstrap.getWorldInt(world, "ai.dab.max-tick-freq", g.dabMaxTickFreq()));
        int dabDistMod = Math.max(1, SoraConfigBootstrap.getWorldInt(world, "ai.dab.activation-dist-mod", g.dabActivationDistMod()));
        boolean dabDontWater = SoraConfigBootstrap.getWorldBool(world, "ai.dab.dont-enable-if-in-water", g.dabDontEnableIfInWater());
        boolean dabExemptNamedPdc = SoraConfigBootstrap.getWorldBool(world, "ai.dab.exempt-named-and-pdc-entities", g.dabExemptNamedAndPdcEntities());
        Set<String> dabBlacklist = SoraConfigBootstrap.hasWorldOverride(world, "ai.dab.blacklisted-entities")
            ? SoraRuntimeConfig.normalizeResourceIdSet(SoraConfigBootstrap.getWorldStringList(world, "ai.dab.blacklisted-entities", SoraRuntimeConfig.DEFAULT_DAB_BLACKLIST))
            : g.dabBlacklistedEntities();

        int trackPlayers = SoraRuntimeConfig.parseTrackingRangeOverride(SoraConfigBootstrap.getWorldInt(world, "fps.tracking-range.players", g.trackingRangePlayers()), 16);
        int trackProjectiles = SoraRuntimeConfig.parseTrackingRangeOverride(SoraConfigBootstrap.getWorldInt(world, "fps.tracking-range.projectiles", g.trackingRangeProjectiles()), 16);
        int trackMonsters = SoraRuntimeConfig.parseTrackingRangeOverride(SoraConfigBootstrap.getWorldInt(world, "fps.tracking-range.monsters", g.trackingRangeMonsters()), 16);
        int trackAnimals = SoraRuntimeConfig.parseTrackingRangeOverride(SoraConfigBootstrap.getWorldInt(world, "fps.tracking-range.animals", g.trackingRangeAnimals()), 16);
        int trackDisplay = SoraRuntimeConfig.parseTrackingRangeOverride(SoraConfigBootstrap.getWorldInt(world, "fps.tracking-range.display", g.trackingRangeDisplay()), 16);
        int trackDecoration = SoraRuntimeConfig.parseTrackingRangeOverride(SoraConfigBootstrap.getWorldInt(world, "fps.tracking-range.decoration", g.trackingRangeDecoration()), 8);
        int trackItems = SoraRuntimeConfig.parseTrackingRangeOverride(SoraConfigBootstrap.getWorldInt(world, "fps.tracking-range.items", g.trackingRangeItems()), 8);

        int capItemFrame = SoraConfigBootstrap.getWorldInt(world, "fps.chunk-caps.item-frame", g.chunkCapItemFrame());
        int capArmorStand = SoraConfigBootstrap.getWorldInt(world, "fps.chunk-caps.armor-stand", g.chunkCapArmorStand());
        int capFallingBlock = SoraConfigBootstrap.getWorldInt(world, "fps.chunk-caps.falling-block", g.chunkCapFallingBlock());
        int capChest = SoraConfigBootstrap.getWorldInt(world, "fps.chunk-caps.chest", g.chunkCapChest());
        int capSign = SoraConfigBootstrap.getWorldInt(world, "fps.chunk-caps.sign", g.chunkCapSign());
        int capBanner = SoraConfigBootstrap.getWorldInt(world, "fps.chunk-caps.banner", g.chunkCapBanner());
        boolean capExemptPdc = SoraConfigBootstrap.getWorldBool(world, "fps.chunk-caps.exempt-foreign-pdc", g.chunkCapExemptForeignPdc());

        boolean chunkResendEnabled = SoraConfigBootstrap.getWorldBool(world, "fps.chunk-resend.enabled", g.chunkResendEnabled());
        int chunkResendThreshold = Math.max(64, SoraConfigBootstrap.getWorldInt(world, "fps.chunk-resend.block-change-threshold", g.chunkResendBlockThreshold()));

        boolean scalerEnabled = SoraConfigBootstrap.getWorldBool(world, "adaptive-scaler.enabled", g.adaptiveScalerEnabled());
        int simMin = Math.max(2, Math.min(32, SoraConfigBootstrap.getWorldInt(world, "adaptive-scaler.simulation-distance.min", g.adaptiveSimDistMin())));
        int simMax = SoraRuntimeConfig.parseAdaptiveMaxDistance(SoraConfigBootstrap.getWorldInt(world, "adaptive-scaler.simulation-distance.max", g.adaptiveSimDistMax()), simMin);
        boolean viewEnabled = SoraConfigBootstrap.getWorldBool(world, "adaptive-scaler.view-distance.enabled", g.adaptiveViewDistEnabled());
        int viewMin = Math.max(2, Math.min(32, SoraConfigBootstrap.getWorldInt(world, "adaptive-scaler.view-distance.min", g.adaptiveViewDistMin())));
        int viewMax = SoraRuntimeConfig.parseAdaptiveMaxDistance(SoraConfigBootstrap.getWorldInt(world, "adaptive-scaler.view-distance.max", g.adaptiveViewDistMax()), viewMin);

        return new WorldSnapshot(
            hopperPushCooldown,
            dabStart, (double) dabStart * dabStart, dabMaxFreq, dabDistMod, dabDontWater, dabExemptNamedPdc, dabBlacklist,
            trackPlayers, trackProjectiles, trackMonsters, trackAnimals, trackDisplay, trackDecoration, trackItems,
            capItemFrame, capArmorStand, capFallingBlock, capChest, capSign, capBanner, capExemptPdc,
            chunkResendEnabled, chunkResendThreshold,
            scalerEnabled, simMin, simMax, viewEnabled, viewMin, viewMax
        );
    }

    public record WorldSnapshot(
        int hopperFullPushCooldownTicks,
        int dabStartDistance,
        double dabStartDistanceSquared,
        int dabMaxTickFreq,
        int dabActivationDistMod,
        boolean dabDontEnableIfInWater,
        boolean dabExemptNamedAndPdcEntities,
        Set<String> dabBlacklistedEntities,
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
        boolean adaptiveScalerEnabled,
        int adaptiveSimDistMin,
        int adaptiveSimDistMax,
        boolean adaptiveViewDistEnabled,
        int adaptiveViewDistMin,
        int adaptiveViewDistMax
    ) {
    }
}
