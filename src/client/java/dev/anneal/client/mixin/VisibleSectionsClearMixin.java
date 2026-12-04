package dev.anneal.client.mixin;

import dev.anneal.client.metal.VisibleSections;
import net.minecraft.client.renderer.LevelRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** LevelRenderer.clearVisibleSections (also from invalidateCompiledGeometry and resetLevelRenderData). */
@Mixin(LevelRenderer.class)
public abstract class VisibleSectionsClearMixin {
    @Inject(method = "clearVisibleSections", at = @At("RETURN"))
    private void anneal$cleared(CallbackInfo ci) { VisibleSections.listChanged(); }
}
