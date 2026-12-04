package dev.anneal.client.mixin;

import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
public abstract class MinecraftMixin {
    @Inject(method = "renderFrame(Z)V", at = @At("HEAD"))
    private void anneal$frameStart(boolean renderLevel, CallbackInfo ci) {
        long now = System.nanoTime();
        dev.anneal.client.FrameStatsOverlay.frameStart(now);
        dev.anneal.client.metal.MetalPresent.applyPending();
    }

}
