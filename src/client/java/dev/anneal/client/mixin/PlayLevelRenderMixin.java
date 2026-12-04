package dev.anneal.client.mixin;

import dev.anneal.client.play.PlayStages;
import net.minecraft.client.renderer.LevelRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Gameplay-recorder scopes inside LevelRenderer.render: feature submission, frame graph, synchronous compiles, occlusion. */
@Mixin(LevelRenderer.class)
public abstract class PlayLevelRenderMixin {
    @Inject(method="render",at=@At("HEAD"))
    private void anneal$levelRenderBegin(CallbackInfo ci){PlayStages.begin(PlayStages.LEVEL_RENDER);}
    @Inject(method="render",at=@At("RETURN"))
    private void anneal$levelRenderEnd(CallbackInfo ci){PlayStages.end(PlayStages.LEVEL_RENDER);}

    @Inject(method="render",at=@At(value="INVOKE",target="Lnet/minecraft/client/renderer/LevelRenderer;submitFeatures(Lnet/minecraft/client/renderer/state/level/LevelRenderState;Lnet/minecraft/client/renderer/SubmitNodeCollector;Z)V"))
    private void anneal$submitFeaturesBegin(CallbackInfo ci){PlayStages.begin(PlayStages.SUBMIT_FEATURES);}
    @Inject(method="render",at=@At(value="INVOKE",target="Lnet/minecraft/client/renderer/LevelRenderer;submitFeatures(Lnet/minecraft/client/renderer/state/level/LevelRenderState;Lnet/minecraft/client/renderer/SubmitNodeCollector;Z)V",shift=At.Shift.AFTER))
    private void anneal$submitFeaturesEnd(CallbackInfo ci){PlayStages.end(PlayStages.SUBMIT_FEATURES);}

    @Inject(method="render",at=@At(value="INVOKE",target="Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher;prepareFrame(Lnet/minecraft/client/renderer/SubmitNodeStorage;)Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;"))
    private void anneal$prepareFeaturesBegin(CallbackInfo ci){PlayStages.begin(PlayStages.PREPARE_FEATURES);}
    @Inject(method="render",at=@At(value="INVOKE",target="Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher;prepareFrame(Lnet/minecraft/client/renderer/SubmitNodeStorage;)Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;",shift=At.Shift.AFTER))
    private void anneal$prepareFeaturesEnd(CallbackInfo ci){PlayStages.end(PlayStages.PREPARE_FEATURES);}

    @Inject(method="render",at=@At(value="INVOKE",target="Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder;execute(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder$Inspector;)V"))
    private void anneal$frameGraphBegin(CallbackInfo ci){PlayStages.begin(PlayStages.FRAME_GRAPH);}
    @Inject(method="render",at=@At(value="INVOKE",target="Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder;execute(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder$Inspector;)V",shift=At.Shift.AFTER))
    private void anneal$frameGraphEnd(CallbackInfo ci){PlayStages.end(PlayStages.FRAME_GRAPH);}

    @Inject(method="render",at=@At(value="INVOKE",target="Lnet/minecraft/client/renderer/SectionOcclusionGraph;update(Lnet/minecraft/client/renderer/state/level/CameraRenderState;ILnet/minecraft/client/renderer/state/level/ChunkLoadingRenderState;)V"))
    private void anneal$occlusionBegin(CallbackInfo ci){PlayStages.begin(PlayStages.OCCLUSION);}
    @Inject(method="render",at=@At(value="INVOKE",target="Lnet/minecraft/client/renderer/SectionOcclusionGraph;update(Lnet/minecraft/client/renderer/state/level/CameraRenderState;ILnet/minecraft/client/renderer/state/level/ChunkLoadingRenderState;)V",shift=At.Shift.AFTER))
    private void anneal$occlusionEnd(CallbackInfo ci){PlayStages.end(PlayStages.OCCLUSION);}

    @Inject(method="compileSections",at=@At(value="INVOKE",target="Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection;compileSync(Lnet/minecraft/client/renderer/chunk/RenderSectionRegion;)V"))
    private void anneal$syncCompileBegin(CallbackInfo ci){PlayStages.count(PlayStages.SYNC_COMPILES);PlayStages.begin(PlayStages.SYNC_COMPILE);}
    @Inject(method="compileSections",at=@At(value="INVOKE",target="Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection;compileSync(Lnet/minecraft/client/renderer/chunk/RenderSectionRegion;)V",shift=At.Shift.AFTER))
    private void anneal$syncCompileEnd(CallbackInfo ci){PlayStages.end(PlayStages.SYNC_COMPILE);}

    @Inject(method="compileSections",at=@At(value="INVOKE",target="Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection;compileAsync(Lnet/minecraft/client/renderer/chunk/RenderSectionRegion;)V"))
    private void anneal$asyncCompile(CallbackInfo ci){PlayStages.count(PlayStages.ASYNC_COMPILES);}
}
