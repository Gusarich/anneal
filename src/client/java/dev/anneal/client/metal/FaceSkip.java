package dev.anneal.client.metal;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.StagingBuffer;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryUtil;

/** Omits provably back-facing SOLID/CUTOUT quads in the original terrain path, preserving draw order.
 *
 * <p>Each compiled section layer is classified once on its compile worker
 * ({@link FaceSkipGeometry#classify}). On the render thread a section draws either its original
 * sequential range or a cached index list that is the original QUADS index stream with omitted
 * quads removed (never reordered). Lists are rebuilt under a per-frame quad budget when the eye
 * leaves the region in which they are provably exact, and are uploaded only at the end of the
 * frame, after every draw that can reference an older list has been encoded; replaced and
 * released allocations are therefore never rewritten before their last reader. When anything is
 * uncertain the complete original range is drawn.
 *
 * <p>{@link FaceSkipArena} holds one 32-bit index buffer: its prefix is the sequential pattern and its remaining
 * ranges hold lists. A group can use one buffer while preserving every row's order; original ranges beyond the
 * prefix keep vanilla's buffer. Flat records and GPU ICBs use the same index source. */
public final class FaceSkip {
    private FaceSkip(){}

    /** Mixin view of CompiledSectionMesh. */
    public interface Owner {
        FaceSkipMesh anneal$faceSkip(int layerOrdinal);
    }

    static volatile boolean enabled;
    /** True when face_skip followed the default rule (no key in the options). */
    static boolean defaultRule;
    static final int budgetQuads=1<<16;
    static final double epsilonPx=FaceSkipGeometry.EPSILON_PX;
    static final long arenaBytes=256L<<20;
    public static boolean enabled(){return enabled;}
    /** Runtime switch for using face lists (classification continues while the option is on), for A/B checks. */
    private static volatile boolean active=true;
    public static boolean active(){return enabled&&active;}
    public static void setActive(boolean on){active=on;}
    /** Parses the feature switch. Constants bound storage, rebuild work and vertex error. */
    static void configure(com.google.gson.JsonObject json,boolean fastTerrain){
        boolean explicit=json.has("face_skip");
        boolean on=explicit?MetalBackend.flag(json,"face_skip",false):fastTerrain;
        defaultRule=!explicit;
        if(on&&!fastTerrain)throw new IllegalArgumentException("face_skip requires fast_terrain");
        enabled=on;
    }

    /** The classification a sequential SOLID/CUTOUT draw of {@code indexCount} indices from section mesh {@code mesh}
     * may use, or null. One rule for the uncached, cached and flat-record paths (and their verification). */
    static FaceSkipMesh eligible(Object mesh,int layerOrdinal,long indexCount,int vertexSize){
        if(vertexSize!=FaceSkipGeometry.VERTEX_BYTES||!(mesh instanceof Owner owner))return null;
        var faces=owner.anneal$faceSkip(layerOrdinal);
        return faces!=null&&faces.quads*6L==indexCount?faces:null;
    }

    // ---------------------------------------------------------------------------------------
    // Classification hook (compile worker)

    /** Classifies one finished SOLID/CUTOUT layer mesh, or returns null when ineligible. */
    public static FaceSkipMesh classify(MeshData mesh){
        if(!enabled||mesh==null||mesh.indexBuffer()!=null)return null;
        var state=mesh.drawState();
        if(state.primitiveTopology()!=PrimitiveTopology.QUADS||state.format().getVertexSize()!=FaceSkipGeometry.VERTEX_BYTES)return null;
        if(state.indexCount()!=state.vertexCount()/4*6)return null;
        ByteBuffer vertices=mesh.vertexBuffer();
        if(vertices==null||!vertices.isDirect()||vertices.remaining()<(long)state.vertexCount()*FaceSkipGeometry.VERTEX_BYTES)return null;
        return FaceSkipGeometry.classify(MemoryUtil.memAddress(vertices),state.vertexCount());
    }

    /** Called when the owning mesh closes, from any thread. */
    public static void release(FaceSkipMesh mesh){
        if(mesh==null||mesh.closed)return;
        mesh.closed=true;closed.add(mesh);
    }

    // ---------------------------------------------------------------------------------------
    // Projection capture (render thread, GameRenderer.renderLevel)

