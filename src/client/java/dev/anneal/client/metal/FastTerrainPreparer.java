package dev.anneal.client.metal;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.*;
import com.mojang.renderpearl.api.pipeline.*;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.chunk.*;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.util.Util;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryUtil;
import java.util.*;

/** Scans current visibility and other-layer allocations every frame. The optional
 * selected-layer cache proves exact current mesh/draw/instance identity and rebinds fresh
 * section origins/fades; it never reuses a previous frame's dynamic uniforms. */
public final class FastTerrainPreparer {
    private static final ChunkSectionLayer[] LAYERS=ChunkSectionLayer.values();
    /** Every group seen, by buffer identity and by the id flat records store (dead ones leave when their buffer closes). */
    private final TerrainGroups registry=new TerrainGroups();
    private final ArrayList<Group> active=new ArrayList<>();
    private final TerrainGroupAudit grouping=new TerrainGroupAudit();
    /** Vertex sizes of the layers' vanilla pipelines (static constants), computed once. */
    private static int[] VERTEX_SIZES;
    static int[] vertexSizes(){
        int[] v=VERTEX_SIZES;
        if(v==null){
            int texelBytes=BindGroupLayouts.TERRAIN_VERTEX_TEXEL_FORMAT.blockSize();
            v=new int[LAYERS.length];
            Arrays.fill(v,texelBytes);
            VERTEX_SIZES=v;
        }
        return v;
    }
    /** The current ordered-translucent run (shared by the flat and slow paths within a frame). */
    private Group lastOrdered;

    /**
     * flat_translucent: the slow path's translucent step for one row of key group {@code kg} (registry group of the
     * section's translucent vertex heap, index heap and index type): one audit admit per key per frame (repeats return
     * true without effect), then the ordered run or the key group, then the row. False when the audit rejects the frame.
     */
    boolean translucentStep(Group kg,int count,int first,int base,int instance,boolean ordered){
        if(kg.admitted!=(int)generation){
            if(!grouping.admit(kg.vertices,kg.indices,kg.indexType,ChunkSectionLayer.TRANSLUCENT,ordered))return false;
            kg.admitted=(int)generation;
        }
        Group g;
        if(ordered){
            if(lastOrdered==null||!lastOrdered.matches(kg.vertices,kg.indices,kg.indexType,ChunkSectionLayer.TRANSLUCENT)){
                lastOrdered=orderedGroup(kg.vertices,kg.indices,kg.indexType,ChunkSectionLayer.TRANSLUCENT);active.add(lastOrdered);
            }
            g=lastOrdered;
        }else{g=kg;if(g.generation!=generation){g.activate(generation);active.add(g);}}
        g.add(count,first,base,instance);
        return true;
    }

    /** CPU contracts: a new frame as prepare() starts one (generation, active list, audit and ordered run). */
    void beginFrameForTest(){generation++;active.clear();grouping.clear();lastOrdered=null;}
    /** CPU contracts: this frame's active groups, in order. */
    java.util.List<Group> activeForTest(){return active;}
    /** CPU contracts: the registry key group of a translucent identity (what a HAS_T record stores). */
    Group keyGroupForTest(GpuBuffer v,GpuBuffer i,IndexType t){return registry.lookup(v,i,t,ChunkSectionLayer.TRANSLUCENT);}
    /** CPU contracts: the slow path's translucent step as written inline in prepare(): an audit admit per row, the
     * ordered run or the registry group, the row. */
    boolean slowTranslucentForTest(GpuBuffer v,GpuBuffer i,IndexType t,int count,int first,int base,int instance,boolean ordered){
        if(!grouping.admit(v,i,t,ChunkSectionLayer.TRANSLUCENT,ordered))return false;
        Group g;
        if(ordered){
            if(lastOrdered==null||!lastOrdered.matches(v,i,t,ChunkSectionLayer.TRANSLUCENT)){
                lastOrdered=orderedGroup(v,i,t,ChunkSectionLayer.TRANSLUCENT);active.add(lastOrdered);
            }
            g=lastOrdered;
        }else g=group(v,i,t,ChunkSectionLayer.TRANSLUCENT);
        g.add(count,first,base,instance);
        return true;
    }

