/*
 * SoraPaper — High-Performance Paper 26.2 Fork
 * Copyright (C) 2026 SoraMC / Adminmikun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package dev.soramc.sorapaper.network;

import net.minecraft.server.level.ServerPlayer;
import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.UUID;

/**
 * Zero-roundtrip local Bedrock (Geyser/Floodgate) player detector.
 *
 * <p>Works identically in {@code proxy} (behind Velocity + Geyser/Floodgate) and {@code standalone}
 * deployments without reflection, proxy plugin-message roundtrips, or per-call {@link String}
 * allocations on the hot path.
 *
 * <p>For the standard Floodgate UUID prefix ({@code "00000000-0000-0000-"}), detection compiles down
 * to a single {@code uuid.getMostSignificantBits() == 0L} comparison. Arbitrary custom hex/dash
 * prefixes are precompiled into 128-bit bitmasks so they also execute with zero heap allocation.
 */
public final class BedrockDetector {

    public static final String DEFAULT_FLOODGATE_PREFIX = "00000000-0000-0000-";

    private static volatile PrefixMatcher activeMatcher = PrefixMatcher.compile(DEFAULT_FLOODGATE_PREFIX);

    private BedrockDetector() {
    }

    /**
     * Updates the active Bedrock UUID prefix from {@code deployment.bedrock-uuid-prefix}.
     * Passing {@code null} or blank disables prefix-based Bedrock detection.
     */
    public static void configure(final @Nullable String prefix) {
        activeMatcher = PrefixMatcher.compile(prefix);
    }

    /**
     * Returns the currently configured prefix string (empty string if disabled).
     */
    public static String getConfiguredPrefix() {
        return activeMatcher.rawPrefix;
    }

    /**
     * Checks whether the given player's UUID matches the active Bedrock UUID prefix.
     */
    public static boolean isBedrock(final @Nullable ServerPlayer player) {
        return player != null && activeMatcher.matches(player.getUUID());
    }

    /**
     * Checks whether the given UUID matches the active Bedrock UUID prefix.
     */
    public static boolean isBedrock(final @Nullable UUID uuid) {
        return uuid != null && activeMatcher.matches(uuid);
    }

    /**
     * Stateless check against an explicit prefix string.
     * Optimized to zero allocations for {@link #DEFAULT_FLOODGATE_PREFIX} and when matching the
     * currently configured prefix.
     */
    public static boolean isBedrock(final @Nullable UUID uuid, final @Nullable String prefix) {
        if (uuid == null || prefix == null || prefix.isEmpty()) {
            return false;
        }
        if (DEFAULT_FLOODGATE_PREFIX.equals(prefix)) {
            return uuid.getMostSignificantBits() == 0L;
        }
        final PrefixMatcher current = activeMatcher;
        if (current.rawPrefix.equals(prefix)) {
            return current.matches(uuid);
        }
        return PrefixMatcher.compile(prefix).matches(uuid);
    }

    /**
     * Precompiled UUID prefix matcher supporting both fast 128-bit bitmask matching and fallback
     * string prefix matching for non-standard prefixes.
     */
    static final class PrefixMatcher {
        private static final PrefixMatcher DISABLED = new PrefixMatcher("", Mode.DISABLED, 0L, 0L, 0L, 0L, "");
        private static final PrefixMatcher STANDARD_FLOODGATE =
            new PrefixMatcher(DEFAULT_FLOODGATE_PREFIX, Mode.ZERO_MSB, 0L, 0L, 0L, 0L, DEFAULT_FLOODGATE_PREFIX);

        private enum Mode {
            DISABLED,
            ZERO_MSB,
            BITMASK,
            STRING_FALLBACK
        }

        final String rawPrefix;
        private final Mode mode;
        private final long msbMask;
        private final long msbExpected;
        private final long lsbMask;
        private final long lsbExpected;
        private final String normalizedPrefix;

        private PrefixMatcher(
            final String rawPrefix,
            final Mode mode,
            final long msbMask,
            final long msbExpected,
            final long lsbMask,
            final long lsbExpected,
            final String normalizedPrefix
        ) {
            this.rawPrefix = rawPrefix;
            this.mode = mode;
            this.msbMask = msbMask;
            this.msbExpected = msbExpected;
            this.lsbMask = lsbMask;
            this.lsbExpected = lsbExpected;
            this.normalizedPrefix = normalizedPrefix;
        }

        boolean matches(final UUID uuid) {
            return switch (this.mode) {
                case DISABLED -> false;
                case ZERO_MSB -> uuid.getMostSignificantBits() == 0L;
                case BITMASK ->
                    (uuid.getMostSignificantBits() & this.msbMask) == this.msbExpected
                        && (uuid.getLeastSignificantBits() & this.lsbMask) == this.lsbExpected;
                case STRING_FALLBACK -> uuid.toString().startsWith(this.normalizedPrefix);
            };
        }

        static PrefixMatcher compile(final @Nullable String prefix) {
            if (prefix == null) {
                return DISABLED;
            }
            final String trimmed = prefix.trim();
            if (trimmed.isEmpty()) {
                return DISABLED;
            }
            final String lower = trimmed.toLowerCase(Locale.ROOT);
            if (DEFAULT_FLOODGATE_PREFIX.equals(lower) || "00000000-0000-0000".equals(lower)) {
                return STANDARD_FLOODGATE;
            }

            // Attempt zero-allocation bitmask compilation for canonical UUID layout: 8-4-4-4-12 (36 chars)
            if (lower.length() <= 36) {
                long msbMask = 0L;
                long msbExpected = 0L;
                long lsbMask = 0L;
                long lsbExpected = 0L;
                int nibbleIndex = 0;
                boolean validCanonical = true;

                for (int i = 0; i < lower.length(); i++) {
                    final char c = lower.charAt(i);
                    final boolean isDashPos = (i == 8 || i == 13 || i == 18 || i == 23);
                    if (isDashPos) {
                        if (c != '-') {
                            validCanonical = false;
                            break;
                        }
                        continue;
                    }
                    final int hex = Character.digit(c, 16);
                    if (hex < 0) {
                        validCanonical = false;
                        break;
                    }
                    if (nibbleIndex < 16) {
                        final int shift = (15 - nibbleIndex) * 4;
                        msbMask |= (0xFL << shift);
                        msbExpected |= ((long) hex << shift);
                    } else {
                        final int shift = (31 - nibbleIndex) * 4;
                        lsbMask |= (0xFL << shift);
                        lsbExpected |= ((long) hex << shift);
                    }
                    nibbleIndex++;
                }

                if (validCanonical) {
                    if (msbMask == -1L && msbExpected == 0L && lsbMask == 0L) {
                        return STANDARD_FLOODGATE;
                    }
                    return new PrefixMatcher(trimmed, Mode.BITMASK, msbMask, msbExpected, lsbMask, lsbExpected, lower);
                }
            }

            return new PrefixMatcher(trimmed, Mode.STRING_FALLBACK, 0L, 0L, 0L, 0L, lower);
        }
    }
}
