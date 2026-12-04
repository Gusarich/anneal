package dev.anneal.client.mixin;

import dev.anneal.client.flow.EndOfTick;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Runs Anneal's end-of-tick hooks after vanilla completes the tick on the render thread. */
@Mixin(Minecraft.class)
public abstract class EndOfTickMixin {
    @Inject(method = "tick", at = @At("RETURN"))
    private void anneal$endTick(CallbackInfo ci) {
        EndOfTick.run((Minecraft) (Object) this);
    }
}