    private static final Matrix4f capturedProjection=new Matrix4f();
    private static boolean captured;
    private static Object capturedSlice;
    private static int capturedWidth,capturedHeight;
    public static void captureProjection(Matrix4fc projection,int width,int height){
        if(!enabled)return;
        capturedProjection.set(projection);captured=true;capturedSlice=null;capturedWidth=width;capturedHeight=height;
    }
    public static void captureProjectionSlice(Object slice){if(enabled&&captured)capturedSlice=slice;}

    // ---------------------------------------------------------------------------------------
    // Per-frame state (render thread)

    /** A list must fit the staging buffer with room to spare (8 MiB staging). */
    static final long MAX_LIST_BYTES=4L<<20;
    /** Arena layout storage (created by the first face_skip frame). */
    private static FaceSkipArena arena;
    private static boolean arenaFailed;
    private static RuntimeException arenaFailure;
    private static String noticeFailure = "";
    private static StagingBuffer staging;
    private static long epoch=1;
    static long epoch(){return epoch;}
    /** The arena's index buffer, or null (face_decisions rows name it). */
    static GpuBuffer arenaBuffer(){var a=arena;return a==null?null:a.buffer;}
    private static final ArrayDeque<FaceSkipMesh> queue=new ArrayDeque<>();
    private static final ArrayDeque<FaceSkipMesh> freeAtUpload=new ArrayDeque<>();
    private static final ConcurrentLinkedQueue<FaceSkipMesh> closed=new ConcurrentLinkedQueue<>();
    /** face_skip_worker: results the staging buffer could not take yet (render thread, in order). */
    private static final ArrayDeque<FaceListWorker.Result> pending=new ArrayDeque<>();
    /** Quads handed to the worker and not yet drained (render thread; zeroed by reset). */
    private static long inFlightQuads;
    /** Test hook: the executor used when face_skip_worker is on (null: the real thread). */
    static FaceListWorker.Executor executorOverride;
    static long workerBuilds,workerDiscarded,pendingPeak;
    // Lifetime counters for diagnostics.
    static long framesActive,framesDeclined,listDraws,originalDraws,quadsOmitted,quadsDrawnFromLists,builds,buildQuads,stagingFull;

    /** Facing context for one prepared frame, or null (draw everything originally). Consumes the
     * projection captured by this frame's renderLevel. */
    public static Frame frame(Matrix4fc rawProjection,Matrix4fc modelView,double cameraX,double cameraY,double cameraZ,boolean wireframe){
        if(!enabled)return null;
        boolean have=captured;captured=false;
        Object slice=capturedSlice;capturedSlice=null;
        if(!have||wireframe||slice==null||slice!=RenderSystem.getProjectionMatrixBuffer()){framesDeclined++;return null;}
        var view=FaceSkipGeometry.view(capturedProjection,rawProjection,modelView,cameraX,cameraY,cameraZ,capturedWidth,capturedHeight);
        if(view==null){framesDeclined++;return null;}
        if(arena==null){
            if(arenaFailed){framesDeclined++;return null;}
            var device=RenderSystem.getDevice();
            try{arena=FaceSkipArena.create(device,arenaBytes);}
            catch(RuntimeException failure){
                framesDeclined++;failArena(failure);
                return null;
            }
            if(staging==null)staging=StagingBuffer.create("Anneal face lists",device,8<<20);
        }
        framesActive++;
        return new Frame(view,epoch,epsilonPx,arena.buffer,framesActive);
    }

    static void failArena(RuntimeException failure){
        arenaFailed=true;
        if(arenaFailure!=null)return;
        arenaFailure=failure;
        try{dev.anneal.client.support.Notices.warn("face-skip-arena", "Back-face skipping is off for this session", failure.toString());}
        catch(RuntimeException|LinkageError reporting){noticeFailure=reporting.toString();if(reporting!=failure)failure.addSuppressed(reporting);}
        dev.anneal.client.AnnealClient.LOGGER.error("Anneal face_skip arena of {} MiB could not be created; face_skip draws nothing differently this session",arenaBytes>>20,failure);
    }

