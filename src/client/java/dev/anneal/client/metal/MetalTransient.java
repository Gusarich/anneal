package dev.anneal.client.metal;

import com.mojang.renderpearl.api.buffers.*;
import com.mojang.renderpearl.api.commands.GpuFence;
import org.lwjgl.system.MemoryUtil;
import java.nio.ByteBuffer;
import java.util.*;

/** Optional shared-memory slabs, recycled only after the owning submission's real GPU fence. */
final class MetalTransient implements TransientMemory {
    interface Backend {
        GpuBuffer buffer(long bytes,int usage);GpuFence fence();void awaitIdle();
    }
    private static final class NativeBackend implements Backend {
        public GpuBuffer buffer(long bytes,int usage){return new MetalBuffer(bytes,usage);}
        public GpuFence fence(){return new MetalFence(MetalNative.call(MetalNative.FENCE));}
        public void awaitIdle(){MetalNative.call(MetalNative.WAIT);}
    }
    private final Backend backend;private final Boolean pooledOverride;
    MetalTransient(){this(new NativeBackend(),null);}
    MetalTransient(Backend backend,Boolean pooled){this.backend=Objects.requireNonNull(backend);this.pooledOverride=pooled;}
    private final List<GpuBuffer> buffers=new ArrayList<>();
    private final List<ByteBuffer> cpu=new ArrayList<>();
    private final Slot[] slots={new Slot(),new Slot(),new Slot()};
    private int slotIndex;
    private boolean slotUsed;
    private static final long BLOCK_SIZE=2*1024*1024;
    private static final class Block {
        final GpuBuffer buffer;
        long used;
        Block(GpuBuffer buffer){this.buffer=buffer;}
    }
    private static final class Slot {
        final List<Block> blocks=new ArrayList<>();
        GpuFence fence;
    }
    /** Wait for the owning submission before reusing any block. */
    private Slot readySlot(){
        Slot slot=slots[slotIndex];
        if(!slotUsed){
            if(slot.fence!=null){
                if(!slot.fence.awaitCompletion(-1))throw new IllegalStateException("transient submission fence incomplete");
                slot.fence.close();slot.fence=null;
            }
            for(var block:slot.blocks)block.used=0;
            slotUsed=true;
        }
        return slot;
    }
    static long align(long n,long alignment){return ((n+alignment-1)/alignment)*alignment;}
    static long uniformAlignment(long alignment){long x=256,y=alignment;while(y!=0){long r=x%y;x=y;y=r;}return Math.multiplyExact(256,alignment/x);}
    public ByteBuffer allocateCpu(long size,long alignment,long min,long element) {
        int n=Math.toIntExact(Math.max(size,min));var raw=MemoryUtil.memAlloc(Math.toIntExact(n+alignment));cpu.add(raw);
        return MemoryUtil.memByteBuffer(align(MemoryUtil.memAddress(raw),alignment),n);
    }
    public GpuBufferSlice allocateGpu(long size,long alignment,int usage,long min,long element) {
        if(pooledOverride==null?MetalMetrics.transientPool():pooledOverride) {
            long length=Math.max(size,min),a=uniformAlignment(alignment);
            // Metal uniform offsets need 256; preserve arbitrary frontend alignment too.
            Slot slot=readySlot();
            for(var block:slot.blocks) {
                long at=align(block.used,a);
                if(at+length<=block.buffer.size()){block.used=at+length;return block.buffer.slice(at,length);}
            }
            var block=new Block(backend.buffer(align(Math.max(BLOCK_SIZE,length),a),1023));slot.blocks.add(block);block.used=length;
            return block.buffer.slice(0,length);
        }
        var buffer=backend.buffer(align(Math.max(size,min),Math.max(256,alignment)),usage|3|24);buffers.add(buffer);return buffer.slice(0,Math.max(size,min));
    }
    public GpuBufferSlice.MappedView allocateGpuMapped(long size,long alignment,int usage,long min,long element){return allocateGpu(size,alignment,usage,min,element).map(false,true);}
    public GpuBufferSlice.MappedView allocateStaging(long size,long alignment,int usage,long min,long element){return allocateGpuMapped(size,alignment,usage,min,element);}
    public GpuBufferSlice uploadGpu(List<ByteBuffer> data,long alignment,int usage,long min,long element) {
        long total=0;for(var b:data)total=align(total+b.remaining(),alignment);
        var slice=allocateGpu(total,alignment,usage,Math.max(min,total),element);long address=MetalNative.call(MetalNative.BUFFER_ADDRESS,((MetalBuffer)slice.buffer()).handle)+slice.offset(),offset=0;
        for(var b:data){MemoryUtil.memCopy(MemoryUtil.memAddress(b),address+offset,b.remaining());offset=align(offset+b.remaining(),alignment);}return slice;
    }
    public GpuBufferSlice uploadStaging(List<ByteBuffer> data,long a,int u,long m,long e){return uploadGpu(data,a,u,m,e);}
    public List<GpuBufferSlice> multiUploadGpu(List<ByteBuffer> data,long a,int u){var result=new ArrayList<GpuBufferSlice>();for(var b:data)result.add(uploadGpu(List.of(b),a,u,b.remaining(),1));return result;}
    public List<GpuBufferSlice> multiUploadStaging(List<ByteBuffer> data,long a,int u){return multiUploadGpu(data,a,u);}
    void retireSubmission(){
        for(var b:buffers)b.close();buffers.clear();for(var b:cpu)MemoryUtil.memFree(b);cpu.clear();
        if(slotUsed){slots[slotIndex].fence=backend.fence();slotIndex=(slotIndex+1)%slots.length;slotUsed=false;}
    }
    void close(){
        backend.awaitIdle();retireSubmission();
        for(var slot:slots){if(slot.fence!=null){slot.fence.close();slot.fence=null;}for(var block:slot.blocks)block.buffer.close();slot.blocks.clear();}
    }
}
