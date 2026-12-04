package dev.anneal.client.mixin;

import dev.anneal.client.flow.LightThread;
import dev.anneal.client.play.PlayStages;
import net.minecraft.client.multiplayer.ClientLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Publishes completed lighting changes before the client updates its light state. */
@Mixin(ClientLevel.class)
public abstract class ClientLightUpdateMixin {
    @Inject(method = "update", at = @At("HEAD"))
    private void anneal$lightBegin(CallbackInfo ci) {
        if (dev.anneal.BuildProfile.DEVELOPMENT) PlayStages.begin(PlayStages.LIGHT_UPDATE);
        LightThread.drainNotices();
    }

    @Inject(method = "update", at = @At("RETURN"))
    private void anneal$lightEnd(CallbackInfo ci) {
        if (dev.anneal.BuildProfile.DEVELOPMENT) PlayStages.end(PlayStages.LIGHT_UPDATE);
    }
}
