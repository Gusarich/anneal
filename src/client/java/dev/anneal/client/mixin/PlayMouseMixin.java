package dev.anneal.client.mixin;

import dev.anneal.client.play.PlayStages;
import net.minecraft.client.MouseHandler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Gameplay-recorder counters for mouse motion: events and travel per frame. With a 1000 Hz mouse at
 * 240 Hz each frame accumulates 4 or 5 reports, so mouse-look steps vary even at a steady hand speed.
 */
@Mixin(MouseHandler.class)
public abstract class PlayMouseMixin {
    @Inject(method = "onMove(JDDDD)V", at = @At("HEAD"))
    private void anneal$countMotion(long handle, double xpos, double ypos, double xrel, double yrel, CallbackInfo ci) {
        PlayStages.count(PlayStages.MOUSE_EVENTS);
        PlayStages.add(PlayStages.MOUSE_TRAVEL, (int) Math.min(Integer.MAX_VALUE / 4, Math.round((Math.abs(xrel) + Math.abs(yrel)) * 16)));
    }
}
