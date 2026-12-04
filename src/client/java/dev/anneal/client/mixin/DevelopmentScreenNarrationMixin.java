package dev.anneal.client.mixin;

import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Narration timing is present only with the development recorder. */
@Mixin(Screen.class)
public abstract class DevelopmentScreenNarrationMixin {
    @Inject(method = "triggerImmediateNarration", at = @At("HEAD"))
    private void anneal$narrationBegin(boolean onlyChanged, CallbackInfo ci) {
        if (dev.anneal.client.development.ScreenOpenTiming.timing()) dev.anneal.client.development.ScreenOpenTiming.add(dev.anneal.client.development.ScreenOpenTiming.NARRATION, -System.nanoTime());
    }

    @Inject(method = "triggerImmediateNarration", at = @At("RETURN"))
    private void anneal$narrationEnd(boolean onlyChanged, CallbackInfo ci) {
        if (dev.anneal.client.development.ScreenOpenTiming.timing()) dev.anneal.client.development.ScreenOpenTiming.add(dev.anneal.client.development.ScreenOpenTiming.NARRATION, System.nanoTime());
    }
}
