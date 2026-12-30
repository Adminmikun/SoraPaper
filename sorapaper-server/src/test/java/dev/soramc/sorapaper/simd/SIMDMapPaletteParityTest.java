package dev.soramc.sorapaper.simd;

import org.bukkit.craftbukkit.map.CraftMapColorCache;
import org.bukkit.map.MapPalette;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.security.MessageDigest;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SIMDMapPaletteParityTest {

    private static final String EXPECTED_PAPER_248_COLOR_MD5 = "E88EDD068D12D39934B40E8B6B124C83";

    @AfterEach
    void tearDown() {
        SIMDDetection.resetForTesting();
    }

    @Test
    @SuppressWarnings("deprecation")
    void scalarAndSimdMatchVanillaMapPaletteBitForBit() {
        SIMDDetection.initializeWithFlag(true);
        final boolean simdActive = SIMDDetection.isEnabled();
        assertTrue(MapColorMatcher.paletteLength() >= 248, "Expected >= 248 vanilla map palette entries");

        // 1. Every exact palette entry must match itself (or an earlier identical RGB entry)
        for (int i = MapColorMatcher.FIRST_COLOR_INDEX; i < MapColorMatcher.paletteLength(); i++) {
            final Color c = MapPalette.getColor((byte) i);
            final byte expected = MapPalette.matchColor(c);
            final byte scalar = MapColorMatcher.matchRgbScalar(c.getRed(), c.getGreen(), c.getBlue());
            assertEquals(expected, scalar, "Scalar mismatch on exact palette index " + i);
            if (simdActive) {
                final byte simd = SIMDMapPalette.matchRgb(
                    c.getRed(), c.getGreen(), c.getBlue(),
                    MapColorMatcher.paletteR(), MapColorMatcher.paletteG(), MapColorMatcher.paletteB()
                );
                assertEquals(expected, simd, "SIMD mismatch on exact palette index " + i);
            }
        }

        // 2. Corners, midpoints, and 4,096 deterministic random RGB triples
        final int[][] boundaries = {
            { 0, 0, 0 }, { 255, 255, 255 }, { 255, 0, 0 }, { 0, 255, 0 }, { 0, 0, 255 },
            { 127, 127, 127 }, { 128, 128, 128 }, { 255, 255, 0 }, { 0, 255, 255 }, { 255, 0, 255 }
        };
        for (final int[] rgb : boundaries) {
            final byte expected = MapPalette.matchColor(new Color(rgb[0], rgb[1], rgb[2]));
            assertEquals(expected, MapColorMatcher.matchRgbScalar(rgb[0], rgb[1], rgb[2]));
            if (simdActive) {
                assertEquals(expected, MapColorMatcher.matchRgb(rgb[0], rgb[1], rgb[2]));
            }
        }

        final SplittableRandom rng = new SplittableRandom(0x50FA_262L);
        for (int n = 0; n < 4096; n++) {
            final int r = rng.nextInt(256);
            final int g = rng.nextInt(256);
            final int b = rng.nextInt(256);
            final byte expected = MapPalette.matchColor(new Color(r, g, b));
            assertEquals(expected, MapColorMatcher.matchRgbScalar(r, g, b));
            if (simdActive) {
                assertEquals(expected, MapColorMatcher.matchRgb(r, g, b));
            }
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    void imageToBytesMatchesVanillaWithAlphaTransparencyAndOptionalCache() {
        final BufferedImage img = new BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB);
        final SplittableRandom rng = new SplittableRandom(262L);
        for (int y = 0; y < 32; y++) {
            for (int x = 0; x < 32; x++) {
                final int a = (x + y) % 5 == 0 ? 64 : 255;
                final int rgb = (a << 24) | rng.nextInt(0x1_000000);
                img.setRGB(x, y, rgb);
            }
        }
        final byte[] vanilla = MapPalette.imageToBytes(img);

        // Scalar uncached
        SIMDDetection.initializeWithFlag(false);
        final byte[] scalarOut = MapColorMatcher.imageToBytes(img, null);
        assertArrayEquals(vanilla, scalarOut, "Uncached scalar imageToBytes must match vanilla");

        // SIMD uncached (when jdk.incubator.vector is loaded in test JVM)
        SIMDDetection.initializeWithFlag(true);
        final byte[] simdOut = MapColorMatcher.imageToBytes(img, null);
        assertArrayEquals(vanilla, simdOut, "Uncached SIMD imageToBytes must match vanilla");
    }

    @Test
    void full16MillionRgbCacheMatchesOfficialPaperMd5Hash() throws Exception {
        final byte[] simdCache = new byte[256 * 256 * 256];
        SIMDDetection.initializeWithFlag(true);
        assertTrue(SIMDDetection.isEnabled(), "Test JVM runs with --add-modules=jdk.incubator.vector so SIMD must be active");
        MapColorMatcher.fillColorCache(simdCache);
        final byte[] simdMd5 = MessageDigest.getInstance("MD5").digest(simdCache);
        assertEquals(
            EXPECTED_PAPER_248_COLOR_MD5,
            CraftMapColorCache.bytesToString(simdMd5),
            "Full 16,777,216-entry SIMD RGB cache must match Paper's official 248-color MD5 hash bit-for-bit"
        );

        final byte[] scalarCache = new byte[256 * 256 * 256];
        MapColorMatcher.fillColorCacheScalar(scalarCache);
        assertArrayEquals(
            simdCache,
            scalarCache,
            "Zero-alloc scalar RGB cache must match SIMD RGB cache bit-for-bit across all 16,777,216 colors"
        );
    }
}
