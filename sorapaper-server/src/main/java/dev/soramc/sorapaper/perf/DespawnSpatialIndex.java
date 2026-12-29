package dev.soramc.sorapaper.perf;

import io.papermc.paper.configuration.WorldConfiguration;
import io.papermc.paper.configuration.type.DespawnRange;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2IntMap;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.EntitySelector;
import net.minecraft.world.entity.MobCategory;
import org.galemc.gale.util.collection.spatialgrid.despawn.point.CylinderSpatialGrid;
import org.galemc.gale.util.collection.spatialgrid.despawn.point.EllipsoidSpatialGrid;
import org.galemc.gale.util.collection.spatialgrid.despawn.point.SpatialGrid;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Per-world spatial hash index accelerating {@code Mob#checkDespawn()} from {@code O(mobs * players)}
 * to {@code O(mobs + players)} when more than {@value #ACTIVATION_PLAYER_THRESHOLD} spawning-affecting
 * players are present in a world.
 *
 * <p>Powered by Gale's {@link EllipsoidSpatialGrid} and {@link CylinderSpatialGrid} (GPL-3.0).
 * Refreshed once per tick right before {@code ServerLevel#entityTickList.forEach(...)} so player
 * teleports, vanish, gamemode changes, and {@code affectsSpawning} toggles can never go stale.</p>
 */
public final class DespawnSpatialIndex {
    public static final int ACTIVATION_PLAYER_THRESHOLD = 4;

    private static final MobCategory[] MOB_CATEGORIES = MobCategory.values();

    private SpatialGrid[] grids = new SpatialGrid[0];
    private int[] softGridIndex = new int[MOB_CATEGORIES.length];
    private int[] hardGridIndex = new int[MOB_CATEGORIES.length];
    private double[] softHorizLimitSqr = new double[MOB_CATEGORIES.length];
    private int[] hardMinLimit = new int[MOB_CATEGORIES.length];
    private DespawnRange.Shape configuredShape;
    private boolean initialized = false;

    private final Reference2IntOpenHashMap<Object> playerSlots = new Reference2IntOpenHashMap<>();
    private final Reference2IntOpenHashMap<Object> playerLastSeenTick = new Reference2IntOpenHashMap<>();
    private int refreshGeneration = 0;
    private boolean active = false;

    public DespawnSpatialIndex() {
        this.playerSlots.defaultReturnValue(-1);
        this.playerLastSeenTick.defaultReturnValue(-1);
    }

    public boolean isActive() {
        return this.active;
    }

    public double softHorizontalLimitSquared(final MobCategory category) {
        return this.softHorizLimitSqr[category.ordinal()];
    }

    public int hardMinLimit(final MobCategory category) {
        return this.hardMinLimit[category.ordinal()];
    }

    public boolean hasPlayerWithinSoftRange(
        final MobCategory category,
        final double x, final double y, final double z,
        final int fx, final int fy, final int fz
    ) {
        return this.grids[this.softGridIndex[category.ordinal()]].anyIn(x, y, z, fx, fy, fz) != -1;
    }

    public boolean hasPlayerWithinHardRange(
        final MobCategory category,
        final double x, final double y, final double z,
        final int fx, final int fy, final int fz
    ) {
        return this.grids[this.hardGridIndex[category.ordinal()]].anyIn(x, y, z, fx, fy, fz) != -1;
    }

    public void refreshForTick(final ServerLevel level) {
        this.refreshEntries(
            level.players(),
            EntitySelector.PLAYER_AFFECTS_SPAWNING::test,
            ServerPlayer::getX,
            ServerPlayer::getY,
            ServerPlayer::getZ,
            () -> this.initGrids(level)
        );
    }

    int trackedPlayerCountForTesting() {
        return this.playerSlots.size();
    }

    void initDefaultGridsForTesting() {
        this.configuredShape = DespawnRange.Shape.ELLIPSOID;
        this.grids = new SpatialGrid[] { new EllipsoidSpatialGrid(32, 32, 16), new EllipsoidSpatialGrid(128, 128, 16) };
        for (int i = 0; i < MOB_CATEGORIES.length; i++) {
            this.softGridIndex[i] = 0;
            this.hardGridIndex[i] = 1;
            this.softHorizLimitSqr[i] = 32.0 * 32.0;
            this.hardMinLimit[i] = 128;
        }
        this.initialized = true;
    }

    <T> void refreshEntries(
        final List<T> players,
        final java.util.function.Predicate<T> eligibility,
        final java.util.function.ToDoubleFunction<T> xFn,
        final java.util.function.ToDoubleFunction<T> yFn,
        final java.util.function.ToDoubleFunction<T> zFn,
        final Runnable lazyGridInitializer
    ) {
        if (players.size() <= ACTIVATION_PLAYER_THRESHOLD) {
            if (this.active || !this.playerSlots.isEmpty()) { // SoraPaper - clear tracked players even if active was false (e.g. 4 survival + 1 spectator -> spectator leaves)
                this.clearTrackedPlayers();
                this.active = false;
            }
            return;
        }

        if (!this.initialized) {
            lazyGridInitializer.run();
        }

        final int gen = ++this.refreshGeneration;
        int eligibleCount = 0;
        for (int i = 0, len = players.size(); i < len; i++) {
            final T player = players.get(i);
            if (!eligibility.test(player)) {
                continue;
            }
            eligibleCount++;
            final double x = xFn.applyAsDouble(player);
            final double y = yFn.applyAsDouble(player);
            final double z = zFn.applyAsDouble(player);
            final int fx = Mth.floor(x);
            final int fy = Mth.floor(y);
            final int fz = Mth.floor(z);

            final int existingSlot = this.playerSlots.getInt(player);
            if (existingSlot == -1) {
                int assignedSlot = -1;
                for (final SpatialGrid grid : this.grids) {
                    assignedSlot = grid.add(x, y, z, fx, fy, fz);
                }
                this.playerSlots.put(player, assignedSlot);
            } else {
                for (final SpatialGrid grid : this.grids) {
                    grid.move(existingSlot, x, y, z, fx, fy, fz);
                }
            }
            this.playerLastSeenTick.put(player, gen);
        }

        // Remove any players who left the world or ceased affecting spawning
        if (this.playerSlots.size() != eligibleCount) {
            final Iterator<Reference2IntMap.Entry<Object>> it = this.playerSlots.reference2IntEntrySet().fastIterator();
            while (it.hasNext()) {
                final Reference2IntMap.Entry<Object> entry = it.next();
                final Object p = entry.getKey();
                if (this.playerLastSeenTick.getInt(p) != gen) {
                    final int slot = entry.getIntValue();
                    for (final SpatialGrid grid : this.grids) {
                        grid.remove(slot);
                    }
                    it.remove();
                    this.playerLastSeenTick.removeInt(p);
                }
            }
        }

        this.active = eligibleCount > ACTIVATION_PLAYER_THRESHOLD;
    }

    private void clearTrackedPlayers() {
        if (this.playerSlots.isEmpty()) {
            return;
        }
        for (final Reference2IntMap.Entry<Object> entry : this.playerSlots.reference2IntEntrySet()) {
            final int slot = entry.getIntValue();
            for (final SpatialGrid grid : this.grids) {
                grid.remove(slot);
            }
        }
        this.playerSlots.clear();
        this.playerLastSeenTick.clear();
    }

    private void initGrids(final ServerLevel level) {
        final WorldConfiguration.Entities.Spawning spawning = level.paperConfig().entities.spawning;
        this.configuredShape = spawning.despawnRangeShape;

        final Long2IntOpenHashMap dimToGridIdx = new Long2IntOpenHashMap();
        dimToGridIdx.defaultReturnValue(-1);
        final List<SpatialGrid> gridList = new ArrayList<>(4);

        for (final MobCategory category : MOB_CATEGORIES) {
            final WorldConfiguration.Entities.Spawning.DespawnRangePair pair = spawning.despawnRanges.get(category);
            final int ord = category.ordinal();

            final int softW = Math.max(1, pair.soft().horizontalLimitValue());
            final int softH = Math.max(1, pair.soft().verticalLimitValue());
            final int hardW = Math.max(1, pair.hard().horizontalLimitValue());
            final int hardH = Math.max(1, pair.hard().verticalLimitValue());

            this.softGridIndex[ord] = getOrCreateGrid(dimToGridIdx, gridList, softW, softH, this.configuredShape);
            this.hardGridIndex[ord] = getOrCreateGrid(dimToGridIdx, gridList, hardW, hardH, this.configuredShape);
            this.softHorizLimitSqr[ord] = (double) softW * softW;
            this.hardMinLimit[ord] = Math.min(hardW, hardH);
        }

        this.grids = gridList.toArray(new SpatialGrid[0]);
        this.initialized = true;
    }

    private static int getOrCreateGrid(
        final Long2IntOpenHashMap dimToGridIdx,
        final List<SpatialGrid> gridList,
        final int w,
        final int h,
        final DespawnRange.Shape shape
    ) {
        final long key = (((long) w) << 32) | (h & 0xFFFFFFFFL);
        int idx = dimToGridIdx.get(key);
        if (idx == -1) {
            idx = gridList.size();
            final SpatialGrid grid = shape == DespawnRange.Shape.CYLINDER
                ? new CylinderSpatialGrid(w, h, 32)
                : new EllipsoidSpatialGrid(w, h, 32);
            gridList.add(grid);
            dimToGridIdx.put(key, idx);
        }
        return idx;
    }
}