    /** One frame's decisions. {@link #use} writes the chosen list into the public fields. */
    public static final class Frame {
        final FaceSkipGeometry.View view;
        final long epoch;
        final double epsilonPx;
        /** Face_skip frame number (for the arena's eviction of lists not drawn lately). */
        final long number;
        private final double[] margins=new double[FaceSkipGeometry.TAU_CAP.length];
        private final FaceSkipGeometry.Built built=new FaceSkipGeometry.Built();
        /** The one index buffer of SOLID/CUTOUT rows covered by the arena prefix. */
        public final GpuBuffer arenaBuffer;
        public GpuBuffer indexBuffer;
        public IndexType indexType;
        public int firstIndex;
        Frame(FaceSkipGeometry.View view,long epoch,double epsilonPx,GpuBuffer arenaBuffer,long number){
            this.view=view;this.epoch=epoch;this.epsilonPx=epsilonPx;this.arenaBuffer=arenaBuffer;this.number=number;
        }

        /** Returns -1 to draw the original range, otherwise the index count of the list now in
         * {@link #indexBuffer}/{@link #indexType}/{@link #firstIndex} (0: every quad omitted). */
        public int use(FaceSkipMesh mesh,int originX,int originY,int originZ){
            if(mesh.closed)return -1;
            mesh.lastUse=number;
            mesh.originX=originX;mesh.originY=originY;mesh.originZ=originZ;
            var list=mesh.current;
            if(list!=null&&list.admits(epoch,originX,originY,originZ,view.eyeX(),view.eyeY(),view.eyeZ(),view.focal(),view.cornerTangent(),epsilonPx)){
                if(list.omitted==0){originalDraws++;return -1;}
                if(FaceSkipGeometry.minDepth(view,mesh,originX,originY,originZ)<FaceSkipGeometry.W_MIN){originalDraws++;return -1;}
                if(list.indexCount>0){
                    if(mesh.listBuffer==null||mesh.listBuffer.isClosed()){originalDraws++;return -1;}
                    indexBuffer=mesh.listBuffer;
                    indexType=IndexType.INT;
                    if(mesh.listOffset%indexType.bytes!=0){originalDraws++;return -1;}
                    firstIndex=Math.toIntExact(mesh.listOffset/indexType.bytes);
                }
                listDraws++;quadsOmitted+=list.omitted;quadsDrawnFromLists+=list.indexCount/6;
                return list.indexCount;
            }
            // A queue flag from before a reset() is stale: that queue was discarded.
            if((!mesh.queued||mesh.queuedEpoch!=epoch)&&(mesh.staged==null||mesh.stagedEpoch!=epoch)){
                mesh.queued=true;mesh.queuedEpoch=epoch;mesh.staged=null;queue.add(mesh);
            }
            originalDraws++;
            return -1;
        }

        /**
         * face_decisions: the cached decision of the row at {@code at}, or {@link FaceDecisions#UNKNOWN} (then call
         * {@link #use}). {@code lx, ly, lz}: this frame's eye minus the record origin, as floats; {@code cubeDepth}: the
         * view depth of the section cube [o-1, o+17]^3 ({@link #cubeDepth}). Answers only where {@link #use} would give
         * the same result.
         */
        public int decide(int[] d,int at,float lx,float ly,float lz,double cubeDepth){
            int state=d[at+FaceDecisions.STATE];
            if(state==FaceDecisions.UNCLASSIFIED)return -1;
            if(state==FaceDecisions.NONE||d[at+FaceDecisions.EPOCH]!=(int)epoch){FaceDecisions.unknown++;return FaceDecisions.UNKNOWN;}
            if(!(view.focal()>=Float.intBitsToFloat(d[at+FaceDecisions.FOCAL]))||!(view.cornerTangent()<=Float.intBitsToFloat(d[at+FaceDecisions.CORNER]))
                    ||!(epsilonPx<=Float.intBitsToFloat(d[at+FaceDecisions.EPS]))){FaceDecisions.unknown++;return FaceDecisions.UNKNOWN;}
            if(!(lx>=Float.intBitsToFloat(d[at+FaceDecisions.LO_X])&&lx<=Float.intBitsToFloat(d[at+FaceDecisions.HI_X])
                    &&ly>=Float.intBitsToFloat(d[at+FaceDecisions.LO_Y])&&ly<=Float.intBitsToFloat(d[at+FaceDecisions.HI_Y])
                    &&lz>=Float.intBitsToFloat(d[at+FaceDecisions.LO_Z])&&lz<=Float.intBitsToFloat(d[at+FaceDecisions.HI_Z]))){FaceDecisions.unknown++;return FaceDecisions.UNKNOWN;}
            if(state==FaceDecisions.KEEP){d[at+FaceDecisions.LAST_USE]=(int)number;originalDraws++;FaceDecisions.hits++;return -1;}
            if(!(cubeDepth>=FaceSkipGeometry.W_MIN+1e-6)){FaceDecisions.unknown++;return FaceDecisions.UNKNOWN;}
            d[at+FaceDecisions.LAST_USE]=(int)number;
            FaceDecisions.hits++;
            listDraws++;quadsOmitted+=d[at+FaceDecisions.OMITTED];
            if(state==FaceDecisions.OMIT_ALL)return 0;
            int count=d[at+FaceDecisions.COUNT];
            indexBuffer=arenaBuffer;indexType=IndexType.INT;firstIndex=d[at+FaceDecisions.FIRST];
            quadsDrawnFromLists+=count/6;
            return count;
        }

