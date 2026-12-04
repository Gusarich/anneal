package dev.anneal.client.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.anneal.client.text.OutlineMemo;
import dev.anneal.client.text.TextSequence;
import net.minecraft.client.gui.Font;
import net.minecraft.util.FormattedCharSequence;
import org.spongepowered.asm.mixin.Mixin;

/** outline_memo: the 8x outline layout of a kept sequence (glowing sign lines) reused on the render thread. */
@Mixin(Font.class)
public abstract class OutlineMemoMixin {
    @WrapMethod(method = "prepare8xTextOutline(Lnet/minecraft/util/FormattedCharSequence;FFI)Lnet/minecraft/client/gui/Font$PreparedText;")
    private Font.PreparedText anneal$memoOutline(FormattedCharSequence text, float x, float y, int color, Operation<Font.PreparedText> original) {
        if (!(text instanceof TextSequence.Seq seq) || !OutlineMemo.enabled() || !RenderSystem.isOnRenderThread())
            return original.call(text, x, y, color);
        Object hit = OutlineMemo.lookup(seq, this, x, y, color);
        if (hit != null) return (Font.PreparedText) hit;
        Font.PreparedText prepared = original.call(text, x, y, color);
        OutlineMemo.store(seq, this, x, y, color, prepared);
        return prepared;
    }
}
