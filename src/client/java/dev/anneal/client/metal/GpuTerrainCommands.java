package dev.anneal.client.metal;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import dev.anneal.client.mixin.IndirectTerrainAccessor;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import org.lwjgl.system.MemoryUtil;

/** Encodes after the game's shared index buffers have been resized, before its main render pass. */
public final class GpuTerrainCommands {
    private GpuTerrainCommands(){}
    /** Native request rows (5 longs each); growable native memory, never LWJGL's 64 KiB MemoryStack. */
    private static java.nio.ByteBuffer requests=MemoryUtil.memAlloc(40*256);
    public static void prepare(ChunkSectionsToRender terrain){
        if(!MetalMetrics.gpuIndexedIcbPath())return;
        // Clear this frame's prepared groups when the runtime ICB switch is off; later draws use the per-draw loop.
        if(!MetalMetrics.useGpuIndexedIcb()||!(terrain instanceof ChunkSectionsToRender.DrawIndirect)){
            MetalNative.call(MetalNative.PREPARE_GPU_INDEXED_ICB,0,0);
            return;
        }
        var layers=((IndirectTerrainAccessor)terrain).anneal$drawGroups();
        int limit=RenderSystem.getDevice().getDeviceInfo().limits().maxDrawIndirectDrawCount();
        int count=0;
        for(var groups:layers.values())for(var group:groups)count+=Math.ceilDiv(group.drawCount(),limit);
        // Beyond the native pool's group limit every group uses the same per-draw loop instead.
        if(count>4096){
            MetalNative.call(MetalNative.PREPARE_GPU_INDEXED_ICB,0,0);
            return;
        }
        var autoIndices=RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
        var sequential=autoIndices.getBuffer();
        if(requests.capacity()<count*40)requests=MemoryUtil.memRealloc(requests,Math.max(count*40,requests.capacity()*2));
        requests.clear();
        for(var groups:layers.values())for(var group:groups)
            putRequests(requests,group,sequential,autoIndices.type(),limit,HANDLE);
        requests.flip();
        MetalNative.call(MetalNative.PREPARE_GPU_INDEXED_ICB,MemoryUtil.memAddress(requests),requests.remaining()/40);
    }

    private static final java.util.function.ToLongFunction<com.mojang.renderpearl.api.buffers.GpuBuffer> HANDLE=buffer->((MetalBuffer)buffer).handle;

    /** One native request (5 longs: command buffer, byte offset, draw count, index buffer, index bytes) per indirect
     * pass of {@code group}, in render order. The index buffer is the one the render pass binds for the group: its own
     * (face lists, or the face_skip arena, whose length the GPU encoder checks every row against) or the shared
     * sequential buffer. */
    static void putRequests(java.nio.ByteBuffer out,ChunkSectionsToRender.GpuMultiDrawIndexedIndirect group,
            com.mojang.renderpearl.api.buffers.GpuBuffer sequential,com.mojang.renderpearl.api.pipeline.IndexType sequentialType,int limit,
            java.util.function.ToLongFunction<com.mojang.renderpearl.api.buffers.GpuBuffer> handle){
        var indices=group.indexBuffer()==null?sequential:group.indexBuffer().buffer();
        var type=group.indexType()==null?sequentialType:group.indexType();
        var commands=group.indirectCommandBuffer();
        long offset=commands.offset();int remaining=group.drawCount();
        while(remaining>0){
            int passCount=Math.min(remaining,limit);
            out.putLong(handle.applyAsLong(commands.buffer())).putLong(offset).putLong(passCount)
                .putLong(handle.applyAsLong(indices)).putLong(type.bytes);
            offset+=passCount*20L;remaining-=passCount;
        }
    }
}
