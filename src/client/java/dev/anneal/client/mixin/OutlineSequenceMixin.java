package dev.anneal.client.mixin;

import dev.anneal.client.text.TextSequence;
import net.minecraft.client.resources.language.ClientLanguage;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.util.FormattedCharSequence;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Attach outline ownership to immutable visual-order sequences. */
@Mixin(ClientLanguage.class)
public abstract class OutlineSequenceMixin {
    @Inject(method = "getVisualOrder", at = @At("RETURN"), cancellable = true)
    private void anneal$wrapSequence(FormattedText text, CallbackInfoReturnable<FormattedCharSequence> cir) {
        FormattedCharSequence s = cir.getReturnValue();
        FormattedCharSequence wrapped = TextSequence.wrap(s);
        if (wrapped != s) cir.setReturnValue(wrapped);
    }
}
