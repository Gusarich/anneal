package dev.anneal.client.mixin;

import dev.anneal.client.play.PlayStages;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Gameplay-recorder scopes inside level extraction: dirty-section region copies, entities, block entities, particles. */
@Mixin(LevelExtractor.class)
public abstract class PlayExtractMixin {
    @Shadow @Final private LevelRenderState levelRenderState;

    @Inject(method="extract(Lnet/minecraft/client/DeltaTracker;Lnet/minecraft/client/Camera;F)V",at=@At("HEAD"))
    private void anneal$levelBegin(CallbackInfo ci){PlayStages.begin(PlayStages.LEVEL_EXTRACT);}
    // Render-state lists are consumed during rendering; count them where extraction completes.
    @Inject(method="extract(Lnet/minecraft/client/DeltaTracker;Lnet/minecraft/client/Camera;F)V",at=@At("RETURN"))
    private void anneal$levelEnd(CallbackInfo ci){
        PlayStages.end(PlayStages.LEVEL_EXTRACT);
        dev.anneal.client.play.PlayRecorder.levelExtracted(levelRenderState.entityRenderStates.size(),levelRenderState.blockEntityRenderStates.size());
    }

    @Inject(method="extract(Lnet/minecraft/client/DeltaTracker;Lnet/minecraft/client/Camera;F)V",at=@At(value="INVOKE",target="Lnet/minecraft/client/renderer/chunk/RenderRegionCache;createRegion(Lnet/minecraft/client/multiplayer/ClientLevel;J)Lnet/minecraft/client/renderer/chunk/RenderSectionRegion;"))
    private void anneal$regionBegin(CallbackInfo ci){PlayStages.count(PlayStages.REGION_COPIES);PlayStages.begin(PlayStages.REGION_COPY);}
    @Inject(method="extract(Lnet/minecraft/client/DeltaTracker;Lnet/minecraft/client/Camera;F)V",at=@At(value="INVOKE",target="Lnet/minecraft/client/renderer/chunk/RenderRegionCache;createRegion(Lnet/minecraft/client/multiplayer/ClientLevel;J)Lnet/minecraft/client/renderer/chunk/RenderSectionRegion;",shift=At.Shift.AFTER))
    private void anneal$regionEnd(CallbackInfo ci){PlayStages.end(PlayStages.REGION_COPY);}

    @Inject(method="extract(Lnet/minecraft/client/DeltaTracker;Lnet/minecraft/client/Camera;F)V",at=@At(value="INVOKE",target="Lnet/minecraft/client/particle/ParticleEngine;extract(Lnet/minecraft/client/renderer/state/level/ParticlesRenderState;Lnet/minecraft/client/renderer/culling/Frustum;Lnet/minecraft/client/Camera;F)V"))
    private void anneal$particlesBegin(CallbackInfo ci){PlayStages.begin(PlayStages.PARTICLE_EXTRACT);}
    @Inject(method="extract(Lnet/minecraft/client/DeltaTracker;Lnet/minecraft/client/Camera;F)V",at=@At(value="INVOKE",target="Lnet/minecraft/client/particle/ParticleEngine;extract(Lnet/minecraft/client/renderer/state/level/ParticlesRenderState;Lnet/minecraft/client/renderer/culling/Frustum;Lnet/minecraft/client/Camera;F)V",shift=At.Shift.AFTER))
    private void anneal$particlesEnd(CallbackInfo ci){PlayStages.end(PlayStages.PARTICLE_EXTRACT);}

    @Inject(method="extractVisibleEntities",at=@At("HEAD"))
    private void anneal$entitiesBegin(CallbackInfo ci){PlayStages.begin(PlayStages.ENTITY_EXTRACT);}
    @Inject(method="extractVisibleEntities",at=@At("RETURN"))
    private void anneal$entitiesEnd(CallbackInfo ci){PlayStages.end(PlayStages.ENTITY_EXTRACT);}

    @Inject(method="extractVisibleBlockEntities",at=@At("HEAD"))
    private void anneal$blockEntitiesBegin(CallbackInfo ci){PlayStages.begin(PlayStages.BLOCK_ENTITY_EXTRACT);}
    @Inject(method="extractVisibleBlockEntities",at=@At("RETURN"))
    private void anneal$blockEntitiesEnd(CallbackInfo ci){PlayStages.end(PlayStages.BLOCK_ENTITY_EXTRACT);}
}
