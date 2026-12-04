package dev.anneal.client.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.anneal.client.metal.PipelinePrewarm;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.renderer.ShaderManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * {@code prewarm_pipelines}: the reload's life cycle (the window in which the handed compiles are wrapped, then the new
 * pipeline cache going live with its post chains empty again) and the post chains the prewarm loads on purpose.
 */
@Mixin(ShaderManager.class)
public abstract class ShaderManagerMixin {
    @Inject(method="reload(Lnet/minecraft/server/packs/resources/PreparableReloadListener$SharedState;Ljava/util/concurrent/Executor;Lnet/minecraft/server/packs/resources/PreparableReloadListener$PreparationBarrier;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;",at=@At("HEAD"))
    private void anneal$terrainCompatibility(net.minecraft.server.packs.resources.PreparableReloadListener.SharedState state,
            java.util.concurrent.Executor worker,net.minecraft.server.packs.resources.PreparableReloadListener.PreparationBarrier barrier,
            java.util.concurrent.Executor apply,CallbackInfoReturnable<CompletableFuture<Void>> cir){
        dev.anneal.client.metal.TerrainCompatibility.inspect(state.resourceManager());
        dev.anneal.client.metal.NoopVignette.inspect(state.resourceManager());
    }

    /** However the reload's future ends: a reload that fails before {@code apply} never reaches it. */
    @Inject(method = "reload(Lnet/minecraft/server/packs/resources/PreparableReloadListener$SharedState;Ljava/util/concurrent/Executor;Lnet/minecraft/server/packs/resources/PreparableReloadListener$PreparationBarrier;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;", at = @At("RETURN"))
    private void anneal$reloadEnds(CallbackInfoReturnable<CompletableFuture<Void>> cir) {
        PipelinePrewarm.watchReload(cir.getReturnValue());
    }

    /** Every compile of the reload has finished here, and apply may still throw (a required program failed). */
    @Inject(method = "apply(Lcom/mojang/renderpearl/api/device/GpuDevice;Lnet/minecraft/client/renderer/ShaderManager$PendingResults;)V", at = @At("HEAD"))
    private void anneal$applying(CallbackInfo ci) {
        PipelinePrewarm.applying();
    }

    @Inject(method = "apply(Lcom/mojang/renderpearl/api/device/GpuDevice;Lnet/minecraft/client/renderer/ShaderManager$PendingResults;)V", at = @At("RETURN"))
    private void anneal$applied(CallbackInfo ci) {
        dev.anneal.client.metal.NoopVignette.applied();
        PipelinePrewarm.applied();
    }

    /**
     * Vanilla's failed post-chain load caches {@code Optional.empty()} for the id. A failure while the prewarm loads the
     * chain is not vanilla's yet: nothing is cached, so the first real use loads (and fails) like vanilla.
     */
    @WrapOperation(method = "getPostChain", at = @At(value = "INVOKE", target = "Ljava/util/Map;put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;"))
    private Object anneal$keepPrewarmFailureUncached(Map<Object, Object> chains, Object id, Object empty, Operation<Object> original) {
        return PipelinePrewarm.stepping() ? null : original.call(chains, id, empty);
    }

    /**
     * Vanilla then asks Minecraft to recover: deselect every resource pack and save the options, or disconnect to the title
     * screen when a pack cannot be cleared. Vanilla does that at the first blurred screen or glowing entity; the prewarm
     * must not do it earlier.
     */
    @WrapOperation(method = "getPostChain", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/ShaderManager;tryTriggerRecovery(Ljava/lang/Exception;)V"))
    private void anneal$noRecoveryForPrewarm(ShaderManager manager, Exception failure, Operation<Void> original) {
        if (!PipelinePrewarm.stepping()) original.call(manager, failure);
    }
}