        /** Minimum view depth of the cube [o-1, o+17]^3 (contains every section mesh's bounds; see FaceSkipGeometry.minDepth). */
        public double cubeDepth(int ox,int oy,int oz){
            double fx=view.forwardX(),fy=view.forwardY(),fz=view.forwardZ();
            double x=(fx>=0?ox+(double)-1f:ox+(double)17f)-view.eyeX();
            double y=(fy>=0?oy+(double)-1f:oy+(double)17f)-view.eyeY();
            double z=(fz>=0?oz+(double)-1f:oz+(double)17f)-view.eyeZ();
            return fx*x+fy*y+fz*z;
        }

        /** Builds queued lists under the quad budget; stages GPU copies for {@link #upload}. */
        public void build(){
            if(arena==null||arena.buffer!=arenaBuffer)return;   // storage was reset after this frame began
            var executor=FaceListWorker.enabled()?(executorOverride!=null?executorOverride:FaceListWorker.thread()):null;
            int budget=budgetQuads;FaceSkipMesh mesh;
            if(executor!=null){
                // Hand-over only: the render thread never waits for the worker (offer, never put).
                long cap=4L*budgetQuads;
                if(!pending.isEmpty())return;   // staging is full: hand nothing more over until it drains
                while(budget>0&&(mesh=queue.peek())!=null){
                    if(mesh.closed){queue.poll();mesh.queued=false;continue;}
                    if(inFlightQuads>0&&inFlightQuads+mesh.quads>cap)break;
                    if(!executor.submit(request(mesh)))break;
                    queue.poll();   // mesh.queued stays true while its request is in flight
                    inFlightQuads+=mesh.quads;budget-=mesh.quads;
                }
                return;
            }
            while(budget>0&&(mesh=queue.poll())!=null){
                mesh.queued=false;
                if(mesh.closed)continue;
                budget-=mesh.quads;
                var result=buildList(request(mesh),margins,built);
                boolean applied=apply(result);
                result.free();
                builds++;buildQuads+=mesh.quads;
                if(!applied){mesh.queued=true;queue.addFirst(mesh);stagingFull++;break;}
            }
        }

        private FaceListWorker.Request request(FaceSkipMesh mesh){
            return new FaceListWorker.Request(mesh,epoch,mesh.originX,mesh.originY,mesh.originZ,view.eyeX(),view.eyeY(),view.eyeZ(),
                view.focal()*FaceSkipGeometry.FOCAL_SLACK,view.cornerTangent()*FaceSkipGeometry.CORNER_SLACK,epsilonPx);
        }

    }

