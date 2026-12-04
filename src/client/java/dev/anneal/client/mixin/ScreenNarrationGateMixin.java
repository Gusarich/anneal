package dev.anneal.client.mixin;

import dev.anneal.client.play.ScreenOpen;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.NarratorStatus;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Skips building narration text while the narrator option is OFF ({@code screen_open_fixes}). Vanilla gates it only on
 * the text-to-speech library being loaded, builds the text on every screen init, and then drops it in
 * {@code GameNarrator.saySystemNow} because the status is OFF. Nothing is spoken or logged either way.
 */
@Mixin(Screen.class)
public abstract class ScreenNarrationGateMixin {
    @Inject(method = "shouldRunNarration", at = @At("HEAD"), cancellable = true)
    private void anneal$narratorOff(CallbackInfoReturnable<Boolean> cir) {
        if (!ScreenOpen.fixes() || SharedConstants.DEBUG_UI_NARRATION) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.options != null && mc.options.narrator().get() == NarratorStatus.OFF) {
            ScreenOpen.narrationSkipped();
            cir.setReturnValue(false);
        }
    }

}
