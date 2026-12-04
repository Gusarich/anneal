package dev.anneal.client.mixin;

import dev.anneal.client.metal.VisibleSections;
import net.minecraft.client.renderer.SectionOcclusionGraph;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The visible list is rebuilt only here (after LevelRenderer.clearVisibleSections): the dense copy is stale. */
@Mixin(SectionOcclusionGraph.class)
public abstract class VisibleSectionsListMixin {
    @Inject(method = "addSectionsInFrustum", at = @At("RETURN"))
    private void anneal$listChanged(CallbackInfo ci) { VisibleSections.listChanged(); }
}
