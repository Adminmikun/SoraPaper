/*
 * SoraPaper — High-Performance Paper 26.2 Fork
 * Copyright (C) 2026 SoraMC / Adminmikun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package dev.soramc.sorapaper;

import dev.soramc.sorapaper.perf.TrackingRangeSplit;
import dev.soramc.sorapaper.perf.TrackingRangeSplit.Category;
import dev.soramc.sorapaper.perf.TrackingRangeSplit.Ranges;
import dev.soramc.sorapaper.perf.TrackingRangeSplit.SpigotDefaults;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.animal.allay.Allay;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.decoration.GlowItemFrame;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.decoration.painting.Painting;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.projectile.arrow.AbstractArrow;
import net.minecraft.world.entity.projectile.throwableitemprojectile.ThrownEnderpearl;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TrackingRangeSplitTest {

    @Test
    void separatesPvpProjectilesAndAllaysFromScalableDecorationAndItems() {
        assertEquals(Category.PLAYERS, TrackingRangeSplit.classifyEntityClass(ServerPlayer.class));
        assertEquals(Category.PROJECTILES, TrackingRangeSplit.classifyEntityClass(AbstractArrow.class));
        assertEquals(Category.PROJECTILES, TrackingRangeSplit.classifyEntityClass(ThrownEnderpearl.class));
        assertEquals(Category.PROJECTILES, TrackingRangeSplit.classifyEntityClass(PrimedTnt.class));
        assertEquals(Category.PROJECTILES, TrackingRangeSplit.classifyEntityClass(EnderDragon.class));
        assertEquals(Category.ALLAY, TrackingRangeSplit.classifyEntityClass(Allay.class));

        assertEquals(Category.DECORATION, TrackingRangeSplit.classifyEntityClass(ArmorStand.class));
        assertEquals(Category.DECORATION, TrackingRangeSplit.classifyEntityClass(ItemFrame.class));
        assertEquals(Category.DECORATION, TrackingRangeSplit.classifyEntityClass(GlowItemFrame.class));
        assertEquals(Category.DECORATION, TrackingRangeSplit.classifyEntityClass(Painting.class));
        assertEquals(Category.DECORATION, TrackingRangeSplit.classifyEntityClass(Marker.class));

        assertEquals(Category.ITEMS, TrackingRangeSplit.classifyEntityClass(ItemEntity.class));
        assertEquals(Category.ITEMS, TrackingRangeSplit.classifyEntityClass(ExperienceOrb.class));
        assertEquals(Category.DISPLAY, TrackingRangeSplit.classifyEntityClass(Display.TextDisplay.class));
    }

    @Test
    void defaultsInheritSpigotYmlPaperRangesSoArchersAtSixtyBlocksStayVisible() {
        final Ranges ranges = Ranges.defaults();
        final double stressedMultiplier = 0.65;

        assertEquals(-1, ranges.players());
        assertEquals(-1, ranges.projectiles());
        assertEquals(-1, ranges.monsters());
        assertEquals(-1, ranges.animals());
        assertEquals(-1, ranges.display());
        assertEquals(32, ranges.decoration());
        assertEquals(28, ranges.items());

        assertFalse(Category.PLAYERS.isScalable());
        assertFalse(Category.PROJECTILES.isScalable());
        assertFalse(Category.ALLAY.isScalable());
        assertFalse(Category.MONSTERS.isScalable());
        assertFalse(Category.ANIMALS.isScalable());
        assertFalse(Category.DISPLAY.isScalable());
        assertFalse(Category.OTHER.isScalable());

        // Paper default spigot.yml ranges: players=128 (archer at 60 blocks is ALWAYS visible!),
        // projectiles/other=64, monsters/animals=48, display=128
        assertEquals(128, TrackingRangeSplit.computeRange(Category.PLAYERS, 64, ranges, stressedMultiplier));
        assertEquals(64, TrackingRangeSplit.computeRange(Category.PROJECTILES, 64, ranges, stressedMultiplier));
        assertEquals(48, TrackingRangeSplit.computeRange(Category.ALLAY, 64, ranges, stressedMultiplier));
        assertEquals(48, TrackingRangeSplit.computeRange(Category.MONSTERS, 64, ranges, stressedMultiplier));
        assertEquals(128, TrackingRangeSplit.computeRange(Category.DISPLAY, 64, ranges, stressedMultiplier));
    }

    @Test
    void respectsCustomSpigotYmlDefaultsUnlessExplicitlyOverridden() {
        final SpigotDefaults customSpigot = new SpigotDefaults(96, 40, 36, 80, 24, 56);
        final Ranges defaults = Ranges.defaults();

        // Inherited (-1) categories read directly from customSpigot
        assertEquals(96, TrackingRangeSplit.computeRange(Category.PLAYERS, 64, customSpigot, defaults, 0.65));
        assertEquals(56, TrackingRangeSplit.computeRange(Category.PROJECTILES, 64, customSpigot, defaults, 0.65));
        assertEquals(40, TrackingRangeSplit.computeRange(Category.MONSTERS, 64, customSpigot, defaults, 0.65));
        assertEquals(36, TrackingRangeSplit.computeRange(Category.ANIMALS, 64, customSpigot, defaults, 0.65));
        assertEquals(36, TrackingRangeSplit.computeRange(Category.ALLAY, 64, customSpigot, defaults, 0.65));
        assertEquals(80, TrackingRangeSplit.computeRange(Category.DISPLAY, 64, customSpigot, defaults, 0.65));
        assertEquals(56, TrackingRangeSplit.computeRange(Category.OTHER, 64, customSpigot, defaults, 0.65));

        // Explicit positive override beats spigot.yml cleanly
        final Ranges explicit = new Ranges(64, 72, -1, -1, -1, -1, -1, -1);
        assertEquals(64, TrackingRangeSplit.computeRange(Category.PLAYERS, 64, customSpigot, explicit, 0.65));
        assertEquals(72, TrackingRangeSplit.computeRange(Category.PROJECTILES, 64, customSpigot, explicit, 0.65));
        // When decoration/items are -1, they inherit spigot.misc (24) and still scale under load (24*0.65=16)
        assertEquals(24, TrackingRangeSplit.computeRange(Category.DECORATION, 64, customSpigot, explicit, 1.0));
        assertEquals(16, TrackingRangeSplit.computeRange(Category.DECORATION, 64, customSpigot, explicit, 0.65));
        assertEquals(16, TrackingRangeSplit.computeRange(Category.ITEMS, 64, customSpigot, explicit, 0.65));
    }

    @Test
    void scalesOnlyDecorationAndItemsWithSafeMinimumFloor() {
        final Ranges ranges = Ranges.defaults(); // decoration=32, items=28

        assertTrue(Category.DECORATION.isScalable());
        assertTrue(Category.ITEMS.isScalable());

        // Full multiplier 1.0 -> exact configured range
        assertEquals(32, TrackingRangeSplit.computeRange(Category.DECORATION, 64, ranges, 1.0));
        assertEquals(28, TrackingRangeSplit.computeRange(Category.ITEMS, 64, ranges, 1.0));

        // Stressed multiplier 0.65 -> 32 * 0.65 = 21, 28 * 0.65 = 18
        assertEquals(21, TrackingRangeSplit.computeRange(Category.DECORATION, 64, ranges, 0.65));
        assertEquals(18, TrackingRangeSplit.computeRange(Category.ITEMS, 64, ranges, 0.65));

        // Extreme multiplier clamped + floored at MIN_SCALED_RANGE_FLOOR (16 blocks)
        assertEquals(TrackingRangeSplit.MIN_SCALED_RANGE_FLOOR, TrackingRangeSplit.computeRange(Category.ITEMS, 64, ranges, 0.25));

        // Respects Mojang defaultRange == 0 (untracked entities)
        assertEquals(0, TrackingRangeSplit.computeRange(Category.ITEMS, 0, ranges, 1.0));
    }
}
