package dev.anneal.client.mixin;
import dev.anneal.client.bench.StageProfiler;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
@Mixin(GameRenderer.class)
public abstract class DevelopmentGameRendererMixin {
    /** face_skip: the exact level projection (perspective x view bob/hurt/spin) the terrain draws use. */
    @ModifyArg(method="renderLevel",at=@At(value="INVOKE",target="Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lorg/joml/Matrix4f;)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;"))
    private org.joml.Matrix4f anneal$faceSkipProjection(org.joml.Matrix4f projection){
        if(dev.anneal.client.metal.FaceSkip.enabled()){
            var target=((GameRenderer)(Object)this).mainRenderTarget();
            dev.anneal.client.metal.FaceSkip.captureProjection(projection,target.width,target.height);
        }
        return projection;
    }
    @ModifyArg(method="renderLevel",index=0,at=@At(value="INVOKE",target="Lcom/mojang/blaze3d/systems/RenderSystem;setProjectionMatrix(Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Lcom/mojang/blaze3d/ProjectionType;)V"))
    private com.mojang.renderpearl.api.buffers.GpuBufferSlice anneal$faceSkipProjectionSlice(com.mojang.renderpearl.api.buffers.GpuBufferSlice slice){
        dev.anneal.client.metal.FaceSkip.captureProjectionSlice(slice);return slice;
    }

    @Inject(method="extractCamera",at=@At("RETURN")) private void anneal$diagnosticFog(CallbackInfo ci){
        dev.anneal.client.bench.BenchmarkSceneControl.applyDiagnosticFog(((GameRenderer)(Object)this).gameRenderState().levelRenderState.cameraRenderState);
    }
    @Inject(method="extract",at=@At("HEAD")) private void anneal$extractBegin(CallbackInfo ci){StageProfiler.begin(StageProfiler.EXTRACT);}
    @Inject(method="extract",at=@At("RETURN")) private void anneal$extractEnd(CallbackInfo ci){StageProfiler.end(StageProfiler.EXTRACT);}
    @Inject(method="render",at=@At("HEAD")) private void anneal$recordDrawBegin(CallbackInfo ci){StageProfiler.begin(StageProfiler.DRAW);StageProfiler.gpuBegin();}
    @Inject(method="render",at=@At("RETURN")) private void anneal$recordDrawEnd(CallbackInfo ci){StageProfiler.gpuEnd();StageProfiler.end(StageProfiler.DRAW);}
}
