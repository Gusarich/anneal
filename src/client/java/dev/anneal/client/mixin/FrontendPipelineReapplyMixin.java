package dev.anneal.client.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.frontend.FrontendRenderPass;
import com.mojang.renderpearl.frontend.FrontendRenderPipeline;
import dev.anneal.client.metal.EncodeFilter;
import java.util.HashMap;
import java.util.function.BiConsumer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * {@code encode_filter}: {@code FrontendRenderPass.setPipeline} re-sends every stored uniform after binding a pipeline,
 * even when the pass already has that pipeline bound. For the same pipeline every declared uniform already holds its
 * stored value in the backend (the previous {@code setPipeline} sent the map, and each later {@code setUniform} forwarded
 * at once), so the re-apply is skipped. Only on Anneal's Metal backend; {@code boundPipeline}, the backend's
 * {@code setPipeline} and {@code constantsPushed = false} are untouched. One pass object per render pass.
 */
@Mixin(FrontendRenderPass.class)
public abstract class FrontendPipelineReapplyMixin {
    @Shadow private FrontendRenderPipeline boundPipeline;
    @Shadow @Final private RenderPassBackend backend;
    @Unique private FrontendRenderPipeline anneal$previous;

    @Inject(method = "setPipeline", at = @At("HEAD"))
    private void anneal$rememberPipeline(CompiledRenderPipeline pipeline, CallbackInfo ci) {
        anneal$previous = boundPipeline;
    }

    @WrapOperation(method = "setPipeline", at = @At(value = "INVOKE",
        target = "Ljava/util/HashMap;forEach(Ljava/util/function/BiConsumer;)V"))
    private void anneal$skipSameReapply(HashMap<String, Object> uniforms, BiConsumer<String, Object> apply, Operation<Void> original) {
        if (EncodeFilter.skipReapply(backend, anneal$previous, boundPipeline)) return;
        original.call(uniforms, apply);
    }
}