    /**
     * Pure list build for one request (any thread): reads only final fields of the mesh and the request. A LIST result
     * owns its native scratch; the consumer frees it.
     */
    static FaceListWorker.Result buildList(FaceListWorker.Request r,double[] margins,FaceSkipGeometry.Built built){
        var mesh=r.mesh();
        double ex=r.eyeX()-r.ox(),ey=r.eyeY()-r.oy(),ez=r.eyeZ()-r.oz();
        double dmin=FaceSkipGeometry.boxDistance(ex,ey,ez,mesh.minX,mesh.minY,mesh.minZ,mesh.maxX,mesh.maxY,mesh.maxZ,false);
        double radius=FaceSkipGeometry.radius(dmin);
        if(mesh.fullListBytes()>MAX_LIST_BYTES||!FaceSkipGeometry.margins(mesh,ex,ey,ez,radius,r.focal(),r.corner(),r.epsilonPx(),margins))
            return new FaceListWorker.Result(r,FaceListWorker.KEEP_ALL,keepAll(r,radius),0,0);
        long scratch=MemoryUtil.nmemAlloc(mesh.fullListBytes());
        if(scratch==0)throw new OutOfMemoryError("face list scratch");
        boolean handedOver=false;
        try{
            FaceSkipGeometry.build(mesh,ex,ey,ez,margins,FaceSkipGeometry.SLACK,scratch,built);
            if(built.omitted==0)return new FaceListWorker.Result(r,FaceListWorker.KEEP_ALL,keepAll(r,radius),0,0);
            var list=new FaceSkipList(r.epoch(),r.ox(),r.oy(),r.oz(),built.indexCount,built.omitted,r.eyeX(),r.eyeY(),r.eyeZ(),radius,
                r.ox()+built.loX,r.ox()+built.hiX,r.oy()+built.loY,r.oy()+built.hiY,
                r.oz()+built.loZ,r.oz()+built.hiZ,built.generalSlack,r.focal(),r.corner(),r.epsilonPx());
            if(built.indexCount==0)return new FaceListWorker.Result(r,FaceListWorker.EMPTY,list,0,0);
            handedOver=true;
            return new FaceListWorker.Result(r,FaceListWorker.LIST,list,scratch,built.indexCount*4);
        }finally{if(!handedOver)MemoryUtil.nmemFree(scratch);}
    }

    private static FaceSkipList keepAll(FaceListWorker.Request r,double radius){
        return new FaceSkipList(r.epoch(),r.ox(),r.oy(),r.oz(),r.mesh().quads*6,0,r.eyeX(),r.eyeY(),r.eyeZ(),radius,
            Double.NEGATIVE_INFINITY,Double.POSITIVE_INFINITY,Double.NEGATIVE_INFINITY,Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY,Double.POSITIVE_INFINITY,Double.POSITIVE_INFINITY,r.focal(),r.corner(),r.epsilonPx());
    }

    /** Render thread: makes a built result current (no storage) or stages it. False when the staging buffer is full;
     * the caller still owns and frees the scratch. */
    private static boolean apply(FaceListWorker.Result result){
        var mesh=result.request.mesh();
        if(result.kind==FaceListWorker.KEEP_ALL||result.kind==FaceListWorker.EMPTY){replace(mesh,result.list);return true;}
        var data=MemoryUtil.memByteBuffer(result.address,result.bytes);
        if(!arena.stage(mesh,staging,data))return false;
        mesh.staged=result.list;mesh.stagedEpoch=result.request.epoch();
        return true;
    }

    /** End of frame, before releases: stages finished worker results (pending ones first, in order). */
    static void drainResults(){
        while(!pending.isEmpty()){
            var r=pending.peek();
            if(stale(r)){pending.poll();discard(r);continue;}
            if(!apply(r)){stagingFull++;break;}
            pending.poll();r.free();
        }
        var executor=executorOverride!=null?executorOverride:FaceListWorker.existing();
        if(executor==null)return;
        executor.drain(r->{
            if(r.request.epoch()==epoch)inFlightQuads=Math.max(0,inFlightQuads-r.request.mesh().quads);
            if(stale(r)){discard(r);return;}
            var mesh=r.request.mesh();
            if(r.kind==FaceListWorker.FAILED){mesh.queued=false;return;}
            builds++;buildQuads+=mesh.quads;workerBuilds++;
            mesh.queued=false;
            if(!pending.isEmpty()||!apply(r)){pending.add(r);pendingPeak=Math.max(pendingPeak,pending.size());return;}
            r.free();
        });
    }

    private static boolean stale(FaceListWorker.Result r){return r.request.mesh().closed||r.request.epoch()!=epoch;}
    private static void discard(FaceListWorker.Result r){
        if(r.request.epoch()==epoch){r.request.mesh().queued=false;}
        r.free();workerDiscarded++;
    }

