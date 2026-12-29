package dev.soramc.sorapaper.ai;

import dev.soramc.sorapaper.config.SoraWorldConfig;

import java.util.Locale;
import java.util.Set;

/**
 * Centralized Dynamic Activation of Brain (DAB) exemption and priority math for Minecraft 26.2.
 *
 * <p>Fixes and hardens upstream Pufferfish/Leaf DAB:
 * <ul>
 *   <li>Defaults {@code Entity.activatedPriority} to {@link #DEFAULT_ACTIVATED_PRIORITY} ({@code 1})
 *       and clamps {@code max-tick-freq >= 1} (eliminating Leaf 26.2's newly-spawned throttle bug
 *       and {@code % 0} division-by-zero).</li>
 *   <li>Hard-exempts {@code minecraft:allay} by default to preserve Allay item sorters.</li>
 *   <li>Exempts entities with a custom name, foreign PersistentDataContainer (PDC) keys, or
 *       scoreboard tags when {@code exempt-named-and-pdc-entities: true} (protecting EliteMobs,
 *       MythicMobs, custom raid bosses, and SoraPet).</li>
 *   <li>Exempts non-aquatic entities in water when {@code dont-enable-if-in-water: true} so
 *       distant mobs do not drown due to throttled swim AI.</li>
 *   <li>Designed to be called centrally from {@code ActivationRange#activateEntities} and
 *       {@code Brain#tick(ServerLevel, LivingEntity)}, covering all 26.2 Brain mobs automatically
 *       (including CopperGolem, Sniffer, Breeze, Creaking, HappyGhast, Armadillo, Camel,
 *       PiglinBrute, and Zoglin).</li>
 * </ul>
 */
public final class DabExemptionHelper {
    public static final int DEFAULT_ACTIVATED_PRIORITY = 1;
    public static final String ALLAY_KEY = "minecraft:allay";

    private DabExemptionHelper() {
    }

    /**
     * Normalizes an entity type key such as {@code "allay"} or {@code "MINECRAFT:ALLAY"} into
     * canonical lowercase {@code "minecraft:allay"} form.
     */
    public static String normalizeEntityKey(final String entityTypeKey) {
        if (entityTypeKey == null || entityTypeKey.isBlank()) {
            return "";
        }
        String lower = entityTypeKey.trim().toLowerCase(Locale.ROOT);
        return lower.indexOf(':') < 0 ? "minecraft:" + lower : lower;
    }

    /**
     * Returns {@code true} if the entity MUST NOT be throttled by DAB (so its {@code activatedPriority}
     * stays at {@code 1}, ticking every tick).
     */
    public static boolean isEntityExempt(
        final String entityTypeKey,
        final boolean hasCustomName,
        final boolean hasForeignPdc,
        final boolean hasScoreboardTags,
        final boolean isInWater,
        final boolean canBreatheUnderwater,
        final boolean apiExempt,
        final SoraWorldConfig config
    ) {
        return isEntityExempt(
            entityTypeKey,
            hasCustomName,
            hasForeignPdc,
            hasScoreboardTags,
            isInWater,
            canBreatheUnderwater,
            apiExempt,
            config.get()
        );
    }

    public static boolean isEntityExempt(
        final String entityTypeKey,
        final boolean hasCustomName,
        final boolean hasForeignPdc,
        final boolean hasScoreboardTags,
        final boolean isInWater,
        final boolean canBreatheUnderwater,
        final boolean apiExempt,
        final SoraWorldConfig.WorldSnapshot cfg
    ) {
        if (apiExempt) {
            return true;
        }
        String normalized = normalizeEntityKey(entityTypeKey);
        Set<String> blacklist = cfg.dabBlacklistedEntities();
        if (!normalized.isEmpty() && blacklist.contains(normalized)) {
            return true;
        }
        if (cfg.dabExemptNamedAndPdcEntities() && (hasCustomName || hasForeignPdc || hasScoreboardTags)) {
            return true;
        }
        if (cfg.dabDontEnableIfInWater() && isInWater && !canBreatheUnderwater) {
            return true;
        }
        return false;
    }

    /**
     * Safely clamps {@code max-tick-freq} to {@code >= 1} so modulo arithmetic can never divide by zero.
     */
    public static int clampMaxTickFreq(final int rawMaxTickFreq) {
        return Math.max(DEFAULT_ACTIVATED_PRIORITY, rawMaxTickFreq);
    }

    /**
     * Computes the updated DAB {@code activatedPriority} (golf score: lower = more frequent ticking;
     * {@code 1} = every tick) for an eligible (non-exempt) entity relative to a nearby player.
     */
    public static int computeActivatedPriority(
        final double squaredDistance,
        final int currentPriority,
        final boolean alreadyResetThisTick,
        final SoraWorldConfig.WorldSnapshot cfg
    ) {
        int maxPrio = clampMaxTickFreq(cfg.dabMaxTickFreq());
        int basePrio = alreadyResetThisTick
            ? Math.max(DEFAULT_ACTIVATED_PRIORITY, Math.min(currentPriority, maxPrio))
            : maxPrio;

        if (squaredDistance <= cfg.dabStartDistanceSquared()) {
            return DEFAULT_ACTIVATED_PRIORITY;
        }

        int distMod = Math.max(1, Math.min(30, cfg.dabActivationDistMod()));
        long sqDistInt = Math.max(0L, (long) squaredDistance);
        long shifted = sqDistInt >> distMod;
        int candidate = shifted > Integer.MAX_VALUE ? maxPrio : (int) shifted;
        return Math.max(DEFAULT_ACTIVATED_PRIORITY, Math.min(candidate, basePrio));
    }

    /**
     * Central Brain tick gate intended for {@code Brain#tick(ServerLevel, LivingEntity)}.
     * Safe for any {@code activatedPriority} value (including {@code <= 0}).
     */
    public static boolean shouldTickBrain(final int behaviorTickCounter, final int activatedPriority) {
        if (activatedPriority <= DEFAULT_ACTIVATED_PRIORITY) {
            return true;
        }
        return (behaviorTickCounter % activatedPriority) == 0;
    }
}
