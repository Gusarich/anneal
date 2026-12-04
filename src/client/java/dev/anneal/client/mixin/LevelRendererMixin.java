package dev.anneal.client.mixin;
import dev.anneal.client.bench.StageProfiler;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
@Mixin(LevelRenderer.class)
public class LevelRendererMixin {
    @Shadow @Final private it.unimi.dsi.fastutil.objects.ObjectArrayList<net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection> visibleSections;
    @Shadow private net.minecraft.client.renderer.chunk.SectionRenderDispatcher sectionRenderDispatcher;
    @Shadow @Final private net.minecraft.client.renderer.texture.TextureManager textureManager;
    @Shadow @Final private net.minecraft.client.renderer.state.OptionsRenderState optionsRenderState;
    @Shadow @Final private net.minecraft.client.renderer.state.level.LevelRenderState levelRenderState;
    @Unique private ChunkSectionsToRender anneal$preparedChunks;
    @Unique private static final boolean anneal$nativeOwnedTerrain=dev.anneal.client.metal.TerrainEngine.requested();
    @Unique private final dev.anneal.client.metal.FastTerrainPreparer anneal$terrain=new dev.anneal.client.metal.FastTerrainPreparer();
    @Inject(method="prepareChunkRendersIndirect",at=@At("HEAD"),cancellable=true)
    private void anneal$prepareFast(org.joml.Matrix4fc view,boolean ordered,CallbackInfoReturnable<ChunkSectionsToRender> ci){
        if(dev.anneal.BuildProfile.DEVELOPMENT)StageProfiler.begin(StageProfiler.PREPARE);
        if(dev.anneal.BuildProfile.DEVELOPMENT)StageProfiler.visibleSections=visibleSections.size();
        if(levelRenderState.renderWireframeTerrain&&dev.anneal.client.metal.TerrainEngine.active())
            dev.anneal.client.metal.TerrainEngine.incompatible("Wireframe terrain needs Minecraft's original terrain path.");
        dev.anneal.client.metal.NativeTerrainUpdates.flush(sectionRenderDispatcher,net.minecraft.util.Util.toMillis(optionsRenderState.chunkSectionFadeInTime));
        if(anneal$nativeOwnedTerrain&&dev.anneal.client.metal.TerrainEngine.active()){
            dev.anneal.client.metal.TerrainEngine.prepareFallback((LevelRenderer)(Object)this,view,ordered);
            try{
                anneal$preparedChunks=anneal$terrain.prepareNativeOwned(visibleSections,sectionRenderDispatcher,textureManager,
                        view,ordered,net.minecraft.util.Util.toMillis(optionsRenderState.chunkSectionFadeInTime));
                ci.setReturnValue(anneal$preparedChunks);
                if(dev.anneal.BuildProfile.DEVELOPMENT)StageProfiler.end(StageProfiler.PREPARE);
                return;
            }catch(RuntimeException failure){dev.anneal.client.metal.TerrainEngine.fail(failure);}
        }
        if(!dev.anneal.client.metal.TerrainEngine.requested()&&dev.anneal.client.metal.MetalMetrics.useFastTerrain()){
            var camera=levelRenderState.cameraRenderState;
            dev.anneal.client.metal.OcclusionCulling.camera(camera.pos.x,camera.pos.y,camera.pos.z);
            var faces=dev.anneal.client.metal.FaceSkip.active()?dev.anneal.client.metal.FaceSkip.frame(camera.projectionMatrix,view,
                camera.pos.x,camera.pos.y,camera.pos.z,levelRenderState.renderWireframeTerrain):null;
            anneal$preparedChunks=anneal$terrain.prepare(visibleSections,sectionRenderDispatcher,textureManager,view,ordered,net.minecraft.util.Util.toMillis(optionsRenderState.chunkSectionFadeInTime),faces);
            if(anneal$preparedChunks!=null){
                ci.setReturnValue(anneal$preparedChunks);
                if(dev.anneal.BuildProfile.DEVELOPMENT)StageProfiler.end(StageProfiler.PREPARE);
            }
        }
    }
    @Inject(method={"prepareChunkRenders","prepareChunkRendersIndirect"},at=@At("RETURN")) private void anneal$prepareEnd(CallbackInfoReturnable<ChunkSectionsToRender> ci){
        anneal$preparedChunks=ci.getReturnValue();if(dev.anneal.BuildProfile.DEVELOPMENT)StageProfiler.end(StageProfiler.PREPARE);
    }
    @Inject(method="prepareTranslucents",at=@At("RETURN")) private void anneal$generateCommands(CallbackInfo ci){
        // Occlusion first: it may zero hidden draws' instance counts, which GPU ICB generation then reads.
        if(dev.anneal.BuildProfile.DEVELOPMENT)StageProfiler.begin(StageProfiler.PREPARE);
        try {if(!anneal$nativeOwnedTerrain)dev.anneal.client.metal.OcclusionCulling.run(anneal$preparedChunks);}
        finally {if(dev.anneal.BuildProfile.DEVELOPMENT)StageProfiler.end(StageProfiler.PREPARE);}
        if(!anneal$nativeOwnedTerrain&&dev.anneal.client.metal.MetalMetrics.gpuIndexedIcbPath()){   // every frame, also while the runtime switch has ICBs off
            if(dev.anneal.BuildProfile.DEVELOPMENT)StageProfiler.begin(StageProfiler.PREPARE);
            try {dev.anneal.client.metal.GpuTerrainCommands.prepare(anneal$preparedChunks);}
            finally {if(dev.anneal.BuildProfile.DEVELOPMENT)StageProfiler.end(StageProfiler.PREPARE);}
        }
        anneal$preparedChunks=null;
    }

}
