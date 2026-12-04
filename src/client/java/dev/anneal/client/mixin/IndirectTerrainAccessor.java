package dev.anneal.client.mixin;

import java.util.EnumMap;
import java.util.List;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ChunkSectionsToRender.DrawIndirect.class)
public interface IndirectTerrainAccessor {
    @Accessor("drawGroupsPerLayer")
    EnumMap<ChunkSectionLayer,List<ChunkSectionsToRender.GpuMultiDrawIndexedIndirect>> anneal$drawGroups();
    @Accessor("chunkSectionInfos")
    GpuBufferSlice anneal$chunkSectionInfos();
}
