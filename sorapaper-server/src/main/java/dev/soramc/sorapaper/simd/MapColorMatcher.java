package dev.soramc.sorapaper.simd;

import org.bukkit.map.MapPalette;
import org.jspecify.annotations.Nullable;

import java.awt.Color;
import java.awt.image.BufferedImage;

/**
 * Zero-allocation {@link MapPalette} RGB matcher and {@link BufferedImage} converter with
 * transparent opt-in dispatch to {@link SIMDMapPalette} when {@link SIMDDetection#isEnabled()} is true.
 *
 * <p>Never references {@code jdk.incubator.vector.*} directly in bytecode, so JVMs launched
 * without {@code --add-modules=jdk.incubator.vector} run the zero-allocation scalar path cleanly.</p>
 */
public final class MapColorMatcher {
    public static final int FIRST_COLOR_INDEX = 4;
    private static final int FULL_RGB_CACHE_SIZE = 256 * 256 * 256;

    private static final int[] PALETTE_R;
    private static final int[] PALETTE_G;
    private static final int[] PALETTE_B;

    static {
        final int[] r = new int[256];
        final int[] g = new int[256];
        final int[] b = new int[256];
        int count = FIRST_COLOR_INDEX;
        for (int i = FIRST_COLOR_INDEX; i < 256; i++) {
            try {
                @SuppressWarnings("deprecation")
                final Color c = MapPalette.getColor((byte) i);
                r[i] = c.getRed();
                g[i] = c.getGreen();
                b[i] = c.getBlue();
                count = i + 1;
            } catch (ArrayIndexOutOfBoundsException endOfPalette) {
                break;
            }
        }
        PALETTE_R = java.util.Arrays.copyOf(r, count);
        PALETTE_G = java.util.Arrays.copyOf(g, count);
        PALETTE_B = java.util.Arrays.copyOf(b, count);
    }

    private MapColorMatcher() {
    }

    public static int paletteLength() {
        return PALETTE_R.length;
    }

    static int[] paletteR() {
        return PALETTE_R;
    }

    static int[] paletteG() {
        return PALETTE_G;
    }

    static int[] paletteB() {
        return PALETTE_B;
    }

    /**
     * Pure zero-allocation scalar nearest-color lookup matching {@link MapPalette#matchColor(Color)}
     * bit-for-bit using Paper's exact integer distance formula.
     */
    public static byte matchRgbScalar(final int r, final int g, final int b) {
        final int[] pR = PALETTE_R;
        final int[] pG = PALETTE_G;
        final int[] pB = PALETTE_B;
        int bestIdx = 0;
        int bestDist = Integer.MAX_VALUE;
        for (int i = FIRST_COLOR_INDEX, len = pR.length; i < len; i++) {
            final int pr = pR[i];
            final int rsum = r + pr;
            final int dr = r - pr;
            final int dg = g - pG[i];
            final int db = b - pB[i];
            final int dist = (1024 + rsum) * dr * dr + 2048 * dg * dg + (1534 - rsum) * db * db;
            if (dist < bestDist) {
                bestDist = dist;
                bestIdx = i;
            }
        }
        return (byte) bestIdx;
    }

    /**
     * Matches an opaque RGB color using JDK 25 {@code IntVector} SIMD when enabled, otherwise zero-alloc scalar.
     */
    public static byte matchRgb(final int r, final int g, final int b) {
        if (SIMDDetection.isEnabled()) {
            return SIMDMapPalette.matchRgb(r, g, b, PALETTE_R, PALETTE_G, PALETTE_B);
        }
        return matchRgbScalar(r, g, b);
    }

    /**
     * Populates a 16,777,216-byte RGB cache table without allocating {@link Color} objects.
     * Uses {@link SIMDMapPalette#fillColorCache} when {@link SIMDDetection#isEnabled()} is true.
     */
    public static void fillColorCache(final byte[] cache) {
        if (cache.length != FULL_RGB_CACHE_SIZE) {
            throw new IllegalArgumentException("Expected 16,777,216-byte RGB cache, got " + cache.length);
        }
        if (SIMDDetection.isEnabled()) {
            SIMDMapPalette.fillColorCache(cache, PALETTE_R, PALETTE_G, PALETTE_B);
            return;
        }
        fillColorCacheScalar(cache);
    }