    /** One contiguous run of translucent commands, in the original draw order. */
    Group orderedGroup(GpuBuffer v,GpuBuffer i,IndexType t,ChunkSectionLayer l){
        return new Group(v,i,t,l);
    }
    private long generation;
    /** Next visible-list position for the incremental verification slice. */
    private int verifyCursor;
    static final class Group {
        static final int INITIAL_INTS=320;
        final GpuBuffer vertices,indices;
        final IndexType indexType;
        final ChunkSectionLayer layer;
        /** Index in {@link TerrainGroups}, stable until its ids restart (SectionTable records refer to it). */
        int id;
        Group next;
        long generation;
        /** flat_translucent: the frame generation (as int) in which this key group passed the audit, or -1. */
        int admitted=-1;
        int count;
        int[] commands=new int[INITIAL_INTS];
        /** face_skip: per-command index buffer replacing the group's sequential default, or null.
         * The group itself keeps vanilla's key so cross-section draw order is unchanged. */
        GpuBuffer[] listBuffers;
        IndexType[] listTypes;
        boolean lists;
        /** face_skip arena: the one 32-bit index buffer every row of this frame reads so far (the rows stay one
         * draw), or null. Rows that read another buffer switch the group to per-row buffers ({@link #lists}). */
        GpuBuffer shared;
        Group(GpuBuffer v,GpuBuffer i,IndexType t,ChunkSectionLayer layer){vertices=v;indices=i;indexType=t;this.layer=layer;}
        boolean matches(GpuBuffer v,GpuBuffer i,IndexType t,ChunkSectionLayer l){return vertices==v&&indices==i&&indexType==t&&layer==l;}
        /** First use in a frame: no rows yet. */
        void activate(long generation){this.generation=generation;count=0;lists=false;shared=null;}
        /** A buffer this group draws from is closed (vanilla frees a wholly free heap), so no live mesh uses the group.
         * The evicted-slot sentinel of {@link TerrainGroups} reports closed too. */
        boolean closed(){return vertices==null||vertices.isClosed()||(indices!=null&&indices.isClosed());}
        /** An idle group keeps its identity but not the arrays a busy frame grew; whether it dropped any. */
        boolean trim(){
            if(commands.length<=INITIAL_INTS&&listBuffers==null)return false;
            if(commands.length>INITIAL_INTS)commands=new int[INITIAL_INTS];
            listBuffers=null;listTypes=null;count=0;lists=false;shared=null;
            return true;
        }
        private int put(int count,int first,int base,int instance){
            int row=this.count++,at=row*5;
            if(at+5>commands.length)commands=Arrays.copyOf(commands,commands.length*2);
            commands[at]=count;commands[at+1]=1;commands[at+2]=first;commands[at+3]=base;commands[at+4]=instance;
            return row;
        }
        /** A row on the group's own index source (vanilla's sequential buffer for SOLID/CUTOUT). */
        void add(int count,int first,int base,int instance){
            if(shared!=null){addList(count,first,base,instance,null,null);return;}
            int row=put(count,first,base,instance);
            if(lists){ensureLists();listBuffers[row]=null;listTypes[row]=null;}
        }
        /** A row on its own index buffer ({@code null}: the group's own source). */
        void addList(int count,int first,int base,int instance,GpuBuffer buffer,IndexType type){
            if(!lists){
                // Earlier rows read the shared arena or the group's own source.
                GpuBuffer was=shared;shared=null;lists=true;ensureLists();
                Arrays.fill(listBuffers,0,this.count,was);Arrays.fill(listTypes,0,this.count,was==null?null:IndexType.INT);
            }
            int row=put(count,first,base,instance);
            ensureLists();listBuffers[row]=buffer;listTypes[row]=type;
        }
        /** face_skip arena: a row reading 32-bit {@code buffer}; while every row does, the group is one run. */
        void addShared(int count,int first,int base,int instance,GpuBuffer buffer){
            if(!lists&&(shared==buffer||(shared==null&&this.count==0))){shared=buffer;put(count,first,base,instance);return;}
            addList(count,first,base,instance,buffer,IndexType.INT);
        }
        /**
         * face_skip arena: one sequential SOLID/CUTOUT draw of {@code n} indices from 0, {@code faces} its classification
         * ({@link FaceSkip#eligible}, may be null). The row is the mesh's admitted list when there is one, otherwise the
         * arena prefix at first index 0, which holds the same integers as vanilla's sequential buffer; above the prefix
         * size it keeps vanilla's buffer (a run split). Returns false when every quad is omitted (no row; the group stays
         * active at vanilla's position).
         */
        boolean addArena(FaceSkip.Frame faceSkip,GpuBuffer arena,FaceSkipMesh faces,int ox,int oy,int oz,int n,int base,int instance){
            int listCount=faces==null?-1:faceSkip.use(faces,ox,oy,oz);
            return addArenaRow(faceSkip,arena,listCount,n,base,instance);
        }
        /** face_decisions: the row's cached decision when it has one, else {@link #addArena}'s use(). */
        boolean addArenaDecided(FaceSkip.Frame faceSkip,GpuBuffer arena,int[] decisions,FaceSkipMesh[] faceTable,int index,int layer,
                                float lx,float ly,float lz,double cube,int ox,int oy,int oz,int n,int base,int instance){
            int listCount=faceSkip.decide(decisions,FaceDecisions.row(index,layer),lx,ly,lz,cube);
            if(listCount==FaceDecisions.UNKNOWN){
                FaceSkipMesh faces=SectionTable.face(faceTable,index,layer);
                listCount=faces==null?-1:faceSkip.use(faces,ox,oy,oz);
            }
            return addArenaRow(faceSkip,arena,listCount,n,base,instance);
        }
        private boolean addArenaRow(FaceSkip.Frame faceSkip,GpuBuffer arena,int listCount,int n,int base,int instance){
            if(listCount==0)return false;
            if(listCount>0){
                if(faceSkip.indexBuffer==arena&&faceSkip.indexType==IndexType.INT)addShared(listCount,faceSkip.firstIndex,base,instance,arena);
                else addList(listCount,faceSkip.firstIndex,base,instance,faceSkip.indexBuffer,faceSkip.indexType);
            }else if(n<=FaceSkipArena.PREFIX_INDICES)addShared(n,0,base,instance,arena);
            else add(n,0,base,instance);
            return true;
        }
        private void ensureLists(){
            int capacity=commands.length/5;
            if(listBuffers==null){listBuffers=new GpuBuffer[capacity];listTypes=new IndexType[capacity];}
            else if(listBuffers.length<capacity){listBuffers=Arrays.copyOf(listBuffers,capacity);listTypes=Arrays.copyOf(listTypes,capacity);}
        }
        GpuBuffer rowIndices(int row){return lists?(listBuffers[row]!=null?listBuffers[row]:indices):shared!=null?shared:indices;}
        IndexType rowType(int row){return lists?(listBuffers[row]!=null?listTypes[row]:indexType):shared!=null?IndexType.INT:indexType;}
        /** End (exclusive) of the maximal run of rows from {@code start} sharing one index buffer and type. */
        int runEnd(int start){
            if(!lists)return count;
            GpuBuffer b=rowIndices(start);IndexType t=rowType(start);int k=start+1;
            while(k<count&&rowIndices(k)==b&&rowType(k)==t)k++;
            return k;
        }
        /** Writes this frame's command rows at {@code address+offset} (reversed for ordered transparency) and adds one
         * indirect draw per run of rows sharing an index buffer to {@code out}; returns the offset after them. */
        long emit(boolean reverse,long address,long offset,GpuBufferSlice allocation,List<ChunkSectionsToRender.GpuMultiDrawIndexedIndirect> out){
            if(lists&&reverse)throw new IllegalStateException("face lists are never ordered-transparent");
            for(int k=0;k<count;){
                int end=runEnd(k);GpuBuffer runIndices=rowIndices(k);IndexType runType=rowType(k);
                long start=offset;
                for(int row=k;row<end;row++){
                    int at=(reverse?count-1-row:row)*5;
                    for(int j=0;j<5;j++)MemoryUtil.memPutInt(address+offset+j*4L,commands[at+j]);offset+=20;
                }
                var commandSlice=allocation.buffer().slice(allocation.offset()+start,offset-start);
                out.add(new ChunkSectionsToRender.GpuMultiDrawIndexedIndirect(vertices.slice(),runIndices==null?null:runIndices.slice(),runType,commandSlice,end-k));
                k=end;
            }
            return offset;
        }
    }

