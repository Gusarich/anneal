package dev.anneal.client.metal;

import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import java.nio.ByteBuffer;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.lwjgl.system.MemoryUtil;

/** Private incremental source for native terrain; current Java meshes remain the geometry producer. */
public final class NativeTerrainUpdates {
    private static final boolean ENABLED=TerrainEngine.requested();
    private static final boolean PUBLISH_OCCUPIED=!dev.anneal.BuildProfile.DEVELOPMENT||System.getenv("ANNEAL_TERRAIN_SCENE_PUBLISH_OCCUPIED")!=null;
    private static final int ROW_LONGS=16,MAX_ROWS=64;
    private static final long BYTE_BUDGET=4L*1024*1024;
    private static final ChunkSectionLayer[] LAYERS={ChunkSectionLayer.SOLID,ChunkSectionLayer.CUTOUT};
    private static final AtomicLong EPOCHS=new AtomicLong();
    private static volatile World world;
    private static long installedEpoch;
    private static boolean hasInstalledExtendedColors;
    private static boolean installedExtendedColors;
    private static ByteBuffer records;

    private static final class Slot {
        final SectionRenderDispatcher.RenderSection section;
        final AtomicLong revision=new AtomicLong();
        final AtomicBoolean queued=new AtomicBoolean();
        // Once the consumer could publish, every later empty/reset must clear native terrain.
        volatile boolean nativeMayExist;
        Slot(SectionRenderDispatcher.RenderSection section){this.section=section;}
    }
    private static final class World {
        final long epoch=EPOCHS.incrementAndGet();
        final Slot[] slots;
        final ConcurrentLinkedQueue<Slot> dirty=new ConcurrentLinkedQueue<>();
        final AtomicLong skippedEmpty=new AtomicLong();
        World(int size){slots=new Slot[size];}
        void mark(Slot slot){
            slot.revision.incrementAndGet();
            if(PUBLISH_OCCUPIED&&!slot.nativeMayExist&&!hasTerrain(slot.section.getSectionMesh())){
                skippedEmpty.incrementAndGet();
                return;
            }
            if(slot.queued.compareAndSet(false,true))dirty.offer(slot);
        }
    }
    private static boolean hasTerrain(net.minecraft.client.renderer.chunk.SectionMesh mesh){
        for(var layer:LAYERS){
            var draw=mesh.getSectionDraw(layer);
            if(draw!=null&&draw.indexCount()!=0)return true;
        }
        return false;
    }
    private NativeTerrainUpdates(){}

