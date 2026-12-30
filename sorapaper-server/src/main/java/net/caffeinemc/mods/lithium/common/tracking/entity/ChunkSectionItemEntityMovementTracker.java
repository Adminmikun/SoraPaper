package net.caffeinemc.mods.lithium.common.tracking.entity;

import ca.spottedleaf.concurrentutil.map.concurrent.longs.ConcurrentChainedLong2ReferenceHashTable;
import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import net.caffeinemc.mods.lithium.common.util.tuples.WorldSectionBox;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntitySelector;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class ChunkSectionItemEntityMovementTracker extends ChunkSectionEntityMovementTracker {
    /**
     * Retained for binary compatibility only; SoraPaper registers trackers in per-{@link ServerLevel}
     * primitive {@code long} tables ({@code ServerLevel#sorapaper$itemEntityTrackers}) to avoid
     * per-move {@link ChunkSectionIdentifier} heap allocations and cross-world map contention.
     */
    public static final Map<ChunkSectionIdentifier, ChunkSectionItemEntityMovementTracker> itemEntityMovementTrackerMap = new ConcurrentHashMap<>();

    private final @Nullable ConcurrentChainedLong2ReferenceHashTable<ChunkSectionItemEntityMovementTracker> worldTable;

    public ChunkSectionItemEntityMovementTracker(long sectionKey, UUID levelId) {
        super(sectionKey, levelId);
        this.worldTable = null;
    }

    private ChunkSectionItemEntityMovementTracker(
        long sectionKey,
        ConcurrentChainedLong2ReferenceHashTable<ChunkSectionItemEntityMovementTracker> worldTable
    ) {
        super(sectionKey);
        this.worldTable = worldTable;
    }

    @Override
    public void unregister() {
        this.userCount--;
        if (this.userCount <= 0) {
            if (this.worldTable != null) {
                this.worldTable.remove(this.sectionKey, this);
            } else if (this.identifier != null) {
                itemEntityMovementTrackerMap.remove(this.identifier, this);
            }
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static @NotNull List<ItemEntity> getEntities(@NotNull Level level, AABB boundingBox) {
        return level.getEntitiesOfClass((Class) ItemEntity.class, boundingBox, EntitySelector.ENTITY_STILL_ALIVE);
    }

    // Leaf / SoraPaper start - Zero-allocation per-ServerLevel primitive long tracker array
    public static ChunkSectionItemEntityMovementTracker[] registerAt(ServerLevel world, AABB interactionArea) {
        WorldSectionBox worldSectionBox = WorldSectionBox.entityAccessBox(world, interactionArea);
        ConcurrentChainedLong2ReferenceHashTable<ChunkSectionItemEntityMovementTracker> table = world.sorapaper$itemEntityTrackers;

        if (worldSectionBox.chunkX1() == worldSectionBox.chunkX2() &&
            worldSectionBox.chunkY1() == worldSectionBox.chunkY2() &&
            worldSectionBox.chunkZ1() == worldSectionBox.chunkZ2()) {
            return new ChunkSectionItemEntityMovementTracker[]{registerAt(
                table,
                CoordinateUtils.getChunkSectionKey(worldSectionBox.chunkX1(), worldSectionBox.chunkY1(), worldSectionBox.chunkZ1())
            )};
        }

        int count = 0;
        int sizeX = worldSectionBox.chunkX2() - worldSectionBox.chunkX1() + 1;
        int sizeY = worldSectionBox.chunkY2() - worldSectionBox.chunkY1() + 1;
        int sizeZ = worldSectionBox.chunkZ2() - worldSectionBox.chunkZ1() + 1;
        ChunkSectionItemEntityMovementTracker[] trackers = new ChunkSectionItemEntityMovementTracker[sizeX * sizeY * sizeZ];

        for (int x = worldSectionBox.chunkX1(); x <= worldSectionBox.chunkX2(); x++) {
            for (int y = worldSectionBox.chunkY1(); y <= worldSectionBox.chunkY2(); y++) {
                for (int z = worldSectionBox.chunkZ1(); z <= worldSectionBox.chunkZ2(); z++) {
                    trackers[count++] = registerAt(table, CoordinateUtils.getChunkSectionKey(x, y, z));
                }
            }
        }

        return trackers;
    }

    public static @NotNull ChunkSectionItemEntityMovementTracker registerAt(
        @NotNull ConcurrentChainedLong2ReferenceHashTable<ChunkSectionItemEntityMovementTracker> table,
        long key
    ) {
        ChunkSectionItemEntityMovementTracker tracker = table.get(key);
        if (tracker == null) {
            ChunkSectionItemEntityMovementTracker created = new ChunkSectionItemEntityMovementTracker(key, table);
            ChunkSectionItemEntityMovementTracker existing = table.putIfAbsent(key, created);
            tracker = existing != null ? existing : created;
        }
        tracker.register();
        return tracker;
    }

    public static void notifyMovement(
        @NotNull ConcurrentChainedLong2ReferenceHashTable<ChunkSectionItemEntityMovementTracker> table,
        long sectionKey,
        long gameTime
    ) {
        if (table.isEmpty()) {
            return;
        }
        ChunkSectionItemEntityMovementTracker tracker = table.get(sectionKey);
        if (tracker != null) {
            tracker.notifyAllListeners(gameTime);
        }
    }
    // Leaf / SoraPaper end
}
