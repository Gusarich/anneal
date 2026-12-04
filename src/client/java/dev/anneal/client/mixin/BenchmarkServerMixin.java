package dev.anneal.client.mixin;

import dev.anneal.client.bench.BenchmarkSceneControl;
import net.minecraft.server.MinecraftServer;
import java.util.function.BooleanSupplier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MinecraftServer.class)
public abstract class BenchmarkServerMixin {
    @Inject(method="tickServer(Ljava/util/function/BooleanSupplier;)V",at=@At("HEAD"))
    private void anneal$initialFreeze(BooleanSupplier haveTime,CallbackInfo ci){
        BenchmarkSceneControl.beforeServerTick((MinecraftServer)(Object)this);
    }
}
