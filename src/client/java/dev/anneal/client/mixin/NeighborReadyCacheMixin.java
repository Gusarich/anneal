package dev.anneal.client.mixin;

import dev.anneal.client.flow.NeighborReady;
import net.minecraft.client.SectionUpdateTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * {@code hasAllNeighbors} depends only on the section's column (8 neighbouring chunks loaded and lit), yet
 * vanilla asks it for every dirty visible section of every frame (8 chunk lookups plus 8 light checks
 * each). The answer is cached per column for one extraction (LevelExtractor.extract resets it). Chunk
 * loads and light changes reach the render thread between extractions, so one frame's answers are the
 * ones vanilla computes. Render thread only. The memo lives in {@link NeighborReady}.
 */
@Mixin(SectionUpdateTracker.class)
public abstract class NeighborReadyCacheMixin {
    @Inject(method = "hasAllNeighbors", at = @At("HEAD"), cancellable = true)
    private void anneal$cached(ClientLevel level, long sectionNode, CallbackInfoReturnable<Boolean> cir) {
        int known = NeighborReady.lookup(sectionNode);
        if (known >= 0) cir.setReturnValue(known == 1);
    }

    @Inject(method = "hasAllNeighbors", at = @At("RETURN"))
    private void anneal$store(ClientLevel level, long sectionNode, CallbackInfoReturnable<Boolean> cir) {
        NeighborReady.store(sectionNode, cir.getReturnValueZ());
    }
}
