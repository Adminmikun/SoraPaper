package dev.soramc.sorapaper.simd;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SimdDetectionFallbackTest {

    @AfterEach
    void tearDown() {
        SIMDDetection.resetForTesting();
    }

    @Test
    void laneCountBugFixRejectsSingleLaneEvenWhenElementSizeIs32Bits() {
        // Upstream Leaf/Pufferfish bug checked elementSize() < 2 (which is always 32 bits!).
        // With 1 lane (32-bit scalar), evaluateProbe MUST flag unsupportingLaneSize=true and enabled=false.
        SIMDDetection.ProbeResult singleLane = SIMDDetection.evaluateProbe(32, 32, 1, 32, 32, 1);
        assertFalse(singleLane.enabled(), "Single-lane vector must NOT enable SIMD");
        assertTrue(singleLane.testRunCompleted());
        assertTrue(singleLane.unsupportingLaneSize());

        // Mixed: int has 4 lanes (128b) but float has 1 lane -> reject
        SIMDDetection.ProbeResult mixed = SIMDDetection.evaluateProbe(128, 32, 4, 32, 32, 1);
        assertFalse(mixed.enabled());
        assertTrue(mixed.unsupportingLaneSize());

        // AVX2 (256-bit / 8 lanes) -> enabled
        SIMDDetection.ProbeResult avx2 = SIMDDetection.evaluateProbe(256, 32, 8, 256, 32, 8);
        assertTrue(avx2.enabled());
        assertTrue(avx2.testRunCompleted());
        assertFalse(avx2.unsupportingLaneSize());

        // AVX-512 (512-bit / 16 lanes, e.g. Ryzen 9 9950X) -> enabled
        SIMDDetection.ProbeResult avx512 = SIMDDetection.evaluateProbe(512, 32, 16, 512, 32, 16);
        assertTrue(avx512.enabled());
        assertEquals(16, avx512.intLaneCount());
        assertEquals(16, avx512.floatLaneCount());
    }

    @Test
    void disabledConfigFlagUsesScalarFallbackWithoutProbing() {
        SIMDDetection.initializeWithFlag(false);
        assertTrue(SIMDDetection.isInitialized());
        assertFalse(SIMDDetection.isEnabled());
        assertFalse(SIMDDetection.testRunCompleted());
        assertTrue(SIMDDetection.statusSummary().contains("scalar fallback"));
    }

    @Test
    void enablingProbeNeverThrowsWhenIncubatorModuleIsAbsentOrPresent() {
        assertDoesNotThrow(() -> SIMDDetection.initializeWithFlag(true));
        assertTrue(SIMDDetection.isInitialized());

        // If jdk.incubator.vector was passed to the test JVM, lane counts must be >= 2 when enabled;
        // if absent, SIMDDetection cleanly stays in scalar fallback without NoClassDefFoundError.
        if (SIMDDetection.isEnabled()) {
            assertTrue(SIMDDetection.intLaneCount() >= 2);
            assertTrue(SIMDDetection.floatLaneCount() >= 2);
            assertTrue(SIMDDetection.intVectorBitSize() >= 64);
            assertTrue(SIMDDetection.floatVectorBitSize() >= 64);
        } else {
            assertNotNull(SIMDDetection.failureReason());
            assertFalse(SIMDDetection.failureReason().isBlank());
        }
    }
}
