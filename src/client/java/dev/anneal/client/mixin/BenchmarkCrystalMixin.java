package dev.anneal.client.mixin;

import dev.anneal.client.bench.BenchmarkSceneControl;
import net.minecraft.client.renderer.entity.EndCrystalRenderer;
import net.minecraft.client.renderer.entity.state.EndCrystalRenderState;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(EndCrystalRenderer.class)
public abstract class BenchmarkCrystalMixin {
    @Inject(method="extractRenderState(Lnet/minecraft/world/entity/boss/enderdragon/EndCrystal;Lnet/minecraft/client/renderer/entity/state/EndCrystalRenderState;F)V",at=@At("RETURN"))
    private void anneal$fixedAge(EndCrystal entity,EndCrystalRenderState state,float partialTicks,CallbackInfo ci){BenchmarkSceneControl.pinCrystal(state);}
}
