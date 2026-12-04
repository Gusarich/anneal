package dev.anneal.client.mixin;

import dev.anneal.client.metal.VisibleSections;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** be_filter flag maintenance around every mesh swap of a section (see {@link VisibleSections}); any thread. */
@Mixin(SectionRenderDispatcher.RenderSection.class)
public abstract class VisibleSectionFlagsMixin implements VisibleSections.Flagged {
    @Shadow @Final public int index;
    @Shadow public abstract SectionMesh getSectionMesh();
    @Unique private volatile int[] anneal$flags;

    @Override public int[] anneal$flags() { return anneal$flags; }
    @Override public void anneal$setFlags(int[] flags) { anneal$flags = flags; }

    @Unique
    private void anneal$end(int[] f) {
        VisibleSections.swapEnd(f, index, this::getSectionMesh, m -> !((SectionMesh) m).getRenderableBlockEntities().isEmpty());
    }

    @Inject(method = "setSectionMesh", at = @At("HEAD"))
    private void anneal$swapBegin(SectionMesh mesh, CallbackInfoReturnable<SectionMesh> cir) { VisibleSections.swapBegin(anneal$flags, index); }

    @Inject(method = "setSectionMesh", at = @At("RETURN"))
    private void anneal$swapEnd(SectionMesh mesh, CallbackInfoReturnable<SectionMesh> cir) { anneal$end(anneal$flags); }

    @Inject(method = "reset", at = @At("HEAD"))
    private void anneal$resetBegin(CallbackInfo ci) { VisibleSections.swapBegin(anneal$flags, index); }

    @Inject(method = "reset", at = @At("RETURN"))
    private void anneal$resetEnd(CallbackInfo ci) { anneal$end(anneal$flags); }
}