    public static void fillColorCacheScalar(final byte[] cache) {
        final int[] pR = PALETTE_R;
        final int[] pG = PALETTE_G;
        final int[] pB = PALETTE_B;
        final int len = pR.length;
        final int[] rgDist = new int[len];
        final int[] wB = new int[len];

        for (int r = 0; r < 256; r++) {
            final int rShift = r << 16;
            for (int g = 0; g < 256; g++) {
                final int rgOffset = rShift | (g << 8);
                for (int i = FIRST_COLOR_INDEX; i < len; i++) {
                    final int rsum = r + pR[i];
                    final int dr = r - pR[i];
                    final int dg = g - pG[i];
                    rgDist[i] = (1024 + rsum) * dr * dr + 2048 * dg * dg;
                    wB[i] = 1534 - rsum;
                }
                for (int b = 0; b < 256; b++) {
                    int bestIdx = 0;
                    int bestDist = Integer.MAX_VALUE;
                    for (int i = FIRST_COLOR_INDEX; i < len; i++) {
                        final int db = b - pB[i];
                        final int dist = rgDist[i] + wB[i] * db * db;
                        if (dist < bestDist) {
                            bestDist = dist;
                            bestIdx = i;
                        }
                    }
                    cache[rgOffset | b] = (byte) bestIdx;
                }
            }
        }
    }

    /**
     * Converts packed ARGB pixels to Minecraft map palette bytes with zero {@link Color} allocations.
     * Uses the prebuilt 16M RGB lookup cache when available, else falls back to SIMD or scalar matching.
     */
    public static void matchArgbPixels(
        final int[] argb,
        final byte[] out,
        final byte @Nullable [] rgbCache
    ) {
        final int len = Math.min(argb.length, out.length);
        if (rgbCache != null && rgbCache.length == FULL_RGB_CACHE_SIZE) {
            for (int i = 0; i < len; i++) {
                final int px = argb[i];
                out[i] = (px >>> 24) < 128 ? (byte) 0 : rgbCache[px & 0xFFFFFF];
            }
            if (dev.soramc.sorapaper.config.SoraStaticConfig.DIAGNOSTICS_CACHE_COUNTERS) {
                dev.soramc.sorapaper.perf.SoraDiagnostics.recordMapColorCacheHits(len);
            }
            return;
        }
        final boolean useSimd = SIMDDetection.isEnabled();
        for (int i = 0; i < len; i++) {
            final int px = argb[i];
            if ((px >>> 24) < 128) {
                out[i] = 0;
            } else {
                final int r = (px >> 16) & 0xFF;
                final int g = (px >> 8) & 0xFF;
                final int b = px & 0xFF;
                out[i] = useSimd
                    ? SIMDMapPalette.matchRgb(r, g, b, PALETTE_R, PALETTE_G, PALETTE_B)
                    : matchRgbScalar(r, g, b);
            }
        }
        if (dev.soramc.sorapaper.config.SoraStaticConfig.DIAGNOSTICS_CACHE_COUNTERS) {
            if (useSimd) {
                dev.soramc.sorapaper.perf.SoraDiagnostics.recordMapColorSimdPixels(len);
            } else {
                dev.soramc.sorapaper.perf.SoraDiagnostics.recordMapColorScalarPixels(len);
            }
        }
    }

    /**
     * Zero-{@link Color}-allocation replacement for {@link MapPalette#imageToBytes(java.awt.Image)}
     * when the caller already holds a cropped {@link BufferedImage} (e.g. {@code CraftMapCanvas#drawImage}).
     */
    public static byte[] imageToBytes(final BufferedImage image, final byte @Nullable [] rgbCache) {
        final int width = image.getWidth();
        final int height = image.getHeight();
        final int[] pixels = new int[width * height];
        image.getRGB(0, 0, width, height, pixels, 0, width);
        final byte[] result = new byte[pixels.length];
        matchArgbPixels(pixels, result, rgbCache);
        return result;
    }
}
