/*
 * SoraPaper — High-Performance Paper 26.2 Fork
 * Copyright (C) 2026 SoraMC / Adminmikun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package dev.soramc.sorapaper.network;

import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ClientboundPingPacket;
import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket;
import net.minecraft.network.protocol.game.ClientboundContainerClosePacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ClientboundDamageEventPacket;
import net.minecraft.network.protocol.game.ClientboundHurtAnimationPacket;
import net.minecraft.network.protocol.game.ClientboundOpenScreenPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerCombatKillPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.server.level.ServerPlayer;
import org.jspecify.annotations.Nullable;

/**
 * O(1) packet classifier separating latency-critical immediate-flush packets from tick-end batched
 * packets during Vanilla/Paper's {@code suspendFlushing()} window.
 *
 * <p>FIFO ordering invariant: both non-flushed packets (dispatched via Netty
 * {@code SingleThreadEventLoop#lazyExecute}) and immediate-flush packets (dispatched via
 * {@code eventLoop.execute} + {@code writeAndFlush}) execute strictly in submission order on the
 * connection's single-threaded Netty {@code EventLoop}. Flushing an urgent packet flushes any
 * previously queued writes on that same channel, so packets can never be reordered.
 *
 * <p>Protects:
 * <ul>
 *   <li>Anticheat transaction latency ({@link ClientboundPingPacket}, {@link ClientboundKeepAlivePacket}) for Vulcan/Grim.</li>
 *   <li>PvP combat &amp; knockback feel ({@link ClientboundDamageEventPacket}, {@link ClientboundHurtAnimationPacket},
 *       self-targeted {@link ClientboundSetEntityMotionPacket}, {@link ClientboundPlayerCombatKillPacket}).</li>
 *   <li>Teleport setbacks &amp; Litematica block placement acks ({@link ClientboundPlayerPositionPacket},
 *       {@link ClientboundBlockChangedAckPacket}).</li>
 *   <li>Inventory/GUI responsiveness &amp; Bedrock DeluxeMenus ({@link ClientboundOpenScreenPacket},
 *       {@link ClientboundContainerSetSlotPacket}, {@link ClientboundContainerSetContentPacket},
 *       {@link ClientboundContainerClosePacket}).</li>
 * </ul>
 */
public final class PriorityFlushClassifier {

    private PriorityFlushClassifier() {
    }

    /**
     * Returns {@code true} if {@code packet} must bypass tick-end batching and flush immediately to
     * {@code recipient}'s Netty channel.
     */
    public static boolean isImmediateFlush(final @Nullable Packet<?> packet, final @Nullable ServerPlayer recipient) {
        if (packet == null) {
            return false;
        }
        return isImmediateFlush(packet, recipient != null ? recipient.getId() : Integer.MIN_VALUE);
    }

    /**
     * Recipient-ID overload enabling zero-overhead classification and direct unit testing without
     * constructing a {@link ServerPlayer}.
     */
    public static boolean isImmediateFlush(final @Nullable Packet<?> packet, final int recipientEntityId) {
        if (packet == null) {
            return false;
        }
        if (packet instanceof ClientboundPingPacket
            || packet instanceof ClientboundKeepAlivePacket
            || packet instanceof ClientboundDamageEventPacket
            || packet instanceof ClientboundHurtAnimationPacket
            || packet instanceof ClientboundPlayerPositionPacket
            || packet instanceof ClientboundBlockChangedAckPacket
            || packet instanceof ClientboundOpenScreenPacket
            || packet instanceof ClientboundContainerSetSlotPacket
            || packet instanceof ClientboundContainerSetContentPacket
            || packet instanceof ClientboundContainerClosePacket
            || packet instanceof ClientboundPlayerCombatKillPacket) {
            return true;
        }
        // Only flush velocity/knockback targeted at the recipient themselves to avoid flush storms
        // when broadcasting mob/projectile motion packets to nearby viewers.
        if (packet instanceof ClientboundSetEntityMotionPacket motion) {
            return isSelfMotionFlush(motion.id(), recipientEntityId);
        }
        return false;
    }

    /**
     * Pure class-level check for unconditional immediate-flush packet types.
     *
     * <p>Note: returns {@code false} for {@link ClientboundSetEntityMotionPacket} because motion
     * packets are conditionally flushed only when targeted at the recipient player; check
     * {@link #isConditionalMotionFlushType(Class)} and {@link #isSelfMotionFlush(int, int)}.
     */
    public static boolean isImmediateFlushType(final @Nullable Class<?> packetClass) {
        if (packetClass == null) {
            return false;
        }
        return packetClass == ClientboundPingPacket.class
            || packetClass == ClientboundKeepAlivePacket.class
            || packetClass == ClientboundDamageEventPacket.class
            || packetClass == ClientboundHurtAnimationPacket.class
            || packetClass == ClientboundPlayerPositionPacket.class
            || packetClass == ClientboundBlockChangedAckPacket.class
            || packetClass == ClientboundOpenScreenPacket.class
            || packetClass == ClientboundContainerSetSlotPacket.class
            || packetClass == ClientboundContainerSetContentPacket.class
            || packetClass == ClientboundContainerClosePacket.class
            || packetClass == ClientboundPlayerCombatKillPacket.class;
    }

    /**
     * Returns {@code true} if {@code packetClass} is the conditionally self-flushed entity motion
     * packet type ({@link ClientboundSetEntityMotionPacket}).
     */
    public static boolean isConditionalMotionFlushType(final @Nullable Class<?> packetClass) {
        return packetClass == ClientboundSetEntityMotionPacket.class;
    }

    /**
     * Returns {@code true} if an entity motion packet's entity ID matches the recipient player's
     * entity ID (indicating self-knockback/velocity rather than a broadcast for another entity).
     */
    public static boolean isSelfMotionFlush(final int motionEntityId, final int recipientEntityId) {
        return recipientEntityId != Integer.MIN_VALUE && motionEntityId == recipientEntityId;
    }
}
