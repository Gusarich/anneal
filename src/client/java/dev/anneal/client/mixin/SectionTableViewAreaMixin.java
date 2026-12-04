package dev.anneal.client.mixin;

import dev.anneal.client.metal.SectionTable;
import net.minecraft.client.renderer.ViewArea;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** A new view area creates a fresh native scene epoch. */
@Mixin(ViewArea.class)
public abstract class SectionTableViewAreaMixin {
    @org.spongepowered.asm.mixin.Shadow @org.spongepowered.asm.mixin.Final
    private net.minecraft.client.RotatingSectionStorage<net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection> sections;
    @Inject(method = "<init>", at = @At("RETURN"))
    private void anneal$created(CallbackInfo ci) {
        if(dev.anneal.BuildProfile.DEVELOPMENT)SectionTable.reset(((ViewArea) (Object) this).size());
        dev.anneal.client.metal.NativeTerrainUpdates.reset(sections,((ViewArea)(Object)this).size());
    }
}
