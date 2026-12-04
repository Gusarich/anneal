package dev.anneal.client.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.anneal.client.flow.LightSources;
import dev.anneal.client.flow.LightSourceRevision;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.lighting.ChunkSkyLightSources;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Client chunks' sky-light sources filled on the light thread ({@link LightSources}); server chunks run as vanilla. */
@Mixin(LevelChunk.class)
public abstract class LevelChunkLightSourcesMixin implements LightSourceRevision.Tracked {
    @Unique private volatile LightSourceRevision anneal$sourceRevision;

    @Override
    public LightSourceRevision anneal$sourceRevision() {
        LightSourceRevision revision = anneal$sourceRevision;
        if (revision != null) return revision;
        synchronized (this) {
            if (anneal$sourceRevision == null) anneal$sourceRevision = new LightSourceRevision();
            return anneal$sourceRevision;
        }
    }

    @WrapMethod(method = "setBlockState(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;I)Lnet/minecraft/world/level/block/state/BlockState;")
    private BlockState anneal$sourceEdit(BlockPos pos, BlockState state, int flags, Operation<BlockState> original) {
        if (!((LevelChunk) (Object) this).getLevel().isClientSide()) return original.call(pos, state, flags);
        var revision = anneal$sourceRevision();
        revision.begin();
        try { return original.call(pos, state, flags); }
        finally { revision.end(); }
    }

    @WrapMethod(method = "replaceWithPacketData(IILnet/minecraft/network/protocol/game/ClientboundLevelChunkPacketData;)V")
    private void anneal$sourcePacket(int x, int z, ClientboundLevelChunkPacketData data, Operation<Void> original) {
        if (!((LevelChunk) (Object) this).getLevel().isClientSide()) { original.call(x, z, data); return; }
        var revision = anneal$sourceRevision();
        revision.begin();
        try { original.call(x, z, data); }
        finally { revision.end(); }
    }

    @Redirect(method = "replaceWithPacketData",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/LevelChunk;initializeLightSources()V"))
    private void anneal$fillSources(LevelChunk self) {
        if (!LightSources.deferFill(self)) self.initializeLightSources();
    }

    @Redirect(method = "setBlockState",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/lighting/ChunkSkyLightSources;update(Lnet/minecraft/world/level/BlockGetter;III)Z"))
    private boolean anneal$updateSources(ChunkSkyLightSources sources, BlockGetter level, int x, int y, int z) {
        if (LightSources.deferUpdate((LevelChunk) (Object) this, sources, x, y, z)) return false;
        return sources.update(level, x, y, z);
    }
}
