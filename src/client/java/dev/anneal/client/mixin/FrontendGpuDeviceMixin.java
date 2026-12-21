package dev.anneal.client.mixin;

import com.mojang.blaze3d.pipeline.PipelineBuilder;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import dev.anneal.client.metal.PipelinePrewarm;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * {@code prewarm_pipelines}: isolates any extra prewarmed pipeline compiles handed to {@link PipelineBuilder}
 * during a reload so an optional compile failure cannot fail the reload.
 */
@Mixin(PipelineBuilder.class)
public abstract class FrontendGpuDeviceMixin {
    @Inject(method = "compilePipeline(Lcom/mojang/blaze3d/pipeline/RenderPipeline;Lcom/mojang/renderpearl/api/pipeline/RenderPassLayout$Subpass;Lcom/mojang/blaze3d/pipeline/ShaderSource;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;",
        at = @At("RETURN"), cancellable = true)
    private void anneal$isolatePrewarm(RenderPipeline pipeline, RenderPassLayout.Subpass subpass, ShaderSource shaderSource,
                                       Executor executor, CallbackInfoReturnable<CompletableFuture<CompiledRenderPipeline.Pending>> cir) {
        cir.setReturnValue(PipelinePrewarm.isolate(pipeline, cir.getReturnValue()));
    }
}
