package dev.anneal.client.mixin;

import dev.anneal.client.metal.NativeTerrainMeshBytes;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.client.renderer.chunk.TranslucencyPointOfView;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Records exact packed vertex-buffer byte counts (32B faces + 128B BakedQuads) for the native terrain engine. */
@Mixin(CompiledSectionMesh.class)
public abstract class CompiledSectionMeshBytesMixin implements NativeTerrainMeshBytes {
    @Unique private int anneal$solidBytes;
    @Unique private int anneal$cutoutBytes;

    @Inject(method = "<init>(Lnet/minecraft/client/renderer/chunk/TranslucencyPointOfView;Lnet/minecraft/client/renderer/chunk/SectionCompiler$Results;J)V", at = @At("RETURN"))
    private void anneal$recordVertexBytes(TranslucencyPointOfView view, SectionCompiler.Results results, long startTime, CallbackInfo ci) {
        var solid = results.renderedLayers.get(ChunkSectionLayer.SOLID);
        if (solid != null && solid.vertexBuffer() != null) anneal$solidBytes = solid.vertexBuffer().remaining();
        var cutout = results.renderedLayers.get(ChunkSectionLayer.CUTOUT);
        if (cutout != null && cutout.vertexBuffer() != null) anneal$cutoutBytes = cutout.vertexBuffer().remaining();
    }

    @Override
    public int anneal$vertexBytes(int layerOrdinal) {
        if (layerOrdinal == ChunkSectionLayer.SOLID.ordinal()) return anneal$solidBytes;
        if (layerOrdinal == ChunkSectionLayer.CUTOUT.ordinal()) return anneal$cutoutBytes;
        return 0;
    }
}
