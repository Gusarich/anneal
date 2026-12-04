package dev.anneal.client.mixin;

import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.ShaderSource;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
import dev.anneal.client.metal.PipelinePrewarm;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * {@code prewarm_pipelines}: the pipelines handed to the reload must not be able to fail it through their compile future.
 * A compile that throws would fail the whole reload for a pipeline vanilla only compiles at first use, so for those alone
 * it becomes "not compiled". The second stage, {@code Pending.finishCompile} on the reload executor, is not covered.
 */
@Mixin(FrontendGpuDevice.class)
public abstract class FrontendGpuDeviceMixin {
    @Inject(method = "compilePipeline", at = @At("RETURN"), cancellable = true)
    private void anneal$isolatePrewarm(RenderPipeline pipeline, ShaderSource shaderSource, Executor executor,
                                       CallbackInfoReturnable<CompletableFuture<CompiledRenderPipeline.Pending>> cir) {
        cir.setReturnValue(PipelinePrewarm.isolate(pipeline, cir.getReturnValue()));
    }
}