    /** A list that needs no GPU storage takes effect now; any older allocation is released at
     * the end of the frame, after this frame's draws that may still reference it. */
    private static void replace(FaceSkipMesh mesh,FaceSkipList list){
        mesh.current=list;mesh.listBuffer=null;
        FaceDecisions.sync(mesh);
        if(mesh.staged==null)freeAtUpload.add(mesh);
    }

    /** End of frame (render thread, after the main pass): releases and uploads. */
    public static void upload(){
        FaceSkipMesh mesh;
        while((mesh=closed.poll())!=null){if(arena!=null)arena.release(mesh);mesh.current=null;mesh.staged=null;mesh.listBuffer=null;FaceDecisions.sync(mesh);}
        if(arena==null){freeAtUpload.clear();return;}
        drainResults();
        while((mesh=freeAtUpload.poll())!=null){if(mesh.staged==null&&(mesh.current==null||mesh.current.indexCount==0||mesh.current.omitted==0))arena.free(mesh);}
        var device=RenderSystem.getDevice();
        try(var uploader=staging.startUploading(device.createCommandEncoder())){arena.upload(uploader,framesActive);}
    }

    /** CPU contracts: arena storage without a GPU device (frames then build and stage into it; {@link #reset} closes it). */
    static void installArena(FaceSkipArena storage,StagingBuffer stagingBuffer){arena=storage;staging=stagingBuffer;}

    /** The section dispatcher is being disposed: forget every list. */
    public static void reset(){
        epoch++;queue.clear();freeAtUpload.clear();closed.clear();
        var executor=executorOverride!=null?executorOverride:FaceListWorker.existing();
        if(executor!=null){executor.clear();executor.drain(FaceListWorker.Result::free);}
        FaceListWorker.Result r;while((r=pending.poll())!=null)r.free();
        inFlightQuads=0;
        if(arena!=null){arena.discard();arena=null;}
        if(staging!=null){staging.close();staging=null;}
    }

    // leak_watch gauges (LeakWatch, any thread: racy reads of render-thread longs), -1 without an arena. Sizes only.
    /** Index-arena bytes in use (bound: {@link #arenaCapacity}, the TLSF heap never hands out more). */
    public static long arenaUsedBytes(){var a=arena;return a==null?-1:a.usedBytes;}
    /** Freed arena ranges still in the completion quarantine. */
    public static long arenaQuarantinedBytes(){var a=arena;return a==null?-1:a.quarantinedBytes;}
    /** The arena's size, -1 without one. */
    public static long arenaCapacity(){var a=arena;return a==null?-1:a.bytes;}

    static com.google.gson.JsonObject diagnostics(){
        var o=new com.google.gson.JsonObject();
        o.addProperty("enabled",enabled);o.addProperty("active",active()&&!arenaFailed);
        o.addProperty("disabled_reason",arenaFailure==null?"":arenaFailure.toString());o.addProperty("notice_failure",noticeFailure);
        o.addProperty("budget_quads",budgetQuads);o.addProperty("epsilon_px",epsilonPx);
        o.addProperty("layout","arena");
        o.addProperty("default_rule",defaultRule?"auto":"explicit");
        o.addProperty("arena_mb",arenaBytes>>20);o.addProperty("arena_failed",arenaFailed);
        if(arena!=null)arena.describe(o);
        o.addProperty("frames_active",framesActive);o.addProperty("frames_declined",framesDeclined);
        o.addProperty("list_draws",listDraws);o.addProperty("original_draws",originalDraws);
        o.addProperty("quads_omitted",quadsOmitted);o.addProperty("quads_drawn_from_lists",quadsDrawnFromLists);
        o.addProperty("builds",builds);o.addProperty("build_quads",buildQuads);o.addProperty("staging_full",stagingFull);
        o.addProperty("queued",queue.size());
        var w=FaceListWorker.diagnostics();w.addProperty("drained_builds",workerBuilds);w.addProperty("discarded",workerDiscarded);
        w.addProperty("pending",pending.size());w.addProperty("pending_peak",pendingPeak);w.addProperty("in_flight_quads",inFlightQuads);
        o.add("worker",w);
        o.addProperty("scope","Lifetime counts. Draws are section layers; omitted quads are summed per drawn list, not unique quads.");
        return o;
    }
}
