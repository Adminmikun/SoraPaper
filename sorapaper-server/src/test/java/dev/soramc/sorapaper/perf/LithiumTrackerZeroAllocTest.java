package dev.soramc.sorapaper.perf;

import ca.spottedleaf.concurrentutil.map.concurrent.longs.ConcurrentChainedLong2ReferenceHashTable;
import net.caffeinemc.mods.lithium.common.tracking.entity.ChunkSectionInventoryEntityTracker;
import net.caffeinemc.mods.lithium.common.tracking.entity.ChunkSectionItemEntityMovementTracker;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LithiumTrackerZeroAllocTest {

    @Test
    void itemTrackerRegistersDeduplicatesNotifiesAndUnregistersCleanly() {
        final ConcurrentChainedLong2ReferenceHashTable<ChunkSectionItemEntityMovementTracker> table =
            new ConcurrentChainedLong2ReferenceHashTable<>();
        final long sectionKey = 0x1234_5678_9ABC_DEF0L;

        // Empty-table fast path must be a safe no-op
        ChunkSectionItemEntityMovementTracker.notifyMovement(table, sectionKey, 100L);
        assertTrue(table.isEmpty());

        final ChunkSectionItemEntityMovementTracker first = ChunkSectionItemEntityMovementTracker.registerAt(table, sectionKey);
        final ChunkSectionItemEntityMovementTracker second = ChunkSectionItemEntityMovementTracker.registerAt(table, sectionKey);
        assertSame(first, second, "Multiple hoppers in the same section must share one tracker");
        assertEquals(1, table.size());
        assertEquals(sectionKey, first.getSectionKey());
        assertTrue(first.isUnchangedSince(0L));

        final AtomicInteger notifications = new AtomicInteger();
        first.listenToEntityMovementOnce(notifications::incrementAndGet);

        // Unrelated section must not wake listeners
        ChunkSectionItemEntityMovementTracker.notifyMovement(table, sectionKey + 1L, 50L);
        assertEquals(0, notifications.get());
        assertTrue(first.isUnchangedSince(0L));

        // Matching section wakes listener once and updates lastChangeTime
        ChunkSectionItemEntityMovementTracker.notifyMovement(table, sectionKey, 50L);
        assertEquals(1, notifications.get());
        assertFalse(first.isUnchangedSince(49L));
        assertTrue(first.isUnchangedSince(50L));

        // Second notification without re-listening does not fire stale listener
        ChunkSectionItemEntityMovementTracker.notifyMovement(table, sectionKey, 60L);
        assertEquals(1, notifications.get());

        // First unregister keeps entry alive while second user remains
        first.unregister();
        assertEquals(1, table.size());

        // Second unregister drops userCount to 0 and removes entry cleanly
        second.unregister();
        assertTrue(table.isEmpty(), "Table must be empty once all hoppers unregister");
    }

    @Test
    void inventoryTrackerIsolatesTablesAndUnregistersCleanly() {
        final ConcurrentChainedLong2ReferenceHashTable<ChunkSectionInventoryEntityTracker> worldA =
            new ConcurrentChainedLong2ReferenceHashTable<>();
        final ConcurrentChainedLong2ReferenceHashTable<ChunkSectionInventoryEntityTracker> worldB =
            new ConcurrentChainedLong2ReferenceHashTable<>();
        final long sameSectionKey = 42L;

        final ChunkSectionInventoryEntityTracker trackerA = ChunkSectionInventoryEntityTracker.registerAt(worldA, sameSectionKey);
        final ChunkSectionInventoryEntityTracker trackerB = ChunkSectionInventoryEntityTracker.registerAt(worldB, sameSectionKey);

        final AtomicInteger countA = new AtomicInteger();
        final AtomicInteger countB = new AtomicInteger();
        trackerA.listenToEntityMovementOnce(countA::incrementAndGet);
        trackerB.listenToEntityMovementOnce(countB::incrementAndGet);

        // Movement in worldA must not wake worldB even on identical sectionKey
        ChunkSectionInventoryEntityTracker.notifyMovement(worldA, sameSectionKey, 10L);
        assertEquals(1, countA.get());
        assertEquals(0, countB.get());

        trackerA.unregister();
        assertTrue(worldA.isEmpty());
        assertEquals(1, worldB.size());

        trackerB.unregister();
        assertTrue(worldB.isEmpty());
    }
}