    private Group group(GpuBuffer v,GpuBuffer i,IndexType t,ChunkSectionLayer layer){
        Group g=registry.lookup(v,i,t,layer);
        if(g.generation!=generation){g.activate(generation);active.add(g);}
        return g;
    }

    /**
     * Re-checks every cached record of the visible sections against the live lookups. On a mismatch
     * the cache is disabled for the session and the caller prepares this frame without it.
     */
    private static boolean verifyDrawCache(List<SectionRenderDispatcher.RenderSection> visible,int from,int to,SectionRenderDispatcher dispatcher,int[] vertexSizes){
        int size=visible.size();
        for(int k=from;k<to;k++){
            var section=visible.get(k%size);
            var mesh=section.getSectionMesh();
            if(!(mesh instanceof TerrainDrawCache.Owner owner))continue;
            var dc=owner.anneal$drawCache();
            if(dc.known==0)continue;
            for(var layer:LAYERS){
                int li=layer.ordinal();
                if((dc.known&(1<<li))==0)continue;
                var draw=mesh.getSectionDraw(layer);
                boolean ok;
                if(dc.count[li]==0)ok=draw==null;
                else{
                    var slice=draw==null?null:dispatcher.getRenderSectionSlice(mesh,layer);
                    ok=draw!=null&&!draw.hasCustomIndexBuffer()&&slice!=null&&slice.vertexBuffer()==dc.vertices[li]
                        &&slice.vertexBufferOffset()==(long)dc.base[li]*vertexSizes[li]&&draw.indexCount()==dc.count[li];
                }
                TerrainDrawCache.verified++;
                if(!ok){
                    TerrainDrawCache.disable("Cached draw differs from the live lookup for "+section.getSectionNode()+" "+layer);
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Re-checks every current flat record of the visible sections against the live mesh: origin, SOLID
     * and CUTOUT draws, group identity, translucent draw identity and (face_skip arena layout, {@code faces} non-null) the
     * stored classifications. On a mismatch the table is turned off.
     */
    private boolean verifyTable(List<SectionRenderDispatcher.RenderSection> visible,int from,int to,int[] table,FaceSkipMesh[] faces,int epoch,int[] vertexSizes,
                                SectionRenderDispatcher dispatcher){
        int size=visible.size();
        for(int k=from;k<to;k++){
            var section=visible.get(k%size);
            int at=SectionTable.lookup(table,section.index,epoch);
            if(at<0)continue;
            var mesh=section.getSectionMesh();
            var origin=section.getRenderOrigin();
            int flags=table[at+SectionTable.FLAGS];
            boolean originOk=table[at+SectionTable.OX]==origin.getX()&&table[at+SectionTable.OY]==origin.getY()&&table[at+SectionTable.OZ]==origin.getZ();
            if((flags&SectionTable.EMPTY)!=0){
                // An EMPTY record: the mesh draws nothing in any layer.
                boolean ok=originOk&&!mesh.hasRenderableLayers()&&!SectionTable.renderable(table,at);
                for(var layer:LAYERS)ok&=mesh.getSectionDraw(layer)==null;
                SectionTable.verified++;
                if(!ok){SectionTable.disable("empty record for section "+section.getSectionNode()+" disagreed with its live mesh");return false;}
                continue;
            }
            boolean ok=originOk&&mesh instanceof TerrainDrawCache.Owner&&mesh.hasRenderableLayers()==SectionTable.renderable(table,at);
            var translucent=mesh.getSectionDraw(ChunkSectionLayer.TRANSLUCENT);
            if((flags&SectionTable.HAS_T)==0)ok&=translucent==null;
            else if(ok){
                // The translucent row equals the live draw, its live slice and the key group's buffers.
                int[] td=SectionTable.tdata();int t=section.index*SectionTable.T_STRIDE;
                var slice=translucent==null||dispatcher==null?null:dispatcher.getRenderSectionSlice(mesh,ChunkSectionLayer.TRANSLUCENT);
                int tg=t+SectionTable.T_STRIDE<=td.length?td[t+SectionTable.T_GROUP]:-1;
                ok=translucent!=null&&translucent.hasCustomIndexBuffer()&&slice!=null&&slice.indexBuffer()!=null
                        &&translucent.indexCount()==td[t+SectionTable.T_COUNT]
                        &&td[t+SectionTable.T_FIRST]==slice.indexBufferOffset()/translucent.indexType().bytes
                        &&td[t+SectionTable.T_BASE]==slice.vertexBufferOffset()/vertexSizes[ChunkSectionLayer.TRANSLUCENT.ordinal()]
                        &&tg>=0&&tg<registry.size()&&registry.byId(tg).vertices==slice.vertexBuffer()&&registry.byId(tg).indices==slice.indexBuffer()
                        &&registry.byId(tg).indexType==translucent.indexType();
            }
            if(ok){
                var dc=((TerrainDrawCache.Owner)mesh).anneal$drawCache();
                for(int li=0;li<2&&ok;li++){
                    int n=table[at+SectionTable.LAYER0+3*li];
                    var draw=mesh.getSectionDraw(LAYERS[li]);
                    if(faces!=null&&SectionTable.face(faces,section.index,li)!=FaceSkip.eligible(mesh,li,n,vertexSizes[li])){ok=false;continue;}
                    if(n==0){ok=draw==null;continue;}
                    int g=table[at+SectionTable.LAYER0+3*li+2];
                    ok=draw!=null&&!draw.hasCustomIndexBuffer()&&draw.indexCount()==n&&(dc.known&(1<<li))!=0&&dc.count[li]==n
                            &&dc.base[li]==table[at+SectionTable.LAYER0+3*li+1]&&g>=0&&g<registry.size()&&registry.byId(g).vertices==dc.vertices[li];
                }
            }
            SectionTable.verified++;
            if(!ok){
                SectionTable.disable("record for section "+section.getSectionNode()+" disagreed with its live mesh");
                return false;
            }
        }
        return true;
    }

    /** Returns null when bounded identity auditing requires the caller's complete vanilla path.
     * {@code faceSkip} (nullable, option face_skip) may replace a SOLID/CUTOUT section's sequential
     * range with its order-preserving face list; every other decision is identical without it. */
    private static final java.util.function.ToIntFunction<Object> DENSE_INDEX=o->((SectionRenderDispatcher.RenderSection)o).index;

    /** Private native terrain entry plus unchanged translucent rows. */
    public ChunkSectionsToRender prepareNativeOwned(List<SectionRenderDispatcher.RenderSection> visible,
            SectionRenderDispatcher dispatcher,TextureManager textures,Matrix4fc view,
            boolean orderedTransparency,long fadeMillis){
        generation++;active.clear();grouping.clear();lastOrdered=null;
        if(generation%TerrainGroups.SWEEP_FRAMES==0)registry.sweep(generation);
        var memory=RenderSystem.getDevice().createCommandEncoder().transientMemory();
        var instances=memory.allocateGpuMapped(Math.max(24L,visible.size()*24L),16,GpuBuffer.USAGE_VERTEX);
        long instanceAddress=MemoryUtil.memAddress(instances.data());
        int instanceCount=0,totalDraws=1,largestIndexCount=6;
        int texelBytes=BindGroupLayouts.TERRAIN_VERTEX_TEXEL_FORMAT.blockSize();
        int faceTexels=ChunkSectionLayer.TRANSLUCENT.vertexBufferFaceSize()/texelBytes;
        long now=Util.getMillis();
        try {
            if(dispatcher!=null){
                dispatcher.lock();
                try {
                    for(var section:visible){
                        var mesh=section.getSectionMesh();
                        var draw=mesh.getSectionDraw(ChunkSectionLayer.TRANSLUCENT);
                        if(draw==null)continue;
                        var slice=dispatcher.getRenderSectionSlice(mesh,ChunkSectionLayer.TRANSLUCENT);
                        if(slice==null||(draw.hasCustomIndexBuffer()&&slice.indexBuffer()==null))continue;
                        var indices=draw.hasCustomIndexBuffer()?slice.indexBuffer():null;
                        var type=draw.hasCustomIndexBuffer()?draw.indexType():null;
                        if(type==null)largestIndexCount=Math.max(largestIndexCount,draw.indexCount());
                        int instance=instanceCount++;
                        long at=instanceAddress+instance*24L;
                        var origin=section.getRenderOrigin();
                        int startTexel=Math.toIntExact(Long.divideUnsigned(slice.vertexBufferOffset(),texelBytes));
                        int bakedTexel=startTexel+(draw.indexCount()/6)*faceTexels;
                        MemoryUtil.memPutInt(at,origin.getX());
                        MemoryUtil.memPutInt(at+4,origin.getY());
                        MemoryUtil.memPutInt(at+8,origin.getZ());
                        MemoryUtil.memPutFloat(at+12,section.getVisibility(now,fadeMillis));
                        MemoryUtil.memPutInt(at+16,startTexel);
                        MemoryUtil.memPutInt(at+20,bakedTexel);
                        Group key=registry.lookup(slice.vertexBuffer(),indices,type,ChunkSectionLayer.TRANSLUCENT);
                        if(!translucentStep(key,draw.indexCount(),
                                type==null?0:Math.toIntExact(slice.indexBufferOffset()/type.bytes),
                                0,instance,orderedTransparency))
                            throw new IllegalStateException("Native terrain translucent grouping rejected");
                        totalDraws++;
                    }
                }finally{dispatcher.unlock();}
            }
            if(instanceCount==0)MemoryUtil.memSet(instanceAddress,0,24);
        }finally{instances.close();grouping.clear();}
        var commands=memory.allocateGpuMapped(totalDraws*20L,4,GpuBuffer.USAGE_INDIRECT_PARAMETERS);
        var dummy=memory.allocateGpuMapped(160,16,GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER);
        MemoryUtil.memSet(MemoryUtil.memAddress(dummy.data()),0,160);dummy.close();
        long address=MemoryUtil.memAddress(commands.data());
        MemoryUtil.memPutInt(address,6);MemoryUtil.memPutInt(address+4,1);
        MemoryUtil.memPutInt(address+8,0);MemoryUtil.memPutInt(address+12,0);MemoryUtil.memPutInt(address+16,0);
        var groups=new EnumMap<ChunkSectionLayer,List<ChunkSectionsToRender.GpuMultiDrawIndexedIndirect>>(ChunkSectionLayer.class);
        for(var layer:LAYERS)groups.put(layer,new ArrayList<>());
        var allocation=commands.slice();
        groups.get(ChunkSectionLayer.SOLID).add(new ChunkSectionsToRender.GpuMultiDrawIndexedIndirect(
                dummy.slice(),null,null,allocation.buffer().slice(allocation.offset(),20),1));
        long offset=20;
        var translucent=groups.get(ChunkSectionLayer.TRANSLUCENT);
        for(int n=0;n<active.size();n++){
            Group group=active.get(orderedTransparency?active.size()-1-n:n);
            offset=group.emit(orderedTransparency,address,offset,allocation,translucent);
        }
        commands.close();
        var atlas=textures.getTexture(TextureAtlas.LOCATION_BLOCKS).textureView();
        var terrain=RenderSystem.getDynamicUniforms().writeTerrainTransform(view,atlas.getWidth(0),atlas.getHeight(0));
        RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS).requestIndexCount(largestIndexCount);
        return new ChunkSectionsToRender.DrawIndirect(terrain,groups,largestIndexCount,instances.slice());
    }

    public ChunkSectionsToRender prepare(List<SectionRenderDispatcher.RenderSection> visible,
            SectionRenderDispatcher dispatcher,TextureManager textures,Matrix4fc view,
            boolean orderedTransparency,long fadeMillis,FaceSkip.Frame faceSkip){
        generation++;active.clear();grouping.clear();
        // Buffers close on unload and compaction. Groups of closed buffers leave one by one so flat records survive;
        // prepare_evict_groups off: everything is dropped every 512 frames, as before.
        if(MetalMetrics.prepareEvictGroups){if(generation%TerrainGroups.SWEEP_FRAMES==0)registry.sweep(generation);}
        else if(generation%512==0)registry.clear();
        // Cached SOLID/CUTOUT draw records (TerrainDrawCache).
        boolean drawCache=MetalMetrics.terrainDrawCache&&!TerrainDrawCache.disabled;
        // Occluder selection for OcclusionCulling: nearby sections' sequential SOLID draws, in vanilla order.
        boolean occlusion=OcclusionCulling.begin();
        int[] vertexSizes=vertexSizes();
        var memory=RenderSystem.getDevice().createCommandEncoder().transientMemory();
        var instanceAllocation=memory.allocateGpuMapped(Math.max(16L,visible.size()*16L),16,GpuBuffer.USAGE_VERTEX);
        int instanceCount=0,largestIndexCount=0,totalDraws=0;
        long instanceAddress=MemoryUtil.memAddress(instanceAllocation.data());
        long now=Util.getMillis();
        lastOrdered=null;
        if(dispatcher!=null){
            dispatcher.lock();
            try {
                // Verification of cached records: a rotating slice of the visible sections every frame (each one about
                // every VERIFY_SLICES frames), or with incremental_verify off all of them every VERIFY_INTERVAL frames.
                int visibleCount=visible.size(),verifyFrom=0,verifyTo=0;
                if(MetalMetrics.incrementalVerify){
                    if(visibleCount>0){
                        int slice=Math.min(visibleCount,Math.max(8,(visibleCount+TerrainDrawCache.VERIFY_SLICES-1)/TerrainDrawCache.VERIFY_SLICES));
                        verifyFrom=Math.floorMod(verifyCursor,visibleCount);verifyTo=verifyFrom+slice;verifyCursor=verifyFrom+slice;
                    }
                }else if(generation%TerrainDrawCache.VERIFY_INTERVAL==0)verifyTo=visibleCount;
                if(drawCache&&verifyTo>verifyFrom&&!verifyDrawCache(visible,verifyFrom,verifyTo,dispatcher,vertexSizes))return null;
                // face_skip arena layout: every sequential SOLID/CUTOUT row reads this one index buffer (FaceSkipArena).
                GpuBuffer arena=faceSkip==null?null:faceSkip.arenaBuffer;
                // Flat records (SectionTable): cached path with face_skip only in the arena layout,
                // whose records carry the face classifications in a side array.
                int[] table=drawCache&&(faceSkip==null||arena!=null)&&SectionTable.enabled()?SectionTable.table():null;
                FaceSkipMesh[] faceTable=table==null?null:SectionTable.faces();   // non-null in the arena layout only
                if(table!=null&&faceTable!=null&&!SectionTable.covers(faceTable,table))faceTable=null;
                if(arena!=null&&faceTable==null)table=null;
                int epoch=(int)registry.epoch;
                if(table!=null&&verifyTo>verifyFrom&&!verifyTable(visible,verifyFrom,verifyTo,table,faceTable,epoch,vertexSizes,dispatcher))table=null;
                // face_decisions rows (arena layout): answer the face decision from one row; the rotating slice rebuilds
                // and compares the rows of its records every frame (a mismatch turns them off).
                int[] tdata=table==null?null:SectionTable.tdata();
                if(tdata!=null&&!SectionTable.coversT(tdata,table)){tdata=null;table=null;}
                int[] decisions=arena!=null&&table!=null&&faceTable!=null&&FaceDecisions.enabled()?SectionTable.decisions():null;
                if(decisions!=null&&decisions.length<table.length/SectionTable.STRIDE*2*FaceDecisions.STRIDE)decisions=null;
                if(decisions!=null&&verifyTo>verifyFrom){
                    int size=visible.size();
                    for(int k=verifyFrom;k<verifyTo&&decisions!=null;k++)
                        if(!FaceDecisions.verifyRecord(decisions,table,faceTable,visible.get(k%size).index))decisions=null;
                }
                // dense_walk: iterate a dense copy of the visible list (VisibleSections), so a flat-record hit never loads the
                // RenderSection; the copy is checked against the list on the verification slice.
                var dense=VisibleSections.dense(visible,DENSE_INDEX);
                if(dense!=null&&verifyTo>verifyFrom){
                    int n=VisibleSections.count(dense);
                    if(n!=visible.size())dense=null;
                    else for(int k=verifyFrom;k<verifyTo;k++){int kk=k%n;
                        if(VisibleSections.section(dense,kk)!=visible.get(kk)){VisibleSections.denseMismatch("position "+kk);dense=null;break;}}
                }
                int walkCount=dense==null?visible.size():VisibleSections.count(dense);
                for(int walk=0;walk<walkCount;walk++){
                    SectionRenderDispatcher.RenderSection section=dense==null?visible.get(walk):null;
                    int sectionIndex=dense==null?section.index:VisibleSections.index(dense,walk);
                    if(table!=null){
                        int at=SectionTable.lookup(table,sectionIndex,epoch);
                        if(at>=0){
                            // face_decisions: this section's local eye (float) and the near-plane depth of its cube.
                            boolean decided=false;float lx=0,ly=0,lz=0;double cube=0;
                            if(decisions!=null){
                                double dx=faceSkip.view.eyeX()-table[at+SectionTable.OX],dy=faceSkip.view.eyeY()-table[at+SectionTable.OY],dz=faceSkip.view.eyeZ()-table[at+SectionTable.OZ];
                                if(Math.abs(dx)<FaceDecisions.LOCAL_LIMIT&&Math.abs(dy)<FaceDecisions.LOCAL_LIMIT&&Math.abs(dz)<FaceDecisions.LOCAL_LIMIT){
                                    decided=true;lx=(float)dx;ly=(float)dy;lz=(float)dz;
                                    cube=faceSkip.cubeDepth(table[at+SectionTable.OX],table[at+SectionTable.OY],table[at+SectionTable.OZ]);
                                }
                            }
                            // The cached path's exact steps for SOLID then CUTOUT, from one record.
                            int instance=-1;
                            for(int li=0;li<2;li++){
                                int n=table[at+SectionTable.LAYER0+3*li];
                                if(n==0)continue;
                                if(instance<0){
                                    instance=instanceCount++;long p=instanceAddress+instance*16L;
                                    MemoryUtil.memPutInt(p,table[at+SectionTable.OX]);MemoryUtil.memPutInt(p+4,table[at+SectionTable.OY]);MemoryUtil.memPutInt(p+8,table[at+SectionTable.OZ]);
                                    MemoryUtil.memPutFloat(p+12,fadeMillis==0?1.0F:(section!=null?section:(SectionRenderDispatcher.RenderSection)VisibleSections.section(dense,walk)).getVisibility(now,fadeMillis));
                                }
                                var layer=LAYERS[li];
                                Group g=registry.byId(table[at+SectionTable.LAYER0+3*li+2]);
                                if(g.generation!=generation){
                                    // A current record never names a closed buffer (TerrainGroups); if one does, decline the frame.
                                    if(g.closed()){SectionTable.disable("record for section index "+sectionIndex+" names a closed buffer");return null;}
                                    if(!grouping.admit(g.vertices,null,null,layer,false))return null;
                                    g.activate(generation);active.add(g);
                                }
                                int base=table[at+SectionTable.LAYER0+3*li+1];
                                if(n>largestIndexCount)largestIndexCount=n;
                                if(arena!=null){
                                    // The cached path's face decision, from the classification stored with the record.
                                    if(decided?g.addArenaDecided(faceSkip,arena,decisions,faceTable,sectionIndex,li,lx,ly,lz,cube,
                                                table[at+SectionTable.OX],table[at+SectionTable.OY],table[at+SectionTable.OZ],n,base,instance)
                                            :g.addArena(faceSkip,arena,SectionTable.face(faceTable,sectionIndex,li),
                                            table[at+SectionTable.OX],table[at+SectionTable.OY],table[at+SectionTable.OZ],n,base,instance))totalDraws++;
                                }else{g.add(n,0,base,instance);totalDraws++;}
                                TerrainDrawCache.hits++;SectionTable.hits++;
                                if(occlusion&&li==0)OcclusionCulling.solid(instance,table[at+SectionTable.OX],table[at+SectionTable.OY],table[at+SectionTable.OZ],g.vertices,base,n);
                            }
                            int flags=table[at+SectionTable.FLAGS];
                            if((flags&SectionTable.HAS_T)!=0){
                                // flat_translucent: the slow path's exact translucent step, from the record's row.
                                int k=sectionIndex*SectionTable.T_STRIDE;
                                if(tdata==null||k+SectionTable.T_STRIDE>tdata.length){SectionTable.disable("translucent row outside its array");return null;}
                                if(instance<0){
                                    instance=instanceCount++;long p=instanceAddress+instance*16L;
                                    MemoryUtil.memPutInt(p,table[at+SectionTable.OX]);MemoryUtil.memPutInt(p+4,table[at+SectionTable.OY]);MemoryUtil.memPutInt(p+8,table[at+SectionTable.OZ]);
                                    MemoryUtil.memPutFloat(p+12,fadeMillis==0?1.0F:(section!=null?section:(SectionRenderDispatcher.RenderSection)VisibleSections.section(dense,walk)).getVisibility(now,fadeMillis));
                                }
                                Group kg=registry.byId(tdata[k+SectionTable.T_GROUP]);
                                if(kg.closed()){SectionTable.disable("translucent record for section index "+sectionIndex+" names a closed buffer");return null;}
                                if(!translucentStep(kg,tdata[k+SectionTable.T_COUNT],tdata[k+SectionTable.T_FIRST],tdata[k+SectionTable.T_BASE],instance,orderedTransparency))return null;
                                totalDraws++;SectionTable.translucentHits++;
                            }else if((flags&SectionTable.EMPTY)!=0)SectionTable.emptyHits++;
                            continue;
                        }
                    }
                    if(section==null)section=(SectionRenderDispatcher.RenderSection)VisibleSections.section(dense,walk);
                    int version=table!=null?SectionTable.version(table,section.index):-1;   // before reading the mesh
                    var mesh=section.getSectionMesh();int instance=-1;
                    TerrainDrawCache dc=drawCache&&mesh instanceof TerrainDrawCache.Owner owner
                            ?owner.anneal$drawCache():null;
                    // flat_translucent: the translucent row this section emitted (custom index buffer only).
                    boolean tEmitted=false;int tCount=0,tFirst=0,tBase=0;GpuBuffer tVertices=null,tIndices=null;IndexType tType=null;
                    for(var layer:LAYERS){
                        int li=layer.ordinal();
                        if(dc!=null&&(dc.known&(1<<li))!=0){
                            // Cached: the same command, group and order the lookups below would produce.
                            int n=dc.count[li];
                            if(n==0)continue;
                            if(instance<0){
                                instance=instanceCount++;long p=instanceAddress+instance*16L;var origin=section.getRenderOrigin();
                                MemoryUtil.memPutInt(p,origin.getX());MemoryUtil.memPutInt(p+4,origin.getY());MemoryUtil.memPutInt(p+8,origin.getZ());
                                MemoryUtil.memPutFloat(p+12,section.getVisibility(now,fadeMillis));
                            }
                            Group g=registry.cached(dc,li,layer);
                            if(g.generation!=generation){
                                if(g.closed()){
                                    TerrainDrawCache.disable("Cached draw names a closed buffer for "+section.getSectionNode()+" "+layer);
                                    return null;
                                }
                                if(!grouping.admit(g.vertices,null,null,layer,false))return null;
                                g.activate(generation);active.add(g);
                            }
                            // face_skip: the same list decision as the uncached path below.
                            FaceSkipMesh faces=faceSkip==null?null:FaceSkip.eligible(mesh,li,n,vertexSizes[li]);
                            if(arena!=null){
                                if(n>largestIndexCount)largestIndexCount=n;
                                var origin=section.getRenderOrigin();
                                if(g.addArena(faceSkip,arena,faces,origin.getX(),origin.getY(),origin.getZ(),n,dc.base[li],instance))totalDraws++;
                            }else{
                                if(n>largestIndexCount)largestIndexCount=n;
                                g.add(n,0,dc.base[li],instance);totalDraws++;
                            }
                            TerrainDrawCache.hits++;
                            if(occlusion&&layer==ChunkSectionLayer.SOLID){var origin=section.getRenderOrigin();
                                OcclusionCulling.solid(instance,origin.getX(),origin.getY(),origin.getZ(),dc.vertices[li],dc.base[li],n);}
                            continue;
                        }
                        var draw=mesh.getSectionDraw(layer);
                        if(draw==null){if(dc!=null&&!layer.translucent())dc.none(li);continue;}
                        var slice=dispatcher.getRenderSectionSlice(mesh,layer);
                        if(slice==null||(draw.hasCustomIndexBuffer()&&slice.indexBuffer()==null))continue;
                        if(instance<0){
                            instance=instanceCount++;long p=instanceAddress+instance*16L;var origin=section.getRenderOrigin();
                            MemoryUtil.memPutInt(p,origin.getX());MemoryUtil.memPutInt(p+4,origin.getY());MemoryUtil.memPutInt(p+8,origin.getZ());
                            MemoryUtil.memPutFloat(p+12,section.getVisibility(now,fadeMillis));
                        }
                        GpuBuffer vertices=slice.vertexBuffer(),indices=draw.hasCustomIndexBuffer()?slice.indexBuffer():null;
                        IndexType type=draw.hasCustomIndexBuffer()?draw.indexType():null;
                        if(!grouping.admit(vertices,indices,type,layer,orderedTransparency&&layer.translucent()))return null;
                        int first=type==null?0:Math.toIntExact(slice.indexBufferOffset()/type.bytes);
                        int vertexSize=vertexSizes[li];
                        int base=Math.toIntExact(slice.vertexBufferOffset()/vertexSize);
                        if(dc!=null&&type==null&&!layer.translucent())dc.fill(li,vertices,base,draw.indexCount());
                        if(occlusion&&type==null&&layer==ChunkSectionLayer.SOLID){var origin=section.getRenderOrigin();
                            OcclusionCulling.solid(instance,origin.getX(),origin.getY(),origin.getZ(),vertices,base,draw.indexCount());}
                        // face_skip: only ever replaces a sequential SOLID/CUTOUT range by the same
                        // quads minus provably culled ones, in the same group and row position.
                        boolean faceLayer=type==null&&!layer.translucent();
                        FaceSkipMesh faces=faceSkip!=null&&faceLayer?FaceSkip.eligible(mesh,li,draw.indexCount(),vertexSize):null;
                        if(type==null)largestIndexCount=Math.max(largestIndexCount,draw.indexCount());
                        Group g;
                        if(orderedTransparency&&layer.translucent()){
                            if(lastOrdered==null||!lastOrdered.matches(vertices,indices,type,layer)){
                                lastOrdered=orderedGroup(vertices,indices,type,layer);active.add(lastOrdered);
                            }
                            g=lastOrdered;
                        }else g=group(vertices,indices,type,layer);
                        if(arena!=null&&faceLayer){
                            var origin=section.getRenderOrigin();
                            if(g.addArena(faceSkip,arena,faces,origin.getX(),origin.getY(),origin.getZ(),draw.indexCount(),base,instance))totalDraws++;
                        }
                        else{g.add(draw.indexCount(),first,base,instance);totalDraws++;
                            if(layer.translucent()&&type!=null){tEmitted=true;tCount=draw.indexCount();tFirst=first;tBase=base;tVertices=vertices;tIndices=indices;tType=type;}}
                    }
                    var translucentDraw=table!=null&&dc!=null&&(dc.known&3)==3?mesh.getSectionDraw(ChunkSectionLayer.TRANSLUCENT):null;
                    boolean fillTranslucent=translucentDraw!=null&&tEmitted&&SectionTable.flatTranslucent()&&translucentDraw.indexCount()==tCount;
                    if(table!=null&&dc!=null&&(dc.known&3)==3&&(translucentDraw==null||fillTranslucent)){
                        var origin=section.getRenderOrigin();
                        int g0=dc.count[0]>0?registry.lookup(dc.vertices[0],null,null,LAYERS[0]).id:-1;
                        int g1=dc.count[1]>0?registry.lookup(dc.vertices[1],null,null,LAYERS[1]).id:-1;
                        // Arena layout: the classifications go with the record (the same rule as the paths above).
                        FaceSkipMesh f0=faceTable==null?null:FaceSkip.eligible(mesh,0,dc.count[0],vertexSizes[0]);
                        FaceSkipMesh f1=faceTable==null?null:FaceSkip.eligible(mesh,1,dc.count[1],vertexSizes[1]);
                        int tGroup=fillTranslucent?registry.lookup(tVertices,tIndices,tType,ChunkSectionLayer.TRANSLUCENT).id:-1;
                        SectionTable.fill(table,faceTable,section.index,version,epoch,origin.getX(),origin.getY(),origin.getZ(),
                                dc.count[0],dc.base[0],g0,dc.count[1],dc.base[1],g1,f0,f1,
                                fillTranslucent?SectionTable.HAS_T:0,tCount,tFirst,tBase,tGroup);
                    }else if(table!=null&&SectionTable.flatTranslucent()
                            &&(mesh==net.minecraft.client.renderer.chunk.CompiledSectionMesh.EMPTY||mesh==net.minecraft.client.renderer.chunk.CompiledSectionMesh.UNCOMPILED)){
                        // A mesh without any draw: an EMPTY record (emits nothing), so the walk skips the mesh read.
                        var origin=section.getRenderOrigin();
                        SectionTable.fill(table,faceTable,section.index,version,epoch,origin.getX(),origin.getY(),origin.getZ(),
                                0,0,-1,0,0,-1,null,null,SectionTable.EMPTY,0,0,0,-1);
                    }
                }
            }finally{dispatcher.unlock();instanceAllocation.close();grouping.clear();}
        }else instanceAllocation.close();
        // Lists built now become drawable next frame; their uploads happen after this frame's draws.
        if(faceSkip!=null)faceSkip.build();
        var commandAllocation=memory.allocateGpuMapped(Math.max(20L,totalDraws*20L),4,GpuBuffer.USAGE_INDIRECT_PARAMETERS);
        long address=MemoryUtil.memAddress(commandAllocation.data()),offset=0;
        var groups=new EnumMap<ChunkSectionLayer,List<ChunkSectionsToRender.GpuMultiDrawIndexedIndirect>>(ChunkSectionLayer.class);
        var commandSlices=commandAllocation.slice();
        for(var layer:LAYERS)groups.put(layer,new ArrayList<>());
        for(var layer:LAYERS){
            var result=groups.get(layer);
            boolean reverse=orderedTransparency&&layer.translucent();
            for(int n=0;n<active.size();n++){
                Group g=active.get(reverse?active.size()-1-n:n);if(g.layer!=layer)continue;
                // Same rows in the same order; consecutive rows sharing an index buffer form one draw (with the face_skip
                // arena, every row of a SOLID/CUTOUT group shares it: one draw, as without face_skip).
                offset=g.emit(reverse,address,offset,commandSlices,result);
            }
        }
        commandAllocation.close();
        var sections=instanceAllocation.slice();
        var atlas=textures.getTexture(TextureAtlas.LOCATION_BLOCKS).textureView();
        var terrain=RenderSystem.getDynamicUniforms().writeTerrainTransform(view,atlas.getWidth(0),atlas.getHeight(0));
        if(largestIndexCount>0)RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS).requestIndexCount(largestIndexCount);
        var prepared=new ChunkSectionsToRender.DrawIndirect(terrain,groups,largestIndexCount,sections);
        if(occlusion)OcclusionCulling.end(prepared,terrain,sections,instanceCount);
        return prepared;
    }
}
