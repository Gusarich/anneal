package dev.anneal.client.metal;

import com.mojang.blaze3d.vertex.StagingBuffer;
import com.mojang.blaze3d.vertex.TlsfAllocator;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.device.GpuDevice;
import java.nio.ByteBuffer;
import java.util.Arrays;
import org.lwjgl.system.MemoryUtil;

/**
 * One 32-bit index buffer for every face_skip SOLID/CUTOUT draw.
 *
 * <p>Bytes [0, {@link #PREFIX_BYTES}) hold vanilla's sequential QUADS pattern (0,1,2,2,3,0, 4,5,6,6,7,4, ...) for
 * {@link #PREFIX_QUADS} quads, written once when the buffer is created. A sequential section draw of at most
 * {@link #PREFIX_INDICES} indices reads from the prefix (first index 0) the same integers it reads from vanilla's shared
 * sequential buffer; only the width differs (always uint32 here), which does not change a value. So every row of a
 * draw group can name this one buffer, and the group stays one indirect draw and one GPU ICB group, as without
 * face_skip. Face lists are allocated after the prefix (vanilla's TLSF allocator), always uint32.
 *
 * <p>List lifetime is that of the lists layout. Lists are staged while terrain is prepared and copied at the end of the
 * frame ({@link FaceSkip#upload}), after every command that can read a range released there has been encoded; the GPU
 * orders the copy after those reads (the buffer is hazard-tracked, and GPU ICB execution declares it with
 * useResource). When an allocation does not fit, the lists of meshes not drawn for {@link #STALE_FRAMES} face_skip
 * frames are evicted (once per upload); a list that still does not fit leaves its mesh drawing the complete original
 * range until the eye leaves that list's region. Apart from {@link #create}, nothing here calls the GPU directly (copies
 * go through the staging buffer's uploader), so the CPU contracts drive the allocator, eviction and uploads as they are.
 */
final class FaceSkipArena {
    static final int PREFIX_QUADS=65536,PREFIX_INDICES=PREFIX_QUADS*6;
    static final long PREFIX_BYTES=PREFIX_INDICES*4L;
    /** Lists not drawn for this many face_skip frames may be evicted when an allocation does not fit. */
    static final long STALE_FRAMES=256;

    /** The index buffer (null in CPU contracts). */
    final GpuBuffer buffer;
    final long bytes;
    private final TlsfAllocator allocator;
    /** Meshes holding a list here, for eviction; swap-removed through {@link FaceSkipMesh#arenaSlot}. */
    private FaceSkipMesh[] resident=new FaceSkipMesh[256];
    private int residentCount;
    /** Meshes with a staged copy for the next upload (an entry whose handle is gone is skipped). */
    private FaceSkipMesh[] staged=new FaceSkipMesh[64];
    private int stagedCount;
    long usedBytes,peakBytes,placed,failures,evicted,evictionScans;
    /** direct_arena_uploads: freed list ranges wait here until every command buffer that could read them completed. */
    final DirectUploads.CompletionQuarantine quarantine=new DirectUploads.CompletionQuarantine();
    /** Retire serial of the newest immediate free (option off); direct writes wait until it completed. */
    private long unsafeUntil;
    long directWrites,blitWrites,quarantinedBytes;

    FaceSkipArena(GpuBuffer buffer,long bytes){
        if(bytes<=PREFIX_BYTES+(1<<20))throw new IllegalArgumentException("face_skip arena of "+bytes+" bytes leaves no room after its prefix");
        this.buffer=buffer;this.bytes=bytes;
        allocator=new TlsfAllocator(new TlsfAllocator.Heap(bytes-PREFIX_BYTES));
    }

