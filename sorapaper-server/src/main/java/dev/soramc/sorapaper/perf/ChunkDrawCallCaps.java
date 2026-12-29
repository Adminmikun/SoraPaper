/*
 * SoraPaper — High-Performance Paper 26.2 Fork
 * Copyright (C) 2026 SoraMC / Adminmikun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package dev.soramc.sorapaper.perf;

import ca.spottedleaf.moonrise.patches.chunk_system.level.ChunkSystemLevel;
import ca.spottedleaf.moonrise.patches.chunk_system.level.entity.ChunkEntitySlices;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.AbstractBannerBlock;
import net.minecraft.world.level.block.AbstractChestBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.SignBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.entity.BlockEntityTypes;
import net.minecraft.world.level.chunk.LevelChunk;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Runtime per-chunk draw-call cap evaluator protecting clients from FPS collapse caused by dense
 * ItemFrames, ArmorStands, FallingBlocks, or (optionally) BlockEntities.
 *
 * <p>Unlike Paper's {@code entity-per-chunk-save-limit} (which only runs during chunk save/load and
 * does not cover BlockEntities), this helper evaluates limits at runtime placement/spawn time while
 * preserving survival invariants:
 * <ul>
 *   <li>{@code chest}, {@code sign}, and {@code banner} default to {@code -1} (disabled) so
 *       survival storage halls and Litematica schematics are never disrupted.</li>
 *   <li>Existing containers/BlockEntities are never deleted on chunk load.</li>
 *   <li>Entities carrying foreign PersistentDataContainer keys or scoreboard tags (e.g.
 *       {@code SoraPet}, {@code FancyHolograms}, {@code EliteMobs}) are exempt when
 *       {@code exemptForeignPdc} is enabled.</li>
 *   <li>Staff / trusted builders with {@link #BYPASS_PERMISSION} bypass caps cleanly.</li>
 * </ul>
 */
public final class ChunkDrawCallCaps {

    public static final String BYPASS_PERMISSION = "sorapaper.bypass.chunk-caps";

    public enum CapType {
        ITEM_FRAME,
        ARMOR_STAND,
        FALLING_BLOCK,
        CHEST,
        SIGN,
        BANNER
    }

    /**
     * Per-chunk runtime cap limits matching {@code fps.chunk-caps.*} in {@code config/sorapaper.yml}.
     * Any value {@code < 0} disables that cap completely.
     */
    public record Limits(
        int itemFrame,
        int armorStand,
        int fallingBlock,
        int chest,
        int sign,
        int banner,
        boolean exemptForeignPdc
    ) {
        public static Limits defaults() {
            return new Limits(128, 96, 64, -1, -1, -1, true);
        }

        public int limitFor(final CapType type) {
            return switch (type) {
                case ITEM_FRAME -> this.itemFrame;
                case ARMOR_STAND -> this.armorStand;
                case FALLING_BLOCK -> this.fallingBlock;
                case CHEST -> this.chest;
                case SIGN -> this.sign;
                case BANNER -> this.banner;
            };
        }

        public boolean hasAnyBlockEntityCap() {
            return this.chest >= 0 || this.sign >= 0 || this.banner >= 0;
        }
    }

    private ChunkDrawCallCaps() {
    }

    /**
     * Pure cap decision helper (zero Minecraft dependencies, unit-testable directly).
     *
     * @return {@code true} if placement/spawning should be blocked because the chunk is at or above cap
     */
    public static boolean shouldBlock(
        final @Nullable CapType type,
        final int currentCountInChunk,
        final boolean hasBypassPermission,
        final boolean hasForeignPdc,
        final Limits limits
    ) {
        if (type == null || hasBypassPermission) {
            return false;
        }
        final int cap = limits.limitFor(type);
        if (cap < 0) {
            return false;
        }
        if (limits.exemptForeignPdc() && hasForeignPdc) {
            return false;
        }
        return currentCountInChunk >= cap;
    }

    /**
     * Maps a Minecraft {@link EntityType} to its draw-call {@link CapType}, or {@code null} if
     * uncapped.
     */
    public static @Nullable CapType classifyEntityType(final @Nullable EntityType<?> entityType) {
        if (entityType == null) {
            return null;
        }
        if (entityType == EntityTypes.ITEM_FRAME || entityType == EntityTypes.GLOW_ITEM_FRAME) {
            return CapType.ITEM_FRAME;
        }
        if (entityType == EntityTypes.ARMOR_STAND) {
            return CapType.ARMOR_STAND;
        }
        if (entityType == EntityTypes.FALLING_BLOCK) {
            return CapType.FALLING_BLOCK;
        }
        return null;
    }

    /**
     * Maps a Minecraft {@link BlockEntityType} to its draw-call {@link CapType}, or {@code null} if
     * uncapped.
     */
    public static @Nullable CapType classifyBlockEntityType(final @Nullable BlockEntityType<?> blockEntityType) {
        if (blockEntityType == null) {
            return null;
        }
        if (blockEntityType == BlockEntityTypes.CHEST
            || blockEntityType == BlockEntityTypes.TRAPPED_CHEST
            || blockEntityType == BlockEntityTypes.ENDER_CHEST) {
            return CapType.CHEST;
        }
        if (blockEntityType == BlockEntityTypes.SIGN || blockEntityType == BlockEntityTypes.HANGING_SIGN) {
            return CapType.SIGN;
        }
        if (blockEntityType == BlockEntityTypes.BANNER) {
            return CapType.BANNER;
        }
        return null;
    }

