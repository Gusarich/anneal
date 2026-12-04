package dev.anneal.client.mixin;

import dev.anneal.client.bench.CameraScenario;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Camera.class)
public class CameraScenarioMixin {
    @Inject(method="extractRenderState",at=@At("RETURN"))
    private void anneal$scenario(CameraRenderState state,DeltaTracker delta,CallbackInfo ci){CameraScenario.apply(state);}
}