    /** Creates the buffer and writes the prefix with the CPU: the buffer is new, so no command can reference it yet. */
    static FaceSkipArena create(GpuDevice device,long bytes){
        GpuBuffer buffer=device.createBuffer(()->"Anneal face_skip arena",GpuBuffer.USAGE_INDEX|GpuBuffer.USAGE_COPY_DST|GpuBuffer.USAGE_COPY_SRC,bytes);
        ByteBuffer prefix=MemoryUtil.memAlloc(Math.toIntExact(PREFIX_BYTES));
        try{
            if(!(buffer instanceof MetalBuffer metal))throw new IllegalStateException("face_skip arena needs a native Metal buffer");
            writePrefix(MemoryUtil.memAddress(prefix));
            metal.initialize(prefix);
            return new FaceSkipArena(buffer,bytes);
        }catch(RuntimeException|Error failure){buffer.close();throw failure;}
        finally{MemoryUtil.memFree(prefix);}
    }

    /** Vanilla's sequential QUADS indices for {@link #PREFIX_QUADS} quads, uint32, at {@code address}. */
    static void writePrefix(long address){
        for(int q=0;q<PREFIX_QUADS;q++)address=FaceSkipMesh.putQuad(address,q);
    }

    /** First index of a list stored at arena byte {@code offset}. */
    static int firstIndex(long offset){return Math.toIntExact(offset>>>2);}

    /** Places a {@code size}-byte list for {@code mesh} (releasing its previous place first); returns the arena byte
     * offset, or -1 when it does not fit. */
    long place(FaceSkipMesh mesh,long size){
        free(mesh);
        drain();
        TlsfAllocator.Allocation allocation=allocator.allocate(size,4);
        if(allocation==null)return -1;
        mesh.arenaAllocation=allocation;
        if(residentCount==resident.length)resident=Arrays.copyOf(resident,residentCount*2);
        mesh.arenaSlot=residentCount;resident[residentCount++]=mesh;
        usedBytes+=allocation.getSize();peakBytes=Math.max(peakBytes,usedBytes);placed++;
        return PREFIX_BYTES+allocation.getOffsetFromHeap();
    }

    /** Releases {@code mesh}'s place, if any. Callers guarantee no later command reads it (see the class comment). */
    void free(FaceSkipMesh mesh){
        var allocation=mesh.arenaAllocation;
        if(allocation==null)return;
        long size=allocation.getSize();   // read before freeing: a freed block merges with its neighbours
        long serial=DirectUploads.retireClock.getAsLong();
        if(DirectUploads.arenaEnabled()){
            // The range returns to the allocator only once every command buffer that could read it has completed.
            quarantinedBytes+=size;
            quarantine.defer(this,()->{allocator.free(allocation);quarantinedBytes-=size;},serial);
        }else{allocator.free(allocation);unsafeUntil=Math.max(unsafeUntil,serial);}
        usedBytes-=size;mesh.arenaAllocation=null;
        int slot=mesh.arenaSlot;mesh.arenaSlot=-1;
        FaceSkipMesh last=resident[--residentCount];resident[residentCount]=null;
        if(last!=mesh){resident[slot]=last;last.arenaSlot=slot;}
    }

    /** Frees the lists of meshes not drawn for {@link #STALE_FRAMES} frames before {@code frame}. Those meshes draw
     * their complete original range until a rebuilt list is uploaded. Returns the number evicted. */
    int evictStale(long frame){
        evictionScans++;int count=0;
        for(int i=residentCount-1;i>=0;i--){   // a swap-remove moves an already visited entry into slot i
            FaceSkipMesh mesh=resident[i];
            if(frame-Math.max(mesh.lastUse,FaceDecisions.lastUse(mesh))<STALE_FRAMES)continue;
            free(mesh);mesh.current=null;mesh.listBuffer=null;FaceDecisions.sync(mesh);count++;
        }
        evicted+=count;return count;
    }

