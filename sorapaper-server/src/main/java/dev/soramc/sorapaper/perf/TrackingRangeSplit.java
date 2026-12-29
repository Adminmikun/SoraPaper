/*
 * SoraPaper — High-Performance Paper 26.2 Fork
 * Copyright (C) 2026 SoraMC / Adminmikun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package dev.soramc.sorapaper.perf;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.animal.allay.Allay;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.decoration.painting.Painting;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.projectile.Projectile;
import org.jspecify.annotations.Nullable;

/**
 * Clean tracking-range category resolver separating low-priority visual/item entities from
 * PvP-critical entities.
 *
 * <p>Paper's stock {@code TrackingRange} lumps {@link ArmorStand} and {@link Marker} into the same
 * {@code other} category as {@link Projectile} and {@link PrimedTnt}. {@code TrackingRangeSplit}
 * isolates {@link Category#PROJECTILES} and {@link Category#ALLAY} so {@link SoraAdaptiveScaler}
 * shrinks <em>only</em> {@link Category#DECORATION} and {@link Category#ITEMS}, guaranteeing zero
 * PvP pop-in/out and full Allay farm visibility under load.
 */
public final class TrackingRangeSplit {

    /** Safety floor (blocks) when scaling low-priority entities so items never vanish at close range. */
    public static final int MIN_SCALED_RANGE_FLOOR = 16;

    public enum Category {
        /** Players: NEVER dynamically scaled. */
        PLAYERS(false),
        /** Projectiles, PrimedTnt, EnderDragon: NEVER dynamically scaled (protects PvP). */
        PROJECTILES(false),
        /** Allay: NEVER dynamically scaled (protects Allay item sorters). */
        ALLAY(false),
        /** Hostile mobs &amp; raiders: not scaled by low-priority tracker stage. */
        MONSTERS(false),
        /** Passive animals, water mobs, villagers: not scaled by low-priority tracker stage. */
        ANIMALS(false),
        /** Text/Item/Block display entities: not scaled by low-priority tracker stage. */
        DISPLAY(false),
        /** ArmorStand, ItemFrame, Painting, Marker: dynamically scalable under high MSPT. */
        DECORATION(true),
        /** ItemEntity, ExperienceOrb: dynamically scalable under high MSPT. */
        ITEMS(true),
        /** Fallback category: not scaled. */
        OTHER(false);

        private final boolean scalable;

        Category(final boolean scalable) {
            this.scalable = scalable;
        }

        /**
         * Returns {@code true} only for low-priority categories ({@link #DECORATION} and
         * {@link #ITEMS}) eligible for {@link SoraAdaptiveScaler} multiplier scaling.
         */
        public boolean isScalable() {
            return this.scalable;
        }
    }

    /**
     * Spigot/Paper world defaults from {@code spigot.yml} ({@code entity-tracking-range.*}).
     */
    public record SpigotDefaults(
        int players,
        int monsters,
        int animals,
        int display,
        int misc,
        int other
    ) {
        /** Paper 26.2 stock {@code spigot.yml} defaults ({@code players=128}, {@code other=64}). */
        public static SpigotDefaults paperDefaults() {
            return new SpigotDefaults(128, 48, 48, 128, 32, 64);
        }

        public static SpigotDefaults from(final org.spigotmc.SpigotWorldConfig config) {
            return new SpigotDefaults(
                config.playerTrackingRange,
                config.monsterTrackingRange,
                config.animalTrackingRange,
                config.displayTrackingRange,
                config.miscTrackingRange,
                config.otherTrackingRange
            );
        }

        public int rangeFor(final Category category) {
            return switch (category) {
                case PLAYERS -> this.players;
                case PROJECTILES, OTHER -> this.other;
                case ALLAY, ANIMALS -> this.animals;
                case MONSTERS -> this.monsters;
                case DISPLAY -> this.display;
                case DECORATION, ITEMS -> this.misc;
            };
        }
    }

    /**
     * Configured horizontal tracking range overrides (in blocks) matching
     * {@code fps.tracking-range.*} in {@code config/sorapaper.yml}.
     *
     * <p>Any value {@code <= 0} (normalized to {@code -1}) inherits the live value from
     * {@code spigot.yml} ({@link SpigotDefaults}) so existing Paper/Spigot tracking ranges
     * (such as {@code players: 128}) are preserved unless explicitly overridden.</p>
     */
    public record Ranges(
        int players,
        int projectiles,
        int monsters,
        int animals,
        int display,
        int decoration,
        int items,
        int other
    ) {
        public Ranges {
            players = players <= 0 ? -1 : players;
            projectiles = projectiles <= 0 ? -1 : projectiles;
            monsters = monsters <= 0 ? -1 : monsters;
            animals = animals <= 0 ? -1 : animals;
            display = display <= 0 ? -1 : display;
            decoration = decoration <= 0 ? -1 : decoration;
            items = items <= 0 ? -1 : items;
            other = other <= 0 ? -1 : other;
        }

        public static Ranges defaults() {
            return new Ranges(-1, -1, -1, -1, -1, 32, 28, -1);
        }

        public int overrideFor(final Category category) {
            return switch (category) {
                case PLAYERS -> this.players;
                case PROJECTILES -> this.projectiles;
                case ALLAY, ANIMALS -> this.animals;
                case MONSTERS -> this.monsters;
                case DISPLAY -> this.display;
                case DECORATION -> this.decoration;
                case ITEMS -> this.items;
                case OTHER -> this.other;
            };
        }

        public int baseRangeFor(final Category category) {
            return resolveBaseRange(category, SpigotDefaults.paperDefaults());
        }

        public int resolveBaseRange(final Category category, final SpigotDefaults spigotDefaults) {
            final int override = overrideFor(category);
            if (override > 0) {
                return override;
            }
            return spigotDefaults.rangeFor(category);
        }
    }

