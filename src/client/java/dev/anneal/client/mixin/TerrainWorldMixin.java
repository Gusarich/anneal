package dev.anneal.client.mixin;

import dev.anneal.client.metal.NativeTerrainUpdates;
import net.minecraft.client.renderer.extract.LevelExtractor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Retire outgoing world resources; vanilla defers dispatcher disposal. */
@Mixin(LevelExtractor.class)
public abstract class TerrainWorldMixin {
    @Inject(method="setLevel",at=@At("HEAD"))
    private void anneal$worldChanged(net.minecraft.client.multiplayer.ClientLevel level,CallbackInfo ci){
        dev.anneal.client.flow.LightThread.worldChanged(level);
        NativeTerrainUpdates.invalidate();
    }
}
