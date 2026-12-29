package dev.soramc.sorapaper.perf;

import net.minecraft.world.entity.MobCategory;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Standalone unit test for {@link DespawnSpatialIndex} without loading {@code ServerPlayer}
 * or triggering Minecraft registries prior to {@code Bootstrap.bootStrap()}.
 */
class DespawnSpatialIndexTest {

    private record TestPlayer(double x, double y, double z) {
    }

    @Test
    void clearsTrackedPlayersWhenFivePlayersWithFourEligibleDropToFour() {
        DespawnSpatialIndex index = new DespawnSpatialIndex();
        TestPlayer p1 = new TestPlayer(0.0, 64.0, 0.0);
        TestPlayer p2 = new TestPlayer(100.0, 64.0, 0.0);
        TestPlayer p3 = new TestPlayer(200.0, 64.0, 0.0);
        TestPlayer p4 = new TestPlayer(300.0, 64.0, 0.0);
        TestPlayer spectator = new TestPlayer(400.0, 64.0, 0.0);

        Set<TestPlayer> eligible = Set.of(p1, p2, p3, p4);

        // 5 total players (> 4 threshold), 4 eligible -> playerSlots populated (4), active == false
        index.refreshEntries(
            List.of(p1, p2, p3, p4, spectator),
            eligible::contains,
            TestPlayer::x, TestPlayer::y, TestPlayer::z,
            index::initDefaultGridsForTesting
        );
        assertFalse(index.isActive(), "Only 4 eligible players must leave index inactive");
        assertEquals(4, index.trackedPlayerCountForTesting());

        // Spectator leaves -> 4 total players (<= 4 threshold): MUST clear playerSlots with zero retained players!
        index.refreshEntries(
            List.of(p1, p2, p3, p4),
            eligible::contains,
            TestPlayer::x, TestPlayer::y, TestPlayer::z,
            index::initDefaultGridsForTesting
        );
        assertFalse(index.isActive());
        assertEquals(0, index.trackedPlayerCountForTesting(), "Dropping to <= 4 players must evict all tracked players even when active was false");
    }

    @Test
    void activatesAboveFourEligiblePlayersAndResolvesSoftAndHardRanges() {
        DespawnSpatialIndex index = new DespawnSpatialIndex();
        TestPlayer p1 = new TestPlayer(0.0, 64.0, 0.0);
        TestPlayer p2 = new TestPlayer(200.0, 64.0, 0.0);
        TestPlayer p3 = new TestPlayer(400.0, 64.0, 0.0);
        TestPlayer p4 = new TestPlayer(600.0, 64.0, 0.0);
        TestPlayer p5 = new TestPlayer(800.0, 64.0, 0.0);

        index.refreshEntries(
            List.of(p1, p2, p3, p4, p5),
            p -> true,
            TestPlayer::x, TestPlayer::y, TestPlayer::z,
            index::initDefaultGridsForTesting
        );
        assertTrue(index.isActive());
        assertEquals(5, index.trackedPlayerCountForTesting());

        // 10 blocks from p1 -> inside both soft (32) and hard (128)
        assertTrue(index.hasPlayerWithinSoftRange(MobCategory.MONSTER, 10.0, 64.0, 0.0, 10, 64, 0));
        assertTrue(index.hasPlayerWithinHardRange(MobCategory.MONSTER, 10.0, 64.0, 0.0, 10, 64, 0));

        // 60 blocks from p1 -> outside soft (32), inside hard (128)
        assertFalse(index.hasPlayerWithinSoftRange(MobCategory.MONSTER, 60.0, 64.0, 0.0, 60, 64, 0));
        assertTrue(index.hasPlayerWithinHardRange(MobCategory.MONSTER, 60.0, 64.0, 0.0, 60, 64, 0));

        // 2000 blocks from everyone -> outside both soft and hard
        assertFalse(index.hasPlayerWithinHardRange(MobCategory.MONSTER, 2000.0, 64.0, 0.0, 2000, 64, 0));
    }
}
