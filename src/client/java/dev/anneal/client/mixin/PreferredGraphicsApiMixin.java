package dev.anneal.client.mixin;

import com.mojang.renderpearl.api.device.GpuBackend;
import dev.anneal.client.metal.MetalBackend;
import net.minecraft.client.PreferredGraphicsApi;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(PreferredGraphicsApi.class)
public class PreferredGraphicsApiMixin {
    @Inject(method="getBackendsToTry",at=@At("HEAD"),cancellable=true)
    private void anneal$selectMetal(CallbackInfoReturnable<GpuBackend[]> cir) {
        if(dev.anneal.BuildProfile.DEVELOPMENT&&!dev.anneal.client.development.DevelopmentBackend.useMetal(
                net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir()))return;
        cir.setReturnValue(new GpuBackend[]{new MetalBackend()});
    }
}
