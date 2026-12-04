package dev.anneal.client.mixin;

import dev.anneal.client.text.NameTagMemo;
import net.minecraft.client.gui.font.FontSet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Font reloads invalidate name-tag widths, GUI widths and outline layouts. */
@Mixin(FontSet.class)
public abstract class NameTagFontEpochMixin {
    @Inject(method = "resetTextures", at = @At("HEAD"))
    private void anneal$fontsChanged(CallbackInfo ci) { NameTagMemo.fontEpoch++; dev.anneal.client.text.TextSequence.fontEpoch++; }
}
