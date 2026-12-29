/*
 * SoraPaper — High-Performance Paper 26.2 Fork
 * Copyright (C) 2026 SoraMC / Adminmikun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package dev.soramc.sorapaper.async;

import ca.spottedleaf.moonrise.common.util.TickThread;

import java.util.concurrent.ThreadFactory;

/**
 * Clean-room {@link ThreadFactory} creating per-world {@link TickThread.ServerLevelTickThread}
 * workers for Parallel World Ticking.
 */
public final class SoraLevelTickThreadFactory implements ThreadFactory {

    private final String worldName;

    public SoraLevelTickThreadFactory(final String worldName) {
        this.worldName = worldName;
    }

    @Override
    public Thread newThread(final Runnable runnable) {
        final TickThread.ServerLevelTickThread tickThread =
            new TickThread.ServerLevelTickThread(runnable, "SoraPaper Level Ticking Thread - " + this.worldName);
        if (tickThread.isDaemon()) {
            tickThread.setDaemon(false);
        }
        if (tickThread.getPriority() != Thread.NORM_PRIORITY) {
            tickThread.setPriority(Thread.NORM_PRIORITY);
        }
        return tickThread;
    }
}
