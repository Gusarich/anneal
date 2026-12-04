package dev.anneal.client.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.anneal.client.flow.LightSources;
import dev.anneal.client.flow.LightThread;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Light-thread section notices are applied on the render thread (LightThread.drainNotices). */
@Mixin(ClientChunkCache.class)
public abstract class ClientChunkCacheLightMixin {
    @Inject(method = "onLightUpdate", at = @At("HEAD"), cancellable = true)
    private void anneal$notice(LightLayer layer, SectionPos pos, CallbackInfo ci) {
        if (LightThread.deferNotice((ClientChunkCache) (Object) this, layer, pos)) ci.cancel();
    }

    /**
     * A server re-sending a loaded chunk rewrites its palettes in place. The light thread may still be scanning or
     * propagating through that chunk, so it drains first (ordinal 1 is the in-place branch; ordinal 0 builds a new chunk).
     */
    @WrapOperation(method = "replaceWithPacketData", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/chunk/LevelChunk;replaceWithPacketData(IILnet/minecraft/network/protocol/game/ClientboundLevelChunkPacketData;)V",
        ordinal = 1))
    private void anneal$drainBeforeInPlace(LevelChunk chunk, int x, int z, ClientboundLevelChunkPacketData data, Operation<Void> original) {
        LightSources.recordInPlaceResend();
        LightThread.flushIfActive();
        original.call(chunk, x, z, data);
    }
}
