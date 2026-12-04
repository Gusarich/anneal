package dev.anneal.client.mixin;

import dev.anneal.client.play.VerifyPins;
import net.minecraft.client.renderer.LightmapRenderStateExtractor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LightmapRenderStateExtractor.class)
public abstract class VerifyLightMixin {
    @Shadow private float blockLightFlicker;
    @Inject(method="tick()V",at=@At("RETURN"))
    private void anneal$fixedFlicker(CallbackInfo ci){
        // Retain the vanilla tick cadence, random calls and lightmap update cadence.
        if(VerifyPins.fixedLightFlicker())blockLightFlicker=0;
    }
}
