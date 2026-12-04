package dev.anneal.client.mixin;

import dev.anneal.client.play.PlayStages;
import net.minecraft.client.gui.Gui;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Gameplay-recorder scope around GUI and HUD extraction. */
@Mixin(Gui.class)
public abstract class PlayGuiMixin {
    @Inject(method="extractRenderState(Lnet/minecraft/client/DeltaTracker;ZZ)V",at=@At("HEAD"))
    private void anneal$guiExtractBegin(CallbackInfo ci){PlayStages.begin(PlayStages.GUI_EXTRACT);}
    @Inject(method="extractRenderState(Lnet/minecraft/client/DeltaTracker;ZZ)V",at=@At("RETURN"))
    private void anneal$guiExtractEnd(CallbackInfo ci){PlayStages.end(PlayStages.GUI_EXTRACT);}
}
