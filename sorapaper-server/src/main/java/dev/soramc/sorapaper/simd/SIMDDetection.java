package dev.soramc.sorapaper.simd;

import dev.soramc.sorapaper.config.SoraStaticConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Runtime SIMD ({@code jdk.incubator.vector}) capability detector with safe scalar fallback.
 *
 * <p>Deliberately avoids any compile-time or class-pool reference to {@code jdk.incubator.vector.*}
 * in this class so loading {@link SIMDDetection} never throws {@link NoClassDefFoundError} when
 * {@code --add-modules=jdk.incubator.vector} is absent from the JVM command line.</p>
 *
 * <p>Fixes the upstream Pufferfish/Gale/Leaf bug where {@code elementSize() < 2} (bit-width = 32)
 * was mistakenly checked instead of lane count {@code length() < 2}.</p>
 */
public final class SIMDDetection {
    private static final Logger LOGGER = LoggerFactory.getLogger("SoraPaperSIMD");

    private static volatile boolean initialized = false;
    private static volatile boolean enabled = false;
    private static volatile boolean testRunCompleted = false;
    private static volatile boolean unsupportingLaneSize = false;
    private static volatile int intVectorBitSize = 0;
    private static volatile int floatVectorBitSize = 0;
    private static volatile int intElementSize = 0;
    private static volatile int floatElementSize = 0;
    private static volatile int intLaneCount = 0;
    private static volatile int floatLaneCount = 0;
    private static volatile String failureReason = "not initialized";

    private SIMDDetection() {
    }

    /**
     * Evaluates a vector probe result using lane counts ({@code VectorSpecies#length() >= 2}),
     * never bit widths ({@code elementSize()}).
     */
    public static ProbeResult evaluateProbe(
        final int intBits,
        final int intElemBits,
        final int intLanes,
        final int floatBits,
        final int floatElemBits,
        final int floatLanes
    ) {
        if (intLanes < 2 || floatLanes < 2 || intBits < 64 || floatBits < 64) {
            return new ProbeResult(
                false, true, true,
                intBits, floatBits, intElemBits, floatElemBits, intLanes, floatLanes,
                "insufficient lane count (intLanes=" + intLanes + ", floatLanes=" + floatLanes + ")"
            );
        }
        return new ProbeResult(
            true, true, false,
            intBits, floatBits, intElemBits, floatElemBits, intLanes, floatLanes,
            "ok"
        );
    }

    /**
     * Probes the JVM for {@code jdk.incubator.vector} without referencing incubator classes in
     * bytecode. Never throws; returns a scalar-fallback {@link ProbeResult} on any error.
     */
    public static ProbeResult probeCurrentJvm() {
        try {
            Class<?> intVectorClass = Class.forName("jdk.incubator.vector.IntVector");
            Class<?> floatVectorClass = Class.forName("jdk.incubator.vector.FloatVector");
            Class<?> speciesClass = Class.forName("jdk.incubator.vector.VectorSpecies");

            Field intSpeciesField = intVectorClass.getField("SPECIES_PREFERRED");
            Field floatSpeciesField = floatVectorClass.getField("SPECIES_PREFERRED");

            Object intSpecies = intSpeciesField.get(null);
            Object floatSpecies = floatSpeciesField.get(null);

            Method vectorBitSizeMethod = speciesClass.getMethod("vectorBitSize");
            Method elementSizeMethod = speciesClass.getMethod("elementSize");
            Method lengthMethod = speciesClass.getMethod("length");

            int iBits = (Integer) vectorBitSizeMethod.invoke(intSpecies);
            int fBits = (Integer) vectorBitSizeMethod.invoke(floatSpecies);
            int iElem = (Integer) elementSizeMethod.invoke(intSpecies);
            int fElem = (Integer) elementSizeMethod.invoke(floatSpecies);
            int iLanes = (Integer) lengthMethod.invoke(intSpecies);
            int fLanes = (Integer) lengthMethod.invoke(floatSpecies);

            return evaluateProbe(iBits, iElem, iLanes, fBits, fElem, fLanes);
        } catch (Throwable t) {
            String reason = t.getClass().getSimpleName() + (t.getMessage() != null ? ": " + t.getMessage() : "");
            return new ProbeResult(false, false, false, 0, 0, 0, 0, 0, 0, reason);
        }
    }

    /**
     * Initializes SIMD detection according to {@link SoraStaticConfig#SIMD_VECTOR_API}.
     */
    public static synchronized void initialize() {
        if (initialized) {
            return;
        }
        initializeWithFlag(SoraStaticConfig.SIMD_VECTOR_API);
    }

    /**
     * Initializes SIMD detection explicitly with a boolean gate (useful for isolated tests).
     */
    public static synchronized void initializeWithFlag(final boolean configEnabled) {
        initialized = true;
        if (!configEnabled) {
            applyResult(new ProbeResult(false, false, false, 0, 0, 0, 0, 0, 0, "disabled in sorapaper.yml"));
            return;
        }
        ProbeResult result = probeCurrentJvm();
        applyResult(result);
        if (result.enabled()) {
            LOGGER.info(
                "SIMD Vector API enabled (int={}bit/{} lanes, float={}bit/{} lanes)",
                result.intVectorBitSize(), result.intLaneCount(),
                result.floatVectorBitSize(), result.floatLaneCount()
            );
        } else {
            LOGGER.warn("SIMD Vector API requested but unavailable ({}); using scalar fallback", result.reason());
        }
    }

    static synchronized void resetForTesting() {
        initialized = false;
        applyResult(new ProbeResult(false, false, false, 0, 0, 0, 0, 0, 0, "not initialized"));
    }

    private static void applyResult(final ProbeResult result) {
        enabled = result.enabled();
        testRunCompleted = result.testRunCompleted();
        unsupportingLaneSize = result.unsupportingLaneSize();
        intVectorBitSize = result.intVectorBitSize();
        floatVectorBitSize = result.floatVectorBitSize();
        intElementSize = result.intElementSize();
        floatElementSize = result.floatElementSize();
        intLaneCount = result.intLaneCount();
        floatLaneCount = result.floatLaneCount();
        failureReason = result.reason();
    }

    public static boolean isInitialized() { return initialized; }
    public static boolean isEnabled() { return enabled; }
    public static boolean testRunCompleted() { return testRunCompleted; }
    public static boolean unsupportingLaneSize() { return unsupportingLaneSize; }
    public static int intVectorBitSize() { return intVectorBitSize; }
    public static int floatVectorBitSize() { return floatVectorBitSize; }
    public static int intElementSize() { return intElementSize; }
    public static int floatElementSize() { return floatElementSize; }
    public static int intLaneCount() { return intLaneCount; }
    public static int floatLaneCount() { return floatLaneCount; }
    public static String failureReason() { return failureReason; }

    public static String statusSummary() {
        if (!initialized) {
            return "uninitialized";
        }
        if (enabled) {
            return "enabled (int " + intVectorBitSize + "b/" + intLaneCount + "x, float " + floatVectorBitSize + "b/" + floatLaneCount + "x)";
        }
        return "scalar fallback (" + failureReason + ")";
    }

    public record ProbeResult(
        boolean enabled,
        boolean testRunCompleted,
        boolean unsupportingLaneSize,
        int intVectorBitSize,
        int floatVectorBitSize,
        int intElementSize,
        int floatElementSize,
        int intLaneCount,
        int floatLaneCount,
        String reason
    ) {
    }
}
