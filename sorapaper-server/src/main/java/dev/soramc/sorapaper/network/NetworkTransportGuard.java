/*
 * SoraPaper — High-Performance Paper 26.2 Fork
 * Copyright (C) 2026 SoraMC / Adminmikun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package dev.soramc.sorapaper.network;

import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Safety guards for Layer 4 Netty transport ({@code io_uring} vs {@code epoll}) and non-flush
 * {@code lazyExecute} dispatch.
 *
 * <p>Implements two critical invariants verified against upstream LeafMC / Netty 4.2 documentation:
 * <ol>
 *   <li>{@code io_uring} requires {@code use-native-transport=true} AND
 *       {@code network-compression-threshold=-1}; if compression is enabled (e.g. {@code standalone}
 *       mode), SoraPaper logs a clear warning and safely falls back to {@code epoll}.</li>
 *   <li>{@code network.lazy-execute-non-flush} is controlled independently of
 *       {@code network.priority-flush.enabled} so servers running {@code ProtocolLib} can disable
 *       {@code lazyExecute} without losing immediate PvP/anticheat flushing.</li>
 * </ol>
 */
public final class NetworkTransportGuard {

    private static final Logger LOGGER = Logger.getLogger("SoraPaper-Network");

    private NetworkTransportGuard() {
    }

    /**
     * Evaluates whether Netty {@code io_uring} may be selected for remote server channels.
     *
     * @param configEnabled        {@code SoraStaticConfig.NETWORK_IO_URING} (or {@code -DLeaf.enable-io-uring})
     * @param allowNativeTransport {@code server.properties} {@code use-native-transport}
     * @param compressionThreshold {@code server.properties} {@code network-compression-threshold}
     * @param ioUringAvailable     result of {@code io.netty.channel.uring.IoUring.isAvailable()}
     * @return {@code true} only when all safety preconditions are satisfied
     */
    public static boolean shouldEnableIoUring(
        final boolean configEnabled,
        final boolean allowNativeTransport,
        final int compressionThreshold,
        final boolean ioUringAvailable
    ) {
        if (!configEnabled) {
            return false;
        }
        if (!allowNativeTransport) {
            LOGGER.log(Level.WARNING, "network.io-uring.enabled is true, but use-native-transport=false in server.properties; falling back to NIO.");
            return false;
        }
        if (compressionThreshold != -1) {
            LOGGER.log(
                Level.WARNING,
                "network.io-uring.enabled requires network-compression-threshold=-1 (found {0}); falling back to epoll for safety.",
                compressionThreshold
            );
            return false;
        }
        if (!ioUringAvailable) {
            LOGGER.log(Level.WARNING, "network.io-uring.enabled is true, but Netty IoUring is unavailable on this kernel/container; falling back to epoll.");
            return false;
        }
        return true;
    }

    /**
     * Evaluates whether a non-flushed packet sent off the Netty event loop should use
     * {@code SingleThreadEventLoop#lazyExecute}.
     */
    public static boolean shouldUseLazyExecute(final boolean lazyExecuteEnabled, final boolean flush) {
        return lazyExecuteEnabled && !flush;
    }
}
