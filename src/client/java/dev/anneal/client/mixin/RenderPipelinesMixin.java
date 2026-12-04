package dev.anneal.client.mixin;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import dev.anneal.client.metal.PipelinePrewarm;
import java.util.List;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.oit.OitPipelineSet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * {@code prewarm_pipelines}: sees every registration before the location maps can overwrite an earlier pipeline that
 * shares its location, and hands the reload the ones vanilla's precompile skips (see {@link PipelinePrewarm}).
 */
@Mixin(RenderPipelines.class)
public abstract class RenderPipelinesMixin {
    @Inject(method = "register(Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;)Lcom/mojang/renderpearl/api/pipeline/RenderPipeline;", at = @At("HEAD"))
    private static void anneal$collect(RenderPipeline pipeline, CallbackInfoReturnable<RenderPipeline> cir) {
        PipelinePrewarm.collect(pipeline);
    }

    @Inject(method = "register(Lnet/minecraft/client/renderer/oit/OitPipelineSet;)Lnet/minecraft/client/renderer/oit/OitPipelineSet;", at = @At("HEAD"))
    private static void anneal$collectSet(OitPipelineSet set, CallbackInfoReturnable<OitPipelineSet> cir) {
        PipelinePrewarm.collect(set);
    }

    @Inject(method = "registerOptional", at = @At("HEAD"))
    private static void anneal$collectOptional(RenderPipeline pipeline, CallbackInfoReturnable<RenderPipeline> cir) {
        PipelinePrewarm.collect(pipeline);
    }

    /** Only the reload asks for the optional list. The skipped pipelines are optional there: a failed compile only warns. */
    @Inject(method = "optionalPipelines", at = @At("RETURN"), cancellable = true)
    private static void anneal$addSkipped(CallbackInfoReturnable<List<RenderPipeline>> cir) {
        cir.setReturnValue(PipelinePrewarm.withSkipped(cir.getReturnValue(), RenderPipelines.requiredPipelines()));
    }
}
