package dev.anneal.client.mixin;
import dev.anneal.client.bench.StageProfiler;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
@Mixin(SectionRenderDispatcher.class)
public abstract class DevelopmentSectionDispatcherMixin {
    @Inject(method="uploadTerrainBuffersToGpu",at=@At("HEAD")) private void anneal$uploadBegin(CallbackInfo ci){StageProfiler.begin(StageProfiler.UPLOAD);}
    @Inject(method="dispose",at=@At("HEAD")) private void anneal$releaseFaces(CallbackInfo ci){dev.anneal.client.metal.FaceSkip.reset();}
    @Inject(method="uploadTerrainBuffersToGpu",at=@At("RETURN")) private void anneal$uploadEnd(CallbackInfo ci){
        if(dev.anneal.client.metal.FaceSkip.enabled())dev.anneal.client.metal.FaceSkip.upload();
        StageProfiler.end(StageProfiler.UPLOAD);
    }
}
