package dev.anneal.client.mixin;

import dev.anneal.client.bench.BenchmarkSceneControl;
import net.minecraft.client.renderer.blockentity.EnchantTableRenderer;
import net.minecraft.client.renderer.blockentity.state.EnchantTableRenderState;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.world.level.block.entity.EnchantingTableBlockEntity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(EnchantTableRenderer.class)
public abstract class BenchmarkBookMixin {
    @Inject(method="extractRenderState(Lnet/minecraft/world/level/block/entity/EnchantingTableBlockEntity;Lnet/minecraft/client/renderer/blockentity/state/EnchantTableRenderState;FLnet/minecraft/world/phys/Vec3;Lnet/minecraft/client/renderer/feature/ModelFeatureRenderer$CrumblingOverlay;)V",at=@At("RETURN"))
    private void anneal$bookInputs(EnchantingTableBlockEntity entity,EnchantTableRenderState state,
            float partialTicks,Vec3 camera,ModelFeatureRenderer.CrumblingOverlay overlay,CallbackInfo ci){
        BenchmarkSceneControl.observeBook(entity.getBlockPos().asLong(),state);
    }
}
