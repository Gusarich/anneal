package dev.anneal.client.mixin;

import dev.anneal.client.metal.PipelinePrewarm;
import java.util.stream.Stream;
import net.minecraft.client.renderer.ShaderManager;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * {@code prewarm_pipelines}: records the start of vanilla's 26.4.1 reload pipeline listing for reload timing diagnostics.
 */
@Mixin(RenderPipelines.class)
public abstract class RenderPipelinesMixin {
    @Inject(method = "dynamicPipelinesToPrecompile", at = @At("HEAD"))
    private static void anneal$listingStarted(ShaderManager.PipelineCompilationContext context, CallbackInfoReturnable<Stream<?>> cir) {
        PipelinePrewarm.listingStarted();
    }
}
