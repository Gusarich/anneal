package dev.anneal.client.mixin;

import dev.anneal.client.bench.StageProfiler;
import net.minecraft.client.FramerateLimiter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(FramerateLimiter.class)
public class FramerateLimiterMixin {
    @Inject(method="limitDisplayFPS",at=@At("HEAD"),cancellable=true)
    private static void anneal$begin(int rate,CallbackInfo ci){
        StageProfiler.begin(StageProfiler.LIMITER);
        if(dev.anneal.client.bench.CommonOffscreenSurface.enabled()){
            StageProfiler.end(StageProfiler.LIMITER);ci.cancel();return;
        }
    }
    @Inject(method="limitDisplayFPS",at=@At("RETURN"))
    private static void anneal$end(int rate,CallbackInfo ci){StageProfiler.end(StageProfiler.LIMITER);}
}
