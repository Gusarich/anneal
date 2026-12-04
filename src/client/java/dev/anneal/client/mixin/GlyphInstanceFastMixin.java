package dev.anneal.client.mixin;

import dev.anneal.client.fast.FastText;
import net.minecraft.client.gui.font.glyphs.BakedSheetGlyph;
import net.minecraft.network.chat.Style;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** Exposes vanilla's glyph fields to shared GUI text runs. */
@Mixin(targets = "net.minecraft.client.gui.font.glyphs.BakedSheetGlyph$GlyphInstance")
public abstract class GlyphInstanceFastMixin implements FastText.Styled {
    @Shadow @Final private float x;
    @Shadow @Final private float y;
    @Shadow @Final private int color;
    @Shadow @Final private int shadowColor;
    @Shadow @Final private BakedSheetGlyph glyph;
    @Shadow @Final private Style style;
    @Shadow @Final private float boldOffset;
    @Shadow @Final private float shadowOffset;

    @Override public float anneal$x() { return x; }
    @Override public float anneal$y() { return y; }
    @Override public int anneal$color() { return color; }
    @Override public int anneal$shadowColor() { return shadowColor; }
    @Override public FastText.Sheet anneal$sheet() { return (FastText.Sheet) (Object) glyph; }
    @Override public boolean anneal$italic() { return style.isItalic(); }
    @Override public boolean anneal$bold() { return style.isBold(); }
    @Override public float anneal$boldOffset() { return boldOffset; }
    @Override public float anneal$shadowOffset() { return shadowOffset; }
}