    private TrackingRangeSplit() {
    }

    /**
     * Classifies a live Minecraft entity into its split tracking-range category.
     */
    public static Category classify(final Entity entity) {
        if (entity instanceof ServerPlayer) {
            return Category.PLAYERS;
        }
        if (entity instanceof EnderDragon || entity instanceof Projectile || entity instanceof PrimedTnt) {
            return Category.PROJECTILES;
        }
        if (entity instanceof Allay) {
            return Category.ALLAY;
        }
        if (entity instanceof ItemEntity || entity instanceof ExperienceOrb) {
            return Category.ITEMS;
        }
        if (entity instanceof ArmorStand || entity instanceof ItemFrame || entity instanceof Painting || entity instanceof Marker) {
            return Category.DECORATION;
        }
        if (entity instanceof Display) {
            return Category.DISPLAY;
        }
        if (entity.activationType != null) {
            switch (entity.activationType) {
                case RAIDER, MONSTER, FLYING_MONSTER -> {
                    return Category.MONSTERS;
                }
                case WATER, VILLAGER, ANIMAL -> {
                    return Category.ANIMALS;
                }
                case MISC -> {
                    // fall through to OTHER
                }
            }
        }
        return Category.OTHER;
    }

    /**
     * Pure class-hierarchy classifier usable in unit tests without instantiating entities or
     * triggering Minecraft registry bootstrap.
     */
    public static Category classifyEntityClass(final @Nullable Class<?> entityClass) {
        if (entityClass == null) {
            return Category.OTHER;
        }
        if (ServerPlayer.class.isAssignableFrom(entityClass)) {
            return Category.PLAYERS;
        }
        if (EnderDragon.class.isAssignableFrom(entityClass)
            || Projectile.class.isAssignableFrom(entityClass)
            || PrimedTnt.class.isAssignableFrom(entityClass)) {
            return Category.PROJECTILES;
        }
        if (Allay.class.isAssignableFrom(entityClass)) {
            return Category.ALLAY;
        }
        if (ItemEntity.class.isAssignableFrom(entityClass)
            || ExperienceOrb.class.isAssignableFrom(entityClass)) {
            return Category.ITEMS;
        }
        if (ArmorStand.class.isAssignableFrom(entityClass)
            || ItemFrame.class.isAssignableFrom(entityClass)
            || Painting.class.isAssignableFrom(entityClass)
            || Marker.class.isAssignableFrom(entityClass)) {
            return Category.DECORATION;
        }
        if (Display.class.isAssignableFrom(entityClass)) {
            return Category.DISPLAY;
        }
        return Category.OTHER;
    }

    /**
     * Resolves the effective tracking range in blocks for a live Minecraft entity, honoring
     * {@code spigot.yml} ({@code entity.level().spigotConfig}) for any category configured as
     * {@code -1} (inherit).
     */
    public static int getEntityTrackingRange(
        final Entity entity,
        final int defaultRange,
        final org.spigotmc.SpigotWorldConfig spigotConfig,
        final Ranges ranges,
        final double adaptiveMultiplier
    ) {
        if (defaultRange == 0) {
            return 0;
        }
        if (entity instanceof EnderDragon) {
            // Preserve Paper's EnderDragon view-distance exemption.
            return ((ServerLevel) entity.level()).getChunkSource().chunkMap.serverViewDistance << 4;
        }
        return computeRange(classify(entity), defaultRange, SpigotDefaults.from(spigotConfig), ranges, adaptiveMultiplier);
    }

    /**
     * Resolves the effective tracking range in blocks for a live Minecraft entity using Paper's
     * stock {@code spigot.yml} defaults as fallback.
     */
    public static int getEntityTrackingRange(
        final Entity entity,
        final int defaultRange,
        final Ranges ranges,
        final double adaptiveMultiplier
    ) {
        return getEntityTrackingRange(entity, defaultRange, entity.level().spigotConfig, ranges, adaptiveMultiplier);
    }

    /**
     * Pure tracking-range computation applying {@code adaptiveMultiplier} strictly to scalable
     * categories ({@link Category#DECORATION} and {@link Category#ITEMS}), using Paper's default
     * {@code spigot.yml} values for inherited ({@code -1}) categories.
     */
    public static int computeRange(
        final Category category,
        final int defaultRange,
        final Ranges ranges,
        final double adaptiveMultiplier
    ) {
        return computeRange(category, defaultRange, SpigotDefaults.paperDefaults(), ranges, adaptiveMultiplier);
    }

    /**
     * Pure tracking-range computation honoring explicit {@code spigotDefaults} for any category
     * configured as {@code -1} (inherit), and scaling strictly {@link Category#DECORATION} and
     * {@link Category#ITEMS}.
     */
    public static int computeRange(
        final Category category,
        final int defaultRange,
        final SpigotDefaults spigotDefaults,
        final Ranges ranges,
        final double adaptiveMultiplier
    ) {
        if (defaultRange == 0) {
            return 0;
        }
        final int base = ranges.resolveBaseRange(category, spigotDefaults);
        if (!category.isScalable() || base <= 0) {
            return base;
        }
        final double clampedMultiplier = Math.max(0.25, Math.min(1.0, adaptiveMultiplier));
        if (clampedMultiplier >= 1.0 - 1.0e-6) {
            return base;
        }
        final int scaled = (int) Math.round(base * clampedMultiplier);
        final int floor = Math.min(base, MIN_SCALED_RANGE_FLOOR);
        return Math.max(floor, scaled);
    }
}
