package dev.soramc.sorapaper.perf;

import java.util.AbstractList;
import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.function.Function;

/**
 * Record-safe fast-path helpers for {@code net.minecraft.world.item.component.ItemLore}.
 *
 * <p>Preserves {@code ItemLore} as a genuine Java {@code public record} (zero reflection,
 * {@code Class#isRecord()}, or {@code getRecordComponents()} ABI breakage) while eliminating
 * repeated {@code ComponentUtils.mergeStyles} allocations during {@code ItemLore#equals}.</p>
 */
public final class ItemLoreFastEquals {
    private ItemLoreFastEquals() {
    }

    /**
     * Wraps a deterministic default-styled transform view of {@code lines}. Because two
     * {@code DefaultStyledList} views produced with the same pure styling transform over equal
     * {@code lines} lists are guaranteed element-wise equal, {@link #equalsLore} can skip
     * evaluating {@code styledLines} altogether when both sides use this wrapper.
     */
    public static <T> List<T> wrapDefaultStyled(final List<T> lines, final Function<T, T> styleTransform) {
        Objects.requireNonNull(lines, "lines");
        Objects.requireNonNull(styleTransform, "styleTransform");
        if (lines.isEmpty()) {
            return lines;
        }
        return new DefaultStyledList<>(lines, styleTransform);
    }

    /**
     * Record-safe equality helper for {@code ItemLore(List lines, List styledLines)}.
     *
     * <ol>
     *   <li>Short-circuits on reference identity ({@code self == other}).</li>
     *   <li>Compares {@code lines} first so mismatches never touch {@code styledLines}.</li>
     *   <li>Skips {@code styledLines} comparison when {@code aStyled == aLines && bStyled == bLines}
     *       or when both {@code styledLines} are deterministic {@link DefaultStyledList} views.</li>
     *   <li>Falls back to exact {@code aStyled.equals(bStyled)} if either side supplied custom
     *       styled lines via the 2-arg canonical record constructor.</li>
     * </ol>
     */
    public static <T> boolean equalsLore(
        final Object self,
        final Object other,
        final List<T> selfLines,
        final List<T> selfStyled,
        final List<T> otherLines,
        final List<T> otherStyled
    ) {
        if (self == other) {
            if (dev.soramc.sorapaper.config.SoraStaticConfig.DIAGNOSTICS_CACHE_COUNTERS) {
                SoraDiagnostics.recordItemLoreFastHit();
            }
            return true;
        }
        if (!Objects.equals(selfLines, otherLines)) {
            if (dev.soramc.sorapaper.config.SoraStaticConfig.DIAGNOSTICS_CACHE_COUNTERS) {
                SoraDiagnostics.recordItemLoreFastHit();
            }
            return false;
        }
        if (selfStyled == selfLines && otherStyled == otherLines) {
            if (dev.soramc.sorapaper.config.SoraStaticConfig.DIAGNOSTICS_CACHE_COUNTERS) {
                SoraDiagnostics.recordItemLoreFastHit();
            }
            return true;
        }
        if (selfStyled instanceof DefaultStyledList<?> a
                && otherStyled instanceof DefaultStyledList<?> b
                && a.backing == selfLines
                && b.backing == otherLines
                && a.transform == b.transform) {
            if (dev.soramc.sorapaper.config.SoraStaticConfig.DIAGNOSTICS_CACHE_COUNTERS) {
                SoraDiagnostics.recordItemLoreFastHit();
            }
            return true;
        }
        if (dev.soramc.sorapaper.config.SoraStaticConfig.DIAGNOSTICS_CACHE_COUNTERS) {
            SoraDiagnostics.recordItemLoreFallback();
        }
        return Objects.equals(selfStyled, otherStyled);
    }

    public static final class DefaultStyledList<T> extends AbstractList<T> implements RandomAccess {
        private final List<T> backing;
        private final Function<T, T> transform;

        DefaultStyledList(final List<T> backing, final Function<T, T> transform) {
            this.backing = backing;
            this.transform = transform;
        }

        @Override
        public T get(final int index) {
            return this.transform.apply(this.backing.get(index));
        }

        @Override
        public int size() {
            return this.backing.size();
        }
    }
}