    /** View-area replacement creates an epoch, so late old-world producers cannot publish. */
    public static void reset(Iterable<SectionRenderDispatcher.RenderSection> sections,int size){
        if(!TerrainEngine.active())return;
        try{resetChecked(sections,size);}
        catch(RuntimeException failure){TerrainEngine.fail(failure);}
    }
    private static void resetChecked(Iterable<SectionRenderDispatcher.RenderSection> sections,int size){
        World next=new World(size);
        for(var section:sections){
            if(section.index<0||section.index>=size)throw new IllegalStateException("Native scene section index");
            var slot=new Slot(section);next.slots[section.index]=slot;next.mark(slot);
        }
        world=next;
        if(dev.anneal.BuildProfile.DEVELOPMENT&&PUBLISH_OCCUPIED)System.err.println("ANNEAL_PUBLISH_OCCUPIED_READY epoch="+next.epoch+
            " slots="+size+" queued="+next.dirty.size()+" skipped_empty="+next.skippedEmpty.get()+" clears_retained=1");
    }
    public static void invalidate(){
        TerrainEngine.clearFallback();
        if(!ENABLED)return;
        world=null;
        hasInstalledExtendedColors=false;
        // A leave gets its own epoch, invalidating late worker publications.
        if(MetalNative.loaded()){
            long retired=EPOCHS.incrementAndGet();
            MetalNative.call(MetalNative.SCENE_RESET,retired);
            installedEpoch=retired;
        }
    }
    public static void changed(SectionRenderDispatcher.RenderSection section){
        if(!TerrainEngine.active())return;
        World w=world;if(w==null||section.index<0||section.index>=w.slots.length)return;
        Slot slot=w.slots[section.index];
        if(slot!=null&&slot.section==section)w.mark(slot);
    }
    /** Render-thread drain. Only dirty sections are read; source ranges stay leased under copyLock. */
    public static void flush(SectionRenderDispatcher dispatcher,long fadeMillis){
        if(!TerrainEngine.active()||!TerrainCompatibility.accept())return;
        try{flushChecked(dispatcher,fadeMillis);}
        catch(RuntimeException failure){TerrainEngine.fail(failure);}
    }
    private static void flushChecked(SectionRenderDispatcher dispatcher,long fadeMillis){
        if(!ENABLED||dispatcher==null||!MetalNative.loaded())return;
        World w=world;if(w==null)return;
        boolean extended=TerrainCompatibility.extendedVertexColors();
        if(hasInstalledExtendedColors&&installedExtendedColors!=extended){
            World next=new World(w.slots.length);
            for(int i=0;i<w.slots.length;i++){
                Slot old=w.slots[i];
                if(old==null)continue;
                Slot fresh=new Slot(old.section);
                next.slots[i]=fresh;
                next.mark(fresh);
            }
            world=next;w=next;
        }
        if(records==null)records=MemoryUtil.memAlloc(MAX_ROWS*ROW_LONGS*Long.BYTES);
        if(installedEpoch!=w.epoch){
            MetalNative.call(MetalNative.SCENE_RESET,w.epoch);installedEpoch=w.epoch;
        }
        installedExtendedColors=extended;hasInstalledExtendedColors=true;
        int count=0,attempts=0,geometryRows=0;long bytes=0,address=MemoryUtil.memAddress(records);
        // Empty sections remove stale geometry. They need no upload budget.
        // Keep FIFO order, but drain clear-only batches in this frame. The slot
        // count bounds retries even when a producer repeatedly changes a slot.
        int attemptLimit=Math.max(MAX_ROWS,w.slots.length);
        boolean drained=false;
        dispatcher.lock();
        try {
            do {
                count=0;
                for(;count<MAX_ROWS&&attempts<attemptLimit&&geometryRows<MAX_ROWS&&bytes<BYTE_BUDGET;attempts++){
                    Slot slot=w.dirty.poll();if(slot==null){drained=true;break;}
                    // Publish before releasing queued and before the revision snapshot:
                    // a racing reset must either queue a clear or fail the revision check.
                    if(PUBLISH_OCCUPIED)slot.nativeMayExist=true;
                    slot.queued.set(false);
                    long revision=slot.revision.get();
                    var section=slot.section;var mesh=section.getSectionMesh();var origin=section.getRenderOrigin();
                    long row=address+(long)count*ROW_LONGS*Long.BYTES;
                    MemoryUtil.memSet(row,0,ROW_LONGS*Long.BYTES);
                    put(row,0,w.epoch);put(row,1,section.index);put(row,2,revision);
                    put(row,3,origin.getX());put(row,4,origin.getY());put(row,5,origin.getZ());
                    put(row,13,((NativeTerrainSection)section).anneal$uploadedTime());
                    boolean ready=true;long rowBytes=0;
                    for(int layer=0;layer<2;layer++){
                        var kind=LAYERS[layer];var draw=mesh.getSectionDraw(kind);
                        if(draw==null||draw.indexCount()==0)continue;
                        if(draw.hasCustomIndexBuffer()||draw.indexCount()%6!=0||!TerrainCompatibility.sectionLayerFormat(kind)){
                            throw new IllegalStateException("A mod changed the terrain vertex or index format");
                        }
                        var slice=dispatcher.getRenderSectionSlice(mesh,kind);
                        if(slice==null){ready=false;break;}
                        if(!(slice.vertexBuffer() instanceof MetalBuffer buffer)||buffer.isClosed()){
                            throw new IllegalStateException("Terrain geometry is not available to the Metal backend");
                        }
                        long quads=(long)draw.indexCount()/6L;
                        long faceBytes=quads*32L;
                        long vertexBytes;
                        boolean exactSize=mesh instanceof NativeTerrainMeshBytes;
                        if(exactSize)vertexBytes=((NativeTerrainMeshBytes)mesh).anneal$vertexBytes(kind.ordinal());
                        else if(dispatcher instanceof NativeTerrainAllocation alloc)vertexBytes=alloc.anneal$allocationBytes(mesh,kind);
                        else vertexBytes=0L;
                        if(vertexBytes<faceBytes+128L||vertexBytes>buffer.size()-slice.vertexBufferOffset()
                                ||(exactSize&&(vertexBytes-faceBytes)%128L!=0)){
                            throw new IllegalStateException("Terrain section vertex payload does not match 26.4.1 layout");
                        }
                        put(row,6+layer*3,buffer.handle);put(row,7+layer*3,slice.vertexBufferOffset());
                        put(row,8+layer*3,draw.indexCount());
                        put(row,14+layer,vertexBytes);
                        rowBytes+=vertexBytes;
                    }
                    if(!ready||slot.revision.get()!=revision){geometryRows++;w.mark(slot);continue;}
                    count++;bytes+=rowBytes;
                    if(rowBytes>0)geometryRows++;
                }
                MetalNative.call(MetalNative.SCENE_PUBLISH,address,count,net.minecraft.util.Util.getMillis(),fadeMillis,System.nanoTime(),extended?1L:0L);
            } while(!drained&&count==MAX_ROWS&&attempts<attemptLimit&&geometryRows<MAX_ROWS&&bytes<BYTE_BUDGET);
        }finally{dispatcher.unlock();}
    }
    /** Report-only snapshot; queue traversal is never part of frame submission. */
    static void appendQueueSnapshot(com.google.gson.JsonObject info){
        World current=world;
        info.addProperty("java_world_epoch",current==null?0:current.epoch);
        info.addProperty("java_section_slots",current==null?0:current.slots.length);
        info.addProperty("queued_section_revisions",current==null?0:current.dirty.size());
        info.addProperty("publication_row_limit",MAX_ROWS);
        info.addProperty("publication_byte_limit",BYTE_BUDGET);
        info.addProperty("publication_clears_share_geometry_budget",false);
    }
    private static boolean pickerFailureShown;
    public static void tick(net.minecraft.client.Minecraft client){
        if(!ENABLED||pickerFailureShown||!MetalNative.loaded())return;
        if(MetalNative.call(MetalNative.SCENE_PICKER_FAILED)==0)return;
        pickerFailureShown=true;
        dev.anneal.client.support.Notices.warn("terrain-picker",
            "Automatic terrain selection is off for this session",
            "Anneal stopped automatic terrain measurements and is using its forward terrain path for this session. You can keep playing.");
    }
    private static void put(long row,int column,long value){MemoryUtil.memPutLong(row+(long)column*Long.BYTES,value);}
}