    /**
     * Maps a placed {@link Block} to its draw-call {@link CapType}
     * without instantiating a BlockEntity first.
     */
    public static @Nullable CapType classifyBlock(final @Nullable Block block) {
        if (block == null) {
            return null;
        }
        if (block instanceof AbstractChestBlock<?>) {
            return CapType.CHEST;
        }
        if (block instanceof SignBlock) {
            return CapType.SIGN;
        }
        if (block instanceof AbstractBannerBlock) {
            return CapType.BANNER;
        }
        return null;
    }

    /**
     * Returns {@code true} if a block of {@code block} (matching Chest/Sign/Banner) may be placed
     * in {@code chunk} under {@code limits}. Short-circuits in O(1) when all BlockEntity caps are
     * disabled ({@code -1}).
     */
    public static boolean canPlaceBlock(
        final LevelChunk chunk,
        final Block block,
        final boolean hasBypassPermission,
        final Limits limits
    ) {
        if (hasBypassPermission || !limits.hasAnyBlockEntityCap()) {
            return true;
        }
        final CapType capType = classifyBlock(block);
        if (capType == null) {
            return true;
        }
        final int cap = limits.limitFor(capType);
        if (cap < 0) {
            return true;
        }
        if (cap == 0) {
            return false;
        }
        int count = 0;
        for (final BlockEntity existing : chunk.getBlockEntities().values()) {
            if (existing != null && !existing.isRemoved() && classifyBlockEntityType(existing.getType()) == capType) {
                if (++count >= cap) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Checks whether {@code entity} carries plugin-owned PersistentDataContainer keys or scoreboard
     * tags without eagerly instantiating a {@link CraftEntity} wrapper if none exists yet.
     */
    public static boolean hasForeignPdc(final @Nullable Entity entity) {
        if (entity == null) {
            return false;
        }
        if (!entity.entityTags().isEmpty()) {
            return true;
        }
        final CraftEntity craft = entity.getBukkitEntityRaw();
        return craft != null && !craft.getPersistentDataContainer().isEmpty();
    }

    /**
     * Returns {@code true} if an entity of {@code entityType} may be placed or spawned in
     * {@code chunkPos} under {@code limits}.
     */
    public static boolean canPlaceOrSpawnEntity(
        final ServerLevel level,
        final ChunkPos chunkPos,
        final EntityType<?> entityType,
        final boolean hasBypassPermission,
        final boolean hasForeignPdc,
        final Limits limits
    ) {
        return canPlaceOrSpawnEntity(level, chunkPos.x(), chunkPos.z(), entityType, hasBypassPermission, hasForeignPdc, limits);
    }

    /**
     * Zero-allocation chunk-coordinate overload of {@link #canPlaceOrSpawnEntity}.
     */
    public static boolean canPlaceOrSpawnEntity(
        final ServerLevel level,
        final int chunkX,
        final int chunkZ,
        final EntityType<?> entityType,
        final boolean hasBypassPermission,
        final boolean hasForeignPdc,
        final Limits limits
    ) {
        final CapType capType = classifyEntityType(entityType);
        if (capType == null || hasBypassPermission) {
            return true;
        }
        final int cap = limits.limitFor(capType);
        if (cap < 0) {
            return true;
        }
        if (limits.exemptForeignPdc() && hasForeignPdc) {
            return true;
        }
        if (cap == 0) {
            return false;
        }

        final ChunkEntitySlices slices = ((ChunkSystemLevel) level)
            .moonrise$getEntityLookup()
            .getChunk(chunkX, chunkZ);
        if (slices == null) {
            return true;
        }

        int count = 0;
        final List<Entity> entities = slices.getAllEntities();
        for (int i = 0, size = entities.size(); i < size; i++) {
            final Entity existing = entities.get(i);
            if (existing != null && !existing.isRemoved() && classifyEntityType(existing.getType()) == capType) {
                if (++count >= cap) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Returns {@code true} if a BlockEntity of {@code blockEntityType} may be placed in
     * {@code chunk} under {@code limits}. Short-circuits in O(1) when the cap is {@code -1}.
     */
    public static boolean canPlaceBlockEntity(
        final LevelChunk chunk,
        final BlockEntityType<?> blockEntityType,
        final boolean hasBypassPermission,
        final Limits limits
    ) {
        final CapType capType = classifyBlockEntityType(blockEntityType);
        if (capType == null || hasBypassPermission) {
            return true;
        }
        final int cap = limits.limitFor(capType);
        if (cap < 0) {
            return true;
        }
        if (cap == 0) {
            return false;
        }

        int count = 0;
        for (final BlockEntity existing : chunk.getBlockEntities().values()) {
            if (existing != null && !existing.isRemoved() && classifyBlockEntityType(existing.getType()) == capType) {
                if (++count >= cap) {
                    return false;
                }
            }
        }
        return true;
    }
}
