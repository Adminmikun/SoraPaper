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
        public static RecordSafeItemLore of(final List<String> lines, final AtomicInteger styleInvocations) {
            return new RecordSafeItemLore(
                lines,
                ItemLoreFastEquals.wrapDefaultStyled(lines, s -> {
                    styleInvocations.incrementAndGet();
                    return "styled:" + s;
                })
            );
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

        // 1. Empty lore shares the exact same empty list reference (styledLines == lines)
        RecordSafeItemLore emptyA = RecordSafeItemLore.of(List.of(), styleCalls);
        RecordSafeItemLore emptyB = RecordSafeItemLore.of(List.of(), styleCalls);
        assertSame(emptyA.lines(), emptyA.styledLines());
        assertEquals(emptyA, emptyB);
        assertEquals(0, styleCalls.get());

        // 2. Non-empty default-styled instances skip transform evaluation during equals()
        RecordSafeItemLore a = RecordSafeItemLore.of(List.of("Sharpness X", "Soulbound"), styleCalls);
        RecordSafeItemLore b = RecordSafeItemLore.of(List.of("Sharpness X", "Soulbound"), styleCalls);
        RecordSafeItemLore diff = RecordSafeItemLore.of(List.of("Sharpness IX", "Soulbound"), styleCalls);

        assertEquals(a, a);
        assertEquals(a, b);
        assertNotEquals(a, diff);
        assertEquals(0, styleCalls.get(), "equals() must not invoke style transform on default-styled ItemLore");
    }

    @Test
    void customStyledLinesViaCanonicalConstructorAreComparedAccurately() {
        AtomicInteger styleCalls = new AtomicInteger();
        List<String> rawLines = List.of("Mythic Blade");

        RecordSafeItemLore defaultStyled = RecordSafeItemLore.of(rawLines, styleCalls);
        RecordSafeItemLore sameCustomStyled = new RecordSafeItemLore(rawLines, List.of("styled:Mythic Blade"));
        RecordSafeItemLore differentCustomStyled = new RecordSafeItemLore(rawLines, List.of("GOLD:Mythic Blade"));

        // Comparing default-styled vs custom-styled MUST evaluate styledLines accurately (no false collision!)
        assertEquals(defaultStyled, sameCustomStyled);
        assertEquals(sameCustomStyled, defaultStyled);
        assertNotEquals(defaultStyled, differentCustomStyled);
        assertNotEquals(differentCustomStyled, defaultStyled);
        assertTrue(styleCalls.get() > 0, "Mixed default vs custom styledLines must evaluate transform to preserve vanilla parity");
    }
}
