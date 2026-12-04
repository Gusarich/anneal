package dev.anneal.client.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.anneal.client.text.NameTagMemo;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.SubmitNodeCollection;
import net.minecraft.network.chat.FormattedText;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** nametag_memo: a memoized name tag's width under the same font, font epoch and language. */
@Mixin(SubmitNodeCollection.class)
public abstract class NameTagWidthMixin {
    @WrapOperation(method = "submitNameTag", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/Font;width(Lnet/minecraft/network/chat/FormattedText;)I"))
    private int anneal$memoWidth(Font font, FormattedText text, Operation<Integer> original) {
        int w = NameTagMemo.width(font, text);
        if (w != Integer.MIN_VALUE) return w;
        int measured = original.call(font, text);
        NameTagMemo.widthComputed(font, text, measured);
        return measured;
    }
}
