package dev.anneal.client.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.anneal.client.metal.TerrainEncodingException;
import dev.anneal.client.metal.TerrainEngine;
import net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import org.spongepowered.asm.mixin.Mixin;

/** Recover only engine failures which leave a usable game pass. */
@Mixin(ChunkSectionsToRender.class)
public abstract class TerrainRecoveryMixin {
    @WrapMethod(method="renderGroup")
    private void anneal$recover(ChunkSectionLayerGroup group,RenderPass pass,GpuSampler sampler,
            GpuTextureView atlas,ChunkSectionsToRender.ImprovedFogTextures improvedFogTextures,
            boolean wireframe,boolean checkWaterMask,Operation<Void> original){
        try{original.call(group,pass,sampler,atlas,improvedFogTextures,wireframe,checkWaterMask);}
        catch(TerrainEncodingException failure){
            // 26.4.1 renderLayers pushes one group immediately before render(),
            // and has no finally-pop when the backend throws.
            pass.popDebugGroup();
            TerrainEngine.recover(failure).renderGroup(group,pass,sampler,atlas,improvedFogTextures,wireframe,checkWaterMask);
        }
    }
}
