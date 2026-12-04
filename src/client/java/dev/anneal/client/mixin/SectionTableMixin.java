package dev.anneal.client.mixin;

import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Publish native terrain revisions after vanilla installs or resets a section mesh. */
@Mixin(SectionRenderDispatcher.RenderSection.class)
public abstract class SectionTableMixin implements dev.anneal.client.metal.NativeTerrainSection {
    @Shadow private long uploadedTime;
    @Override public long anneal$uploadedTime(){return uploadedTime;}

    @Inject(method = "setSectionMesh", at = @At("RETURN"))
    private void anneal$meshSet(SectionMesh mesh, CallbackInfoReturnable<SectionMesh> cir) {
        dev.anneal.client.metal.NativeTerrainUpdates.changed((SectionRenderDispatcher.RenderSection)(Object)this);
    }

    @Inject(method = "reset", at = @At("RETURN"))
    private void anneal$reset(CallbackInfo ci) {
        dev.anneal.client.metal.NativeTerrainUpdates.changed((SectionRenderDispatcher.RenderSection)(Object)this);
    }
}
