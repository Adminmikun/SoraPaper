package org.dreeam.leaf.async.world;

import dev.soramc.sorapaper.config.SoraRuntimeConfig;

/**
 * Bridge enum preserving Leaf PWT read-policy call sites while delegating active mode to
 * {@link SoraRuntimeConfig.UnsafeReadPolicy} (defaults to {@link #STRICT}).
 */
public enum UnsafeReadPolicy {
    STRICT,
    BUFFERED,
    DISABLED;

    public static UnsafeReadPolicy current() {
        return SoraRuntimeConfig.get().pwtUnsafeReadPolicy() == SoraRuntimeConfig.UnsafeReadPolicy.BUFFERED
            ? BUFFERED
            : STRICT;
    }
}
