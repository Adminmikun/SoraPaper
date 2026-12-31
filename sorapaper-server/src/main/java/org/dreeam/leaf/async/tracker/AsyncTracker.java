/*
 * Leaf / SoraPaper — Hardened Async Entity Tracker (GPL-3.0-only)
 * Derived from Winds-Studio/Leaf (ver/26.2) -> Bloom-host/Petal -> Airplane
 * Hardened in SoraPaper with SoraBoundedTaskWaiter bounded timeout, Watchdog dump callback,
 * post-entity-tick read barrier (0331), overlap prevention on timed-out workers,
 * per-future exception isolation, guaranteed local.reset() in finally, and per-ServerLevel state.
 */
package org.dreeam.leaf.async.tracker;

import ca.spottedleaf.moonrise.common.list.ReferenceList;
import dev.soramc.sorapaper.async.SoraBoundedTaskWaiter;
import dev.soramc.sorapaper.config.SoraRuntimeConfig;
import dev.soramc.sorapaper.config.SoraStaticConfig;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerPlayerConnection;
import net.minecraft.world.entity.Entity;
import org.bukkit.event.player.PlayerVelocityEvent;
import org.dreeam.leaf.async.FixedThreadExecutor;
import org.dreeam.leaf.util.EntitySlice;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.spigotmc.WatchdogThread;

import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

@NullMarked
public final class AsyncTracker {
    private static final String THREAD_NAME = "SoraPaper Async Tracker Thread";
    public static final boolean ENABLED = SoraStaticConfig.ASYNC_ENTITY_TRACKER;
    public static final int QUEUE = SoraRuntimeConfig.get().asyncTrackerQueueSize();
    public static final int MIN_CHUNK = 16;
    public static final int THREADS = Math.max(1, SoraRuntimeConfig.get().asyncEntityTrackerThreads());
    public static final @Nullable FixedThreadExecutor TRACKER_EXECUTOR = ENABLED ? new FixedThreadExecutor(
        THREADS,
        QUEUE,
        THREAD_NAME
    ) : null;

    private static final long UNDRAINED_WARN_INTERVAL_NS = java.util.concurrent.TimeUnit.SECONDS.toNanos(10L);
    private static final java.util.concurrent.atomic.AtomicLong SKIPPED_OVERLAP_COUNT = new java.util.concurrent.atomic.AtomicLong();

    private final ServerLevel world;
    private volatile Future<TrackerCtx> @Nullable [] fut;
    private volatile Future<TrackerCtx> @Nullable [] inFlightTimedOut;
    private final TrackerCtx local;
    private boolean hasLoggedUndrainedWarn;
    private long lastUndrainedWarnNs;
    private long suppressedUndrainedWarns;

    public static long getSkippedOverlapCount() {
        return SKIPPED_OVERLAP_COUNT.get();
    }

    public AsyncTracker(ServerLevel world) {
        this.world = world;
        this.local = new TrackerCtx(world);
    }

    public static void init() {
        if (TRACKER_EXECUTOR == null || !ENABLED) {
            throw new IllegalStateException("AsyncTracker.init() called while async.entity-tracker.enabled=false");
        }
    }

