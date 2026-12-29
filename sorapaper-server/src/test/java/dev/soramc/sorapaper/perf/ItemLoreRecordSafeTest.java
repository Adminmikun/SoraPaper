package dev.soramc.sorapaper.perf;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ItemLoreRecordSafeTest {

    /**
     * Mirrors Minecraft 26.2's {@code public record ItemLore(List<Component> lines, List<Component> styledLines)}
     * with SoraPaper's record-safe fast-path {@code equals()}.
     */
    public record RecordSafeItemLore(List<String> lines, List<String> styledLines) {
        public static RecordSafeItemLore of(final List<String> lines, final java.util.function.Function<String, String> transform) {
            return new RecordSafeItemLore(lines, ItemLoreFastEquals.wrapDefaultStyled(lines, transform));
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof RecordSafeItemLore other)) {
                return false;
            }
            return ItemLoreFastEquals.equalsLore(this, other, this.lines, this.styledLines, other.lines, other.styledLines);
        }
    }

    @Test
    void preservesJavaRecordReflectionAbi() {
        assertTrue(RecordSafeItemLore.class.isRecord(), "ItemLore MUST remain a Java record to preserve plugin/serializer ABI");
        assertEquals(2, RecordSafeItemLore.class.getRecordComponents().length);
        assertEquals("lines", RecordSafeItemLore.class.getRecordComponents()[0].getName());
        assertEquals("styledLines", RecordSafeItemLore.class.getRecordComponents()[1].getName());
    }

    @Test
    void skipsStyledLinesEvaluationOnIdentityEmptyAndDefaultStyledInstances() {
        AtomicInteger styleCalls = new AtomicInteger();
        java.util.function.Function<String, String> canonicalTransform = s -> {
            styleCalls.incrementAndGet();
            return "styled:" + s;
        };

        // 1. Empty lore shares the exact same empty list reference (styledLines == lines)
        RecordSafeItemLore emptyA = RecordSafeItemLore.of(List.of(), canonicalTransform);
        RecordSafeItemLore emptyB = RecordSafeItemLore.of(List.of(), canonicalTransform);
        assertSame(emptyA.lines(), emptyA.styledLines());
        assertEquals(emptyA, emptyB);
        assertEquals(0, styleCalls.get());

        // 2. Non-empty default-styled instances with shared canonical transform skip transform evaluation during equals()
        RecordSafeItemLore a = RecordSafeItemLore.of(List.of("Sharpness X", "Soulbound"), canonicalTransform);
        RecordSafeItemLore b = RecordSafeItemLore.of(List.of("Sharpness X", "Soulbound"), canonicalTransform);
        RecordSafeItemLore diff = RecordSafeItemLore.of(List.of("Sharpness IX", "Soulbound"), canonicalTransform);

        assertEquals(a, a);
        assertEquals(a, b);
        assertNotEquals(a, diff);
        assertEquals(0, styleCalls.get(), "equals() must not invoke style transform on default-styled ItemLore");
    }

    @Test
    void customStyledLinesViaCanonicalConstructorAreComparedAccurately() {
        AtomicInteger styleCalls = new AtomicInteger();
        java.util.function.Function<String, String> canonicalTransform = s -> {
            styleCalls.incrementAndGet();
            return "styled:" + s;
        };
        List<String> rawLines = List.of("Mythic Blade");

        RecordSafeItemLore defaultStyled = RecordSafeItemLore.of(rawLines, canonicalTransform);
        RecordSafeItemLore sameCustomStyled = new RecordSafeItemLore(rawLines, List.of("styled:Mythic Blade"));
        RecordSafeItemLore differentCustomStyled = new RecordSafeItemLore(rawLines, List.of("GOLD:Mythic Blade"));

        // Comparing default-styled vs custom-styled MUST evaluate styledLines accurately (no false collision!)
        assertEquals(defaultStyled, sameCustomStyled);
        assertEquals(sameCustomStyled, defaultStyled);
        assertNotEquals(defaultStyled, differentCustomStyled);
        assertNotEquals(differentCustomStyled, defaultStyled);
        assertTrue(styleCalls.get() > 0, "Mixed default vs custom styledLines must evaluate transform to preserve vanilla parity");
    }

    @Test
    void defaultStyledListsWithDistinctTransformsOrBackingListsNeverFalseMatch() {
        List<String> lines = List.of("Alpha");
        List<String> otherBacking = List.of("Beta");
        java.util.function.Function<String, String> purple = s -> "PURPLE:" + s;
        java.util.function.Function<String, String> gold = s -> "GOLD:" + s;

        RecordSafeItemLore a = RecordSafeItemLore.of(lines, purple);
        RecordSafeItemLore bDiffTransform = RecordSafeItemLore.of(lines, gold);
        assertNotEquals(a, bDiffTransform, "Distinct transforms must fall back to styledLines comparison and not false-match");

        // Same transform, but styledLines wraps a different backing list than lines
        RecordSafeItemLore cWrongBacking = new RecordSafeItemLore(lines, ItemLoreFastEquals.wrapDefaultStyled(otherBacking, purple));
        assertNotEquals(a, cWrongBacking, "DefaultStyledList wrapping a different backing list must not false-match");
    }
}
