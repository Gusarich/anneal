package dev.anneal.client.mixin;

import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.client.renderer.chunk.TranslucencyPointOfView;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.SectionMesh;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Final;
import java.util.Map;

@Mixin(CompiledSectionMesh.class)
public class CompiledMeshMixin implements dev.anneal.client.metal.FaceSkip.Owner,
        dev.anneal.client.metal.TerrainDrawCache.Owner {
    @Unique private dev.anneal.client.metal.TerrainDrawCache anneal$drawCache;
    public dev.anneal.client.metal.TerrainDrawCache anneal$drawCache(){
        if(anneal$drawCache==null)anneal$drawCache=new dev.anneal.client.metal.TerrainDrawCache();
        return anneal$drawCache;
    }
    @Shadow @Final private Map<ChunkSectionLayer,SectionMesh.SectionDraw> draws;
    @Inject(method="<init>",at=@At("RETURN"))
    private void anneal$compiled(TranslucencyPointOfView view,SectionCompiler.Results results,long startTime,CallbackInfo ci){
        // face_skip: classify on this compile worker while the layer bytes are still owned here.
        if(dev.anneal.client.metal.FaceSkip.enabled()){
            anneal$faceSolid=anneal$classify(results,ChunkSectionLayer.SOLID);
            anneal$faceCutout=anneal$classify(results,ChunkSectionLayer.CUTOUT);
        }
    }
    @Unique private dev.anneal.client.metal.FaceSkipMesh anneal$faceSolid,anneal$faceCutout;
    @Unique private dev.anneal.client.metal.FaceSkipMesh anneal$classify(SectionCompiler.Results results,ChunkSectionLayer layer){
        var draw=draws.get(layer);
        if(draw==null||draw.hasCustomIndexBuffer())return null;
        var faces=dev.anneal.client.metal.FaceSkip.classify(results.renderedLayers.get(layer));
        return faces!=null&&faces.quadCount()*6L==draw.indexCount()?faces:null;
    }
    public dev.anneal.client.metal.FaceSkipMesh anneal$faceSkip(int layerOrdinal){
        return layerOrdinal==ChunkSectionLayer.SOLID.ordinal()?anneal$faceSolid:layerOrdinal==ChunkSectionLayer.CUTOUT.ordinal()?anneal$faceCutout:null;
    }
    @Inject(method="close",at=@At("HEAD"))
    private void anneal$releaseFaces(CallbackInfo ci){
        dev.anneal.client.metal.FaceSkip.release(anneal$faceSolid);dev.anneal.client.metal.FaceSkip.release(anneal$faceCutout);
    }

}