    /** Copies {@code data} into the staging buffer for the next upload; false when staging is full. */
    boolean stage(FaceSkipMesh mesh,StagingBuffer staging,ByteBuffer data){
        var handle=staging.tryAppend(data);
        if(handle==null)return false;
        if(mesh.arenaHandle!=null)mesh.arenaHandle.close();   // superseded, already listed
        else{
            if(stagedCount==staged.length)staged=Arrays.copyOf(staged,stagedCount*2);
            staged[stagedCount++]=mesh;
        }
        mesh.arenaHandle=handle;
        return true;
    }

    /** A closed mesh: its place and any staged copy go. */
    void release(FaceSkipMesh mesh){
        free(mesh);
        if(mesh.arenaHandle!=null){mesh.arenaHandle.close();mesh.arenaHandle=null;}
    }

    /** End of frame: places and copies every staged list; the mesh draws it from the next frame on. Every staging
     * handle is closed here, so the staging buffer can rewind. */
    void upload(StagingBuffer.Uploader uploader,long frame){
        drain();
        boolean scanned=false;
        for(int i=0;i<stagedCount;i++){
            FaceSkipMesh mesh=staged[i];staged[i]=null;
            var handle=mesh.arenaHandle;
            if(handle==null)continue;
            mesh.arenaHandle=null;
            try(handle){
                var list=mesh.staged;mesh.staged=null;
                if(mesh.closed||list==null){free(mesh);mesh.current=null;mesh.listBuffer=null;FaceDecisions.sync(mesh);continue;}
                long offset=place(mesh,handle.size());
                if(offset<0&&!scanned){scanned=true;evictStale(frame);offset=place(mesh,handle.size());}
                if(offset<0){failures++;mesh.current=list.keepingAll(mesh.quads);mesh.listBuffer=null;FaceDecisions.sync(mesh);continue;}
                mesh.lastUse=frame;   // just built for a visible section: not an eviction candidate
                long before=DirectUploads.directWrites();
                DirectUploads.beginScope(DirectUploads.arenaEnabled(),unsafeUntil);
                try{uploader.copyTo(handle,buffer,offset);}finally{DirectUploads.endScope();}
                if(DirectUploads.directWrites()!=before)directWrites++;else blitWrites++;
                mesh.current=list;mesh.listBuffer=buffer;mesh.listOffset=offset;
                FaceDecisions.sync(mesh);
            }
        }
        stagedCount=0;
    }

    /** {@link FaceSkip#reset}: forgets every place and staged copy and closes the buffer. */
    void discard(){
        quarantine.forget(this);
        for(int i=0;i<residentCount;i++){var mesh=resident[i];mesh.arenaAllocation=null;mesh.arenaSlot=-1;resident[i]=null;}
        residentCount=0;usedBytes=0;
        for(int i=0;i<stagedCount;i++){
            var mesh=staged[i];staged[i]=null;
            if(mesh.arenaHandle!=null){mesh.arenaHandle.close();mesh.arenaHandle=null;}
        }
        stagedCount=0;
        if(buffer!=null)buffer.close();
    }

    /** Returns completed quarantined ranges to the allocator (render thread). */
    void drain(){
        if(quarantine.size()==0)return;
        quarantine.drain(DirectUploads.completedClock.getAsLong());
    }

    int residentLists(){return residentCount;}

    void describe(com.google.gson.JsonObject o){
        o.addProperty("arena_bytes",bytes);o.addProperty("arena_prefix_bytes",PREFIX_BYTES);
        o.addProperty("arena_used_bytes",usedBytes);o.addProperty("arena_peak_bytes",peakBytes);
        o.addProperty("arena_lists",residentCount);o.addProperty("arena_placed",placed);
        o.addProperty("arena_quarantined",quarantine.size());o.addProperty("arena_quarantined_bytes",quarantinedBytes);
        o.addProperty("arena_direct_writes",directWrites);o.addProperty("arena_blit_writes",blitWrites);
        o.addProperty("arena_full",failures);o.addProperty("arena_evicted",evicted);o.addProperty("arena_eviction_scans",evictionScans);
    }
}
