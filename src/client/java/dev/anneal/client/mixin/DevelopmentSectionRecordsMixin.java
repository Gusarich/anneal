package dev.anneal.client.mixin;

import dev.anneal.client.metal.SectionTable;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Original terrain record invalidation, retained only for development controls. */
@Mixin(SectionRenderDispatcher.RenderSection.class)
public abstract class DevelopmentSectionRecordsMixin {
    @Shadow @Final public int index;
    @Inject(method="setSectionMesh",at=@At("RETURN"))
    private void anneal$meshSet(SectionMesh mesh,CallbackInfoReturnable<SectionMesh> ci){SectionTable.invalidate(index);}
    @Inject(method="indexBufferUploadCallback",at=@At("RETURN"))
    private void anneal$indexUploaded(CompiledSectionMesh mesh,ChunkSectionLayer layer,boolean sorted,CallbackInfo ci){
        SectionTable.indexUploaded(index);
    }
    @Inject(method="reset",at=@At("RETURN"))
    private void anneal$reset(CallbackInfo ci){SectionTable.invalidate(index);}
}
