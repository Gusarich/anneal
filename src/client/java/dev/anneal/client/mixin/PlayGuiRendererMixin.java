package dev.anneal.client.mixin;

import dev.anneal.client.play.PlayStages;
import net.minecraft.client.gui.render.GuiRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Gameplay-recorder scope around GUI rendering. */
@Mixin(GuiRenderer.class)
public abstract class PlayGuiRendererMixin {
    @Inject(method="render()V",at=@At("HEAD"))
    private void anneal$guiRenderBegin(CallbackInfo ci){PlayStages.begin(PlayStages.GUI_RENDER);}
    @Inject(method="render()V",at=@At("RETURN"))
    private void anneal$guiRenderEnd(CallbackInfo ci){PlayStages.end(PlayStages.GUI_RENDER);}
}
