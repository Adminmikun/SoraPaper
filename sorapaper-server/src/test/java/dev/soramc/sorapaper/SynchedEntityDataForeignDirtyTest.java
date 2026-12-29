/*
 * SoraPaper — High-Performance Paper 26.2 Fork
 * Copyright (C) 2026 SoraMC / Adminmikun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package dev.soramc.sorapaper;

import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializer;
import net.minecraft.network.syncher.SyncedDataHolder;
import net.minecraft.network.syncher.SynchedEntityData;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression tests for the Slice {@code isForeignDirty} fix (#36-2 / #35-1) ensuring:
 * <ul>
 *   <li>Normal {@code set(accessor, value)} ({@code foreignValue == null}) marks both {@code isDirty}
 *       and {@code isForeignDirty} so entities with {@code updateInterval == Integer.MAX_VALUE}
 *       (AreaEffectCloud, EndCrystal, Painting) and all regular mobs sync immediately.</li>
 *   <li>{@code packDirty()} resets both {@code isDirty} and {@code isForeignDirty} so
 *       {@code ServerPlayer} (which skips {@code packForeignDirty}) never sticks permanently dirty.</li>
 *   <li>Slice foreign-value obfuscation still skips foreign-dirty updates when only the private
 *       value changes while the foreign value remains constant.</li>
 * </ul>
 */
class SynchedEntityDataForeignDirtyTest {

    private static final EntityDataSerializer<Integer> TEST_INT_SERIALIZER =
        EntityDataSerializer.forValueType(ByteBufCodecs.VAR_INT);

    private static final EntityDataAccessor<Integer> NORMAL_FIELD =
        new EntityDataAccessor<>(0, TEST_INT_SERIALIZER);
    private static final EntityDataAccessor<Integer> FOREIGN_OBFUSCATED_FIELD =
        new EntityDataAccessor<>(1, TEST_INT_SERIALIZER);

    private static final class DummyHolder implements SyncedDataHolder {
        @Override
        public void onSyncedDataUpdated(final EntityDataAccessor<?> accessor) {
        }

        @Override
        public void onSyncedDataUpdated(final List<SynchedEntityData.DataValue<?>> values) {
        }
    }

    private static SynchedEntityData createData() throws Exception {
        final SynchedEntityData.DataItem<?>[] items = new SynchedEntityData.DataItem<?>[]{
            new SynchedEntityData.DataItem<>(NORMAL_FIELD, 0),
            new SynchedEntityData.DataItem<>(FOREIGN_OBFUSCATED_FIELD, 300)
        };
        final Constructor<SynchedEntityData> ctor =
            SynchedEntityData.class.getDeclaredConstructor(SyncedDataHolder.class, SynchedEntityData.DataItem[].class);
        ctor.setAccessible(true);
        return ctor.newInstance(new DummyHolder(), items);
    }

    @Test
    void normalSetAndMarkDirtyMarkForeignDirtyAndPackDirtyClearsBothFlags() throws Exception {
        final SynchedEntityData data = createData();
        assertFalse(data.isDirty());
        assertFalse(data.isForeignDirty());

        // Normal metadata change (foreignValue == null) must trigger immediate sync via isForeignDirty too
        data.set(NORMAL_FIELD, 42);
        assertTrue(data.isDirty());
        assertTrue(data.isForeignDirty());

        // Simulating ServerPlayer (which calls packDirty without packForeignDirty): BOTH flags must clear!
        final List<SynchedEntityData.DataValue<?>> packed = data.packDirty();
        assertNotNull(packed);
        assertEquals(1, packed.size());
        assertEquals(42, packed.getFirst().value());
        assertFalse(data.isDirty());
        assertFalse(data.isForeignDirty());

        // Explicit markDirty must also set both flags and clear cleanly on packDirty
        data.markDirty(NORMAL_FIELD);
        assertTrue(data.isDirty());
        assertTrue(data.isForeignDirty());
        assertNotNull(data.packDirty());
        assertFalse(data.isDirty());
        assertFalse(data.isForeignDirty());
    }

    @Test
    void foreignObfuscatedSetSuppressesRedundantForeignUpdatesAndNeverSticksServerPlayerDirty() throws Exception {
        final SynchedEntityData data = createData();

        // First obfuscated update sets foreignValue=300 (foreignValue was null -> marks foreign dirty once)
        data.set(FOREIGN_OBFUSCATED_FIELD, 290, 300);
        assertTrue(data.isDirty());
        assertTrue(data.isForeignDirty());

        final List<SynchedEntityData.DataValue<?>> firstPacked = data.packDirty();
        assertNotNull(firstPacked);
        // After packDirty alone (ServerPlayer path), isForeignDirty is already cleared!
        assertFalse(data.isForeignDirty());

        final List<SynchedEntityData.DataValue<?>> firstForeign = data.packForeignDirty(firstPacked);
        assertNotNull(firstForeign);
        assertEquals(1, firstForeign.size());
        assertEquals(300, firstForeign.getFirst().value());

        // Subsequent private-only change (290 -> 280 while foreignValue stays 300):
        // isDirty=true (for self), but isForeignDirty MUST remain false (foreign packet omitted!)
        data.set(FOREIGN_OBFUSCATED_FIELD, 280, 300);
        assertTrue(data.isDirty());
        assertFalse(data.isForeignDirty());

        final List<SynchedEntityData.DataValue<?>> secondPacked = data.packDirty();
        assertNotNull(secondPacked);
        assertNull(data.packForeignDirty(secondPacked));
        assertFalse(data.isDirty());
        assertFalse(data.isForeignDirty());
    }
}
