package dev.anneal.client.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.anneal.client.flow.LightSourceRevision;
import dev.anneal.client.flow.LightThread;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.lighting.LightEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** The client worker must not observe a palette while its packet is replacing it. */
@Mixin(LightEngine.class)
public abstract class LightEnginePaletteMixin {
    @WrapOperation(method="getState",at=@At(value="INVOKE",
        target="Lnet/minecraft/world/level/chunk/LightChunk;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private BlockState anneal$stablePalette(LightChunk chunk,BlockPos pos,Operation<BlockState> original){
        if(!LightThread.isWorkerThread()||!(chunk instanceof LightSourceRevision.Tracked tracked))
            return original.call(chunk,pos);
        return tracked.anneal$sourceRevision().readStable(()->original.call(chunk,pos));
    }
}
