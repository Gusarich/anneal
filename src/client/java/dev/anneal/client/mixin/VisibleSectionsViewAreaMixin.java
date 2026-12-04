package dev.anneal.client.mixin;

import dev.anneal.client.metal.VisibleSections;
import net.minecraft.client.RotatingSectionStorage;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** be_filter: a new view area gets a fresh flag array, and each of its sections a reference to it. */
@Mixin(ViewArea.class)
public abstract class VisibleSectionsViewAreaMixin {
    @Shadow @Final private RotatingSectionStorage<SectionRenderDispatcher.RenderSection> sections;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void anneal$flags(CallbackInfo ci) {
        int[] f = VisibleSections.newArea(((ViewArea) (Object) this).size());
        for (var section : sections) {
            ((VisibleSections.Flagged) (Object) section).anneal$setFlags(f);
            // New sections are UNCOMPILED (no block entities); set bit 0 from the mesh anyway, as a swap would.
            VisibleSections.swapBegin(f, section.index);
            VisibleSections.swapEnd(f, section.index, section::getSectionMesh,
                m -> !((net.minecraft.client.renderer.chunk.SectionMesh) m).getRenderableBlockEntities().isEmpty());
        }
    }
}