    public static void shutdown() {
        final FixedThreadExecutor exec = TRACKER_EXECUTOR;
        if (exec != null) {
            exec.shutdown();
            try {
                exec.join(2000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public TrackerCtx ctx() {
        return this.local;
    }

    public static boolean hasStillRunningFutures(final Future<?> @Nullable [] futures) {
        if (futures == null) {
            return false;
        }
        for (final Future<?> f : futures) {
            if (f != null && !f.isDone()) {
                return true;
            }
        }
        return false;
    }

    private boolean hasUnfinishedTimedOutWorkers() {
        final Future<TrackerCtx>[] stalled = this.inFlightTimedOut;
        if (stalled == null) {
            return false;
        }
        if (hasStillRunningFutures(stalled)) {
            return true;
        }
        this.inFlightTimedOut = null;
        return false;
    }

    private void warnSkippedLaunchRateLimited(final ServerLevel world, final String reason) {
        SKIPPED_OVERLAP_COUNT.incrementAndGet();
        final long now = System.nanoTime();
        if (!this.hasLoggedUndrainedWarn) {
            this.hasLoggedUndrainedWarn = true;
            this.lastUndrainedWarnNs = now;
            this.suppressedUndrainedWarns = 0L;
            MinecraftServer.LOGGER.warn(
                "[SoraPaper] Skipping async tracker launch for {} because {}.",
                world.dimension().identifier(),
                reason
            );
        } else if (now - this.lastUndrainedWarnNs >= UNDRAINED_WARN_INTERVAL_NS) {
            final long suppressed = this.suppressedUndrainedWarns;
            this.lastUndrainedWarnNs = now;
            this.suppressedUndrainedWarns = 0L;
            MinecraftServer.LOGGER.warn(
                "[SoraPaper] Skipping async tracker launch for {} because {} ({} similar skips suppressed).",
                world.dimension().identifier(),
                reason,
                suppressed
            );
        } else {
            this.suppressedUndrainedWarns++;
        }
    }

    public void tick(ServerLevel world, ReferenceList<Entity> trackerEntities) {
        handlePlayer(world);
        int len = trackerEntities.size();
        if (len == 0) {
            return;
        }
        final FixedThreadExecutor executor = TRACKER_EXECUTOR;
        if (executor == null) {
            return;
        }
        // SoraPaper: never launch an overlapping async tracker batch while a previously timed-out
        // worker is still running against ServerEntity state in this world.
        if (hasUnfinishedTimedOutWorkers()) {
            warnSkippedLaunchRateLimited(world, "timed-out worker futures are still finishing");
            return;
        }
        // SoraPaper: verify previous this.fut batch has finished draining strictly BEFORE executor.submitOrRun(...)
        // to prevent task leaks and concurrent ServerEntity mutation.
        final Future<TrackerCtx>[] previous = this.fut;
        if (previous != null) {
            if (hasStillRunningFutures(previous)) {
                warnSkippedLaunchRateLimited(world, "previous batch is still running and undrained");
                return;
            }
            MinecraftServer.LOGGER.warn(
                "[SoraPaper] Draining completed but undrained async tracker batch for {} before launching next tick.",
                world.dimension().identifier()
            );
            this.onTickEnd();
        }
        this.hasLoggedUndrainedWarn = false;
        this.suppressedUndrainedWarns = 0L;
        Entity[] raw = trackerEntities.getRawDataUnchecked();
        java.util.Objects.checkFromIndexSize(0, len, raw.length);

        Entity[] clone = new Entity[len];
        System.arraycopy(raw, 0, clone, 0, len);
        EntitySlice slice = new EntitySlice(clone);
        EntitySlice[] slices = clone.length <= THREADS * MIN_CHUNK ? slice.chunks(MIN_CHUNK) : slice.splitEvenly(THREADS);
        @SuppressWarnings("unchecked")
        Future<TrackerCtx>[] futures = new Future[slices.length];
        for (int i = 0; i < futures.length; i++) {
            futures[i] = executor.submitOrRun(new TrackerTask(world, slices[i]));
        }
        executor.unpack();
        this.fut = futures;
    }

    private static void handlePlayer(ServerLevel world) {
        for (ServerPlayer player : world.players()) {
            player.updateDataBeforeSync();

            if (!player.hurtMarked) {
                continue;
            }
            player.hurtMarked = false;
            boolean cancelled = false;

            org.bukkit.entity.Player craftPlayer = player.getBukkitEntity();
            org.bukkit.util.Vector velocity = craftPlayer.getVelocity();

            PlayerVelocityEvent event = new PlayerVelocityEvent(craftPlayer, velocity.clone());
            if (!event.callEvent()) {
                cancelled = true;
            } else if (velocity != event.getVelocity() && !velocity.equals(event.getVelocity())) {
                craftPlayer.setVelocity(event.getVelocity());
            }
            if (cancelled) {
                continue;
            }
            ChunkMap.TrackedEntity trackedEntity = player.moonrise$getTrackedEntity();
            if (trackedEntity == null) {
                continue;
            }
            trackedEntity.sendToTrackingPlayersAndSelf(new ClientboundSetEntityMotionPacket(player));
        }
    }

    public void onEntitiesTickEnd() {
        Future<TrackerCtx>[] task = this.fut;
        TrackerCtx local = this.local;
        if (task == null) {
            return;
        }
        for (Future<TrackerCtx> fut : task) {
            if (!fut.isDone()) {
                return;
            }
        }
        this.fut = null;
        try {
            handle(this.world, task, local);
        } finally {
            local.reset();
        }
    }

    public void onTickEnd() {
        Future<TrackerCtx>[] task = this.fut;
        TrackerCtx local = this.local;
        this.fut = null;
        try {
            handle(this.world, task, local);
        } finally {
            local.reset();
        }
    }

    private void handle(ServerLevel world, Future<TrackerCtx> @Nullable [] futures, TrackerCtx local) {
        if (futures == null) {
            local.handle(new Object2ObjectOpenHashMap[0]);
            return;
        }
        // SoraPaper start - bounded shared-deadline wait with Watchdog dump, overlap guard, and per-future exception isolation
        final long timeoutMs = SoraRuntimeConfig.get().asyncTrackerTickEndTimeoutMs();
        final String label = "AsyncEntityTracker[" + world.dimension().identifier() + "]";
        final SoraBoundedTaskWaiter.BatchOutcome outcome = SoraBoundedTaskWaiter.awaitArray(
            futures,
            timeoutMs,
            label,
            ctx -> WatchdogThread.dumpParallelWorldAndTrackerThreads(label + " timed out after " + ctx.elapsedMs() + "ms")
        );
        if (outcome.interrupted()) {
            return;
        }
        if (outcome.timedOut()) {
            // SoraPaper: do NOT call f.cancel(false) on timed-out futures — FutureTask#cancel(false)
            // immediately transitions isDone() to true even while the worker thread is still running,
            // which would silently defeat the inFlightTimedOut overlap guard.
            if (hasStillRunningFutures(futures)) {
                this.inFlightTimedOut = futures;
            }
        }
        TrackerCtx primary = null;
        @SuppressWarnings("unchecked")
        Object2ObjectOpenHashMap<ServerPlayerConnection, ObjectArrayList<Packet<?>>>[] packets =
            new Object2ObjectOpenHashMap[futures.length];
        int pktIdx = 0;
        for (Future<TrackerCtx> f : futures) {
            if (f == null || !f.isDone() || f.isCancelled()) {
                continue;
            }
            try {
                final TrackerCtx workerCtx = f.get();
                if (primary == null) {
                    primary = workerCtx;
                } else {
                    packets[pktIdx++] = primary.join(workerCtx);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (CancellationException e) {
                MinecraftServer.LOGGER.warn("[SoraPaper] Async tracker slice cancelled in {}", world.dimension().identifier());
            } catch (ExecutionException e) {
                MinecraftServer.LOGGER.error(
                    "[SoraPaper] Async tracker slice threw an exception in {} (isolated so remaining worlds & tickConnection proceed)",
                    world.dimension().identifier(),
                    e.getCause() != null ? e.getCause() : e
                );
            }
        }
        if (primary == null) {
            local.handle(new Object2ObjectOpenHashMap[0]);
        } else {
            packets[pktIdx++] = primary.join(local);
            if (pktIdx < packets.length) {
                packets = java.util.Arrays.copyOf(packets, pktIdx);
            }
            primary.handle(packets);
        }
        // SoraPaper end - bounded shared-deadline wait
    }
}
