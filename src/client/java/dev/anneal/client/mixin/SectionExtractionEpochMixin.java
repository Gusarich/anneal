package dev.anneal.client.mixin;

import dev.anneal.client.flow.FrameEpoch;
import net.minecraft.client.renderer.extract.LevelExtractor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Gives neighbour-readiness caches a new lifetime for each level extraction. */
@Mixin(LevelExtractor.class)
public abstract class SectionExtractionEpochMixin {
    @Inject(method = "extract", at = @At("HEAD"))
    private void anneal$begin(CallbackInfo ci) {
        FrameEpoch.extractions++;
    }
}
