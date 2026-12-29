/*
 * SoraPaper — High-Performance Paper 26.2 Fork
 * Copyright (C) 2026 SoraMC / Adminmikun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package dev.soramc.sorapaper;

import dev.soramc.sorapaper.network.NetworkTransportGuard;
import dev.soramc.sorapaper.network.PriorityFlushClassifier;
import net.minecraft.network.protocol.common.ClientboundKeepAlivePacket;
import net.minecraft.network.protocol.common.ClientboundPingPacket;
import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket;
import net.minecraft.network.protocol.game.ClientboundContainerClosePacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ClientboundDamageEventPacket;
import net.minecraft.network.protocol.game.ClientboundHurtAnimationPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundOpenScreenPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerCombatKillPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PriorityFlushClassifierTest {

    @Test
    void classifiesAllLatencyCriticalPacketsForImmediateFlush() {
        // Anticheat (Vulcan/Grim) & connection keep-alive
        assertTrue(PriorityFlushClassifier.isImmediateFlushType(ClientboundPingPacket.class));
        assertTrue(PriorityFlushClassifier.isImmediateFlushType(ClientboundKeepAlivePacket.class));

        // PvP combat & damage feedback
        assertTrue(PriorityFlushClassifier.isImmediateFlushType(ClientboundDamageEventPacket.class));
        assertTrue(PriorityFlushClassifier.isImmediateFlushType(ClientboundHurtAnimationPacket.class));
        assertTrue(PriorityFlushClassifier.isImmediateFlushType(ClientboundPlayerCombatKillPacket.class));

        // Teleport / setback & Litematica block-place ack
        assertTrue(PriorityFlushClassifier.isImmediateFlushType(ClientboundPlayerPositionPacket.class));
        assertTrue(PriorityFlushClassifier.isImmediateFlushType(ClientboundBlockChangedAckPacket.class));

        // Inventory / GUI & Bedrock DeluxeMenus
        assertTrue(PriorityFlushClassifier.isImmediateFlushType(ClientboundOpenScreenPacket.class));
        assertTrue(PriorityFlushClassifier.isImmediateFlushType(ClientboundContainerSetSlotPacket.class));
        assertTrue(PriorityFlushClassifier.isImmediateFlushType(ClientboundContainerSetContentPacket.class));
        assertTrue(PriorityFlushClassifier.isImmediateFlushType(ClientboundContainerClosePacket.class));
    }

    @Test
    void batchesBulkWorldMetadataSoundAndParticlePacketsUntilTickEnd() {
        assertFalse(PriorityFlushClassifier.isImmediateFlushType(ClientboundLevelChunkWithLightPacket.class));
        assertFalse(PriorityFlushClassifier.isImmediateFlushType(ClientboundLightUpdatePacket.class));
        assertFalse(PriorityFlushClassifier.isImmediateFlushType(ClientboundSectionBlocksUpdatePacket.class));
        assertFalse(PriorityFlushClassifier.isImmediateFlushType(ClientboundSetEntityDataPacket.class));
        assertFalse(PriorityFlushClassifier.isImmediateFlushType(ClientboundSetEquipmentPacket.class));
        assertFalse(PriorityFlushClassifier.isImmediateFlushType(ClientboundSoundPacket.class));
        assertFalse(PriorityFlushClassifier.isImmediateFlushType(ClientboundLevelParticlesPacket.class));
        assertFalse(PriorityFlushClassifier.isImmediateFlushType(null));
    }

    @Test
    void flushesEntityMotionPacketOnlyForRecipientSelfKnockback() {
        assertFalse(PriorityFlushClassifier.isImmediateFlushType(ClientboundSetEntityMotionPacket.class));
        assertTrue(PriorityFlushClassifier.isConditionalMotionFlushType(ClientboundSetEntityMotionPacket.class));

        final ClientboundSetEntityMotionPacket motionForPlayer42 = new ClientboundSetEntityMotionPacket(42, Vec3.ZERO);
        assertTrue(PriorityFlushClassifier.isImmediateFlush(motionForPlayer42, 42));
        assertFalse(PriorityFlushClassifier.isImmediateFlush(motionForPlayer42, 99));
        assertFalse(PriorityFlushClassifier.isImmediateFlush(motionForPlayer42, null));

        assertTrue(PriorityFlushClassifier.isSelfMotionFlush(42, 42));
        assertFalse(PriorityFlushClassifier.isSelfMotionFlush(42, 99));
        assertFalse(PriorityFlushClassifier.isSelfMotionFlush(Integer.MIN_VALUE, Integer.MIN_VALUE));
    }

    @Test
    void handlesDirectPacketInstancesForPingKeepAliveAndBlockAck() {
        assertTrue(PriorityFlushClassifier.isImmediateFlush(new ClientboundPingPacket(12345), 7));
        assertTrue(PriorityFlushClassifier.isImmediateFlush(new ClientboundKeepAlivePacket(999L), 7));
        assertTrue(PriorityFlushClassifier.isImmediateFlush(new ClientboundBlockChangedAckPacket(12), 7));
        assertFalse(PriorityFlushClassifier.isImmediateFlush(null, 7));
    }

    @Test
    void enforcesIoUringCompressionGuardAndIndependentLazyExecuteToggle() {
        // io_uring only enabled when config=true, nativeTransport=true, compression=-1, and IoUring.isAvailable()=true
        assertTrue(NetworkTransportGuard.shouldEnableIoUring(true, true, -1, true));
        assertFalse(NetworkTransportGuard.shouldEnableIoUring(false, true, -1, true));
        assertFalse(NetworkTransportGuard.shouldEnableIoUring(true, false, -1, true));
        assertFalse(NetworkTransportGuard.shouldEnableIoUring(true, true, 256, true));
        assertFalse(NetworkTransportGuard.shouldEnableIoUring(true, true, 0, true));
        assertFalse(NetworkTransportGuard.shouldEnableIoUring(true, true, -1, false));

        // lazyExecute controlled independently from PriorityFlushClassifier for ProtocolLib compat
        assertTrue(NetworkTransportGuard.shouldUseLazyExecute(true, false));
        assertFalse(NetworkTransportGuard.shouldUseLazyExecute(false, false));
        assertFalse(NetworkTransportGuard.shouldUseLazyExecute(true, true));
    }
}
