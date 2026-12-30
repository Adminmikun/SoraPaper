package net.caffeinemc.mods.lithium.common.tracking.entity;

import ca.spottedleaf.concurrentutil.map.concurrent.longs.ConcurrentChainedLong2ReferenceHashTable;
import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import net.caffeinemc.mods.lithium.common.util.tuples.WorldSectionBox;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.entity.EntitySelector;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class ChunkSectionInventoryEntityTracker extends ChunkSectionEntityMovementTracker {
    /**
     * Retained for binary compatibility only; SoraPaper registers trackers in per-{@link ServerLevel}
     * primitive {@code long} tables ({@code ServerLevel#sorapaper$containerEntityTrackers}) to avoid
     * per-move {@link ChunkSectionIdentifier} heap allocations and cross-world map contention.
     */
    public static final Map<ChunkSectionIdentifier, ChunkSectionInventoryEntityTracker> containerEntityMovementTrackerMap = new ConcurrentHashMap<>();

    private final @Nullable ConcurrentChainedLong2ReferenceHashTable<ChunkSectionInventoryEntityTracker> worldTable;

    public ChunkSectionInventoryEntityTracker(long sectionKey, UUID levelId) {
        super(sectionKey, levelId);
        this.worldTable = null;
    }

    private ChunkSectionInventoryEntityTracker(
        long sectionKey,
        ConcurrentChainedLong2ReferenceHashTable<ChunkSectionInventoryEntityTracker> worldTable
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
                containerEntityMovementTrackerMap.remove(this.identifier, this);
            }
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static @NotNull List<Container> getEntities(@NotNull Level level, AABB boundingBox) {
        return level.getEntitiesOfClass((Class) Container.class, boundingBox, EntitySelector.CONTAINER_ENTITY_SELECTOR);
    }

    // Leaf / SoraPaper start - Zero-allocation per-ServerLevel primitive long tracker array
    public static ChunkSectionInventoryEntityTracker[] registerAt(ServerLevel world, AABB interactionArea) {
        WorldSectionBox worldSectionBox = WorldSectionBox.entityAccessBox(world, interactionArea);
        ConcurrentChainedLong2ReferenceHashTable<ChunkSectionInventoryEntityTracker> table = world.sorapaper$containerEntityTrackers;

        if (worldSectionBox.chunkX1() == worldSectionBox.chunkX2() &&
            worldSectionBox.chunkY1() == worldSectionBox.chunkY2() &&
            worldSectionBox.chunkZ1() == worldSectionBox.chunkZ2()) {
            return new ChunkSectionInventoryEntityTracker[]{registerAt(
                table,
                CoordinateUtils.getChunkSectionKey(worldSectionBox.chunkX1(), worldSectionBox.chunkY1(), worldSectionBox.chunkZ1())
            )};
        }

        int count = 0;
        int sizeX = worldSectionBox.chunkX2() - worldSectionBox.chunkX1() + 1;
        int sizeY = worldSectionBox.chunkY2() - worldSectionBox.chunkY1() + 1;
        int sizeZ = worldSectionBox.chunkZ2() - worldSectionBox.chunkZ1() + 1;
        ChunkSectionInventoryEntityTracker[] trackers = new ChunkSectionInventoryEntityTracker[sizeX * sizeY * sizeZ];

        for (int x = worldSectionBox.chunkX1(); x <= worldSectionBox.chunkX2(); x++) {
            for (int y = worldSectionBox.chunkY1(); y <= worldSectionBox.chunkY2(); y++) {
                for (int z = worldSectionBox.chunkZ1(); z <= worldSectionBox.chunkZ2(); z++) {
                    trackers[count++] = registerAt(table, CoordinateUtils.getChunkSectionKey(x, y, z));
                }
            }
        }

        return trackers;
    }

    public static @NotNull ChunkSectionInventoryEntityTracker registerAt(
        @NotNull ConcurrentChainedLong2ReferenceHashTable<ChunkSectionInventoryEntityTracker> table,
        long key
    ) {
        ChunkSectionInventoryEntityTracker tracker = table.get(key);
        if (tracker == null) {
            ChunkSectionInventoryEntityTracker created = new ChunkSectionInventoryEntityTracker(key, table);
            ChunkSectionInventoryEntityTracker existing = table.putIfAbsent(key, created);
            tracker = existing != null ? existing : created;
        }
        tracker.register();
        return tracker;
    }

    public static void notifyMovement(
        @NotNull ConcurrentChainedLong2ReferenceHashTable<ChunkSectionInventoryEntityTracker> table,
        long sectionKey,
        long gameTime
    ) {
        if (table.isEmpty()) {
            return;
        }
        ChunkSectionInventoryEntityTracker tracker = table.get(sectionKey);
        if (tracker != null) {
            tracker.notifyAllListeners(gameTime);
        }
    }
    // Leaf / SoraPaper end
}
