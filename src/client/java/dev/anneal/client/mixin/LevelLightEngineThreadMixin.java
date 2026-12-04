package dev.anneal.client.mixin;

import dev.anneal.client.flow.LightThread;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.LevelLightEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Client light-engine calls made on the render thread are queued, in order, for {@link LightThread}.
 * The server's {@code ThreadedLevelLightEngine} and every call made on another thread run as vanilla.
 */
@Mixin(LevelLightEngine.class)
public abstract class LevelLightEngineThreadMixin {
    private LevelLightEngine anneal$self() { return (LevelLightEngine) (Object) this; }

    @Inject(method = "checkBlock", at = @At("HEAD"), cancellable = true)
    private void anneal$checkBlock(BlockPos pos, CallbackInfo ci) {
        BlockPos fixed = pos.immutable();   // callers may pass a mutable position
        if (LightThread.defer(anneal$self(), engine -> engine.checkBlock(fixed))) ci.cancel();
    }

    @Inject(method = "updateSectionStatus", at = @At("HEAD"), cancellable = true)
    private void anneal$sectionStatus(SectionPos pos, boolean empty, CallbackInfo ci) {
        if (LightThread.defer(anneal$self(), engine -> engine.updateSectionStatus(pos, empty))) ci.cancel();
    }

    @Inject(method = "setLightEnabled", at = @At("HEAD"), cancellable = true)
    private void anneal$lightEnabled(ChunkPos pos, boolean enable, CallbackInfo ci) {
        long column = SectionPos.getZeroNode(pos.x(), pos.z());   // vanilla's column key (LightEngine.setLightEnabled)
        if (LightThread.deferEnable(anneal$self(), column, enable, engine -> engine.setLightEnabled(pos, enable))) ci.cancel();
    }

    @Inject(method = "propagateLightSources", at = @At("HEAD"), cancellable = true)
    private void anneal$sources(ChunkPos pos, CallbackInfo ci) {
        if (LightThread.defer(anneal$self(), engine -> engine.propagateLightSources(pos))) ci.cancel();
    }

    @Inject(method = "queueSectionData", at = @At("HEAD"), cancellable = true)
    private void anneal$sectionData(LightLayer layer, SectionPos pos, DataLayer data, CallbackInfo ci) {
        if (LightThread.defer(anneal$self(), engine -> engine.queueSectionData(layer, pos, data))) ci.cancel();
    }

    @Inject(method = "retainData", at = @At("HEAD"), cancellable = true)
    private void anneal$retain(ChunkPos pos, boolean retain, CallbackInfo ci) {
        if (LightThread.defer(anneal$self(), engine -> engine.retainData(pos, retain))) ci.cancel();
    }

    @Inject(method = "runLightUpdates", at = @At("HEAD"), cancellable = true)
    private void anneal$run(CallbackInfoReturnable<Integer> cir) {
        if (LightThread.requestRun(anneal$self())) cir.setReturnValue(0);
    }

    @Inject(method = "lightOnInColumn", at = @At("HEAD"), cancellable = true)
    private void anneal$lightOn(long sectionZeroNode, CallbackInfoReturnable<Boolean> cir) {
        Boolean mirrored = LightThread.lightOnInColumn(anneal$self(), sectionZeroNode);
        if (mirrored != null) cir.setReturnValue(mirrored);
    }
}
