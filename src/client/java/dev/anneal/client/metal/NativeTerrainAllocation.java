package dev.anneal.client.metal;

import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.SectionMesh;

/** Fallback allocation-size lookup on SectionRenderDispatcher for custom SectionMesh implementations. */
public interface NativeTerrainAllocation {
    long anneal$allocationBytes(SectionMesh mesh, ChunkSectionLayer layer);
}
