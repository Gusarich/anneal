package dev.anneal.client.text;

import net.minecraft.network.chat.FontDescription;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.FormattedCharSink;

/** Owns glowing-text outline layouts without caching ordinary text preparation or widths. */
public final class TextSequence {
    private TextSequence() {}

    /** Font reloads invalidate outline layouts and GUI width caches. */
    public static volatile int fontEpoch;

    /** ClientLanguage already snapshots the characters and styles. Preserve EMPTY identity. */
    public static FormattedCharSequence wrap(FormattedCharSequence sequence) {
        if (!OutlineMemo.enabled() || sequence == null || sequence == FormattedCharSequence.EMPTY || sequence instanceof Seq)
            return sequence;
        return new Seq(sequence);
    }

    public static final class Seq implements FormattedCharSequence {
        final FormattedCharSequence delegate;
        byte clean = -1;
        OutlineMemo.Slot outline;

        Seq(FormattedCharSequence delegate) { this.delegate = delegate; }

        @Override public boolean accept(FormattedCharSink sink) { return delegate.accept(sink); }
    }

    /** Random glyphs and live sprite fonts must be prepared each time. */
    static boolean cacheable(FormattedCharSequence sequence) {
        boolean[] ok = {true};
        sequence.accept((position, style, codepoint) -> {
            if (style.isObfuscated() && codepoint != 32 || !(style.getFont() instanceof FontDescription.Resource)) {
                ok[0] = false;
                return false;
            }
            return true;
        });
        return ok[0];
    }

    static boolean clean(Seq sequence) {
        if (sequence.clean < 0) sequence.clean = (byte) (cacheable(sequence.delegate) ? 1 : 0);
        return sequence.clean == 1;
    }
}
