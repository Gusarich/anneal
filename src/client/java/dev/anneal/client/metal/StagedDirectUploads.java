package dev.anneal.client.metal;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import org.lwjgl.system.MemoryUtil;

/** Copies completed staging data at StagedVertexBuffer.uploadDrawsToBuffers.
 * Both source and destination are acquired from that class's completion-fenced
 * pools. No command can still consume the destination range at this point.
 * Keep vanilla's packing, sort order, pool ownership and fences. Eliminate only
 * the shared-memory-to-shared-memory GPU transfer and its encoder boundary.
 */
public final class StagedDirectUploads {
    private static final boolean ON=ExperimentalBundle.option("ANNEAL_STAGED_DIRECT");
    private static long copies,bytes,fallbacks;
    private StagedDirectUploads() {}
    public static boolean copy(GpuBufferSlice source,GpuBufferSlice destination) {
        if(!ON)return false;
        if(!(source.buffer() instanceof MetalBuffer src)||!(destination.buffer() instanceof MetalBuffer dst)
                ||src.gpuWritten||dst.gpuWritten||src==dst){if(dev.anneal.BuildProfile.DEVELOPMENT)fallbacks++;return false;}
        src.checkCanBeUsed();dst.checkCanBeUsed();
        long length=source.length();
        if(length<0||destination.length()<length||source.offset()<0||destination.offset()<0
                ||source.offset()>src.size()-length||destination.offset()>dst.size()-length)
            throw new IllegalArgumentException("Staged direct copy range");
        long from=MetalNative.call(MetalNative.BUFFER_ADDRESS,src.handle);
        long to=MetalNative.call(MetalNative.BUFFER_ADDRESS,dst.handle);
        if(from==0||to==0)throw new IllegalStateException("Staged direct buffer is not CPU visible");
        MemoryUtil.memCopy(from+source.offset(),to+destination.offset(),length);
        if(dev.anneal.BuildProfile.DEVELOPMENT){copies++;bytes+=length;}
        return true;
    }
    static void report(){
        if(dev.anneal.BuildProfile.DEVELOPMENT&&ON)System.err.printf("ANNEAL_STAGED_DIRECT copies=%d bytes=%d fallbacks=%d vanilla_pool_fences=1%n",copies,bytes,fallbacks);
    }
}
