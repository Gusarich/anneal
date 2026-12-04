package dev.anneal.client.metal;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import dev.anneal.client.AnnealClient;
import dev.anneal.client.mixin.IndirectTerrainAccessor;
import dev.anneal.client.play.PlayStages;
import java.nio.LongBuffer;
import java.util.Locale;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import org.lwjgl.system.MemoryUtil;

/**
 * Exact GPU occlusion culling of terrain draws: option {@code occlusion} ({@code off}, {@code cull}) and {@code /anneal occlusion}.
 *
 * <p>Fast terrain preparation hands over the SOLID draws of sections within 32
 * sections of the camera (Chebyshev distance to the section box, nearest first, at most
 * 250,000 quads). Before the main pass they are drawn depth-only with vanilla's own
 * SOLID vertex stage; the GPU then builds a farthest-depth pyramid and tests every SOLID/CUTOUT draw of
 * the frame against it ({@code native/anneal_occlusion.h} explains why a culled draw cannot change a
 * pixel). Culling zeroes the instance count of hidden draws in the
 * frame's indirect commands, which both the per-draw loop and the GPU-encoded ICB then skip.
 *
 * <p>Both the ordinary indirect loop and GPU-encoded ICBs read the culled commands on the GPU. Render thread only.
 */
public final class OcclusionCulling {
    public enum Mode { OFF, CULL }

    private static Mode mode=Mode.OFF,requestedMode=Mode.OFF;
    /** Occluders come nearest-first under the quad budget; the radius bounds the search. */
    static final int radiusSections=32;
    static final OcclusionPolicy policy=new OcclusionPolicy();
    private static long lastTested,lastHidden,lastOccluders;
    static final long budgetQuads=250_000;
    // Frame state, filled by FastTerrainPreparer between begin() and end().
    private static boolean collecting;
    private static double cameraX,cameraY,cameraZ;
    private static LongBuffer occluders=MemoryUtil.memAllocLong(4*2048);
    /** Command ranges for the cull kernel, 3 longs each. Face-list runs can make thousands of groups,
     * far more than LWJGL's 64 KiB thread stack holds, so this lives in growable native memory. */
    private static LongBuffer groupList=MemoryUtil.memAllocLong(3*256);
    private static final LongBuffer request=MemoryUtil.memAllocLong(20);
    private static int occluderCount,occluderMaxIndices;
    private static long occluderQuads;
    private static ChunkSectionsToRender result;
    private static GpuBufferSlice terrain,sections;
    private static int sectionCount;

    private static MetalPipeline source;
    private static long pipeline;
    private static volatile boolean failed;
    private static volatile Throwable firstFailure,firstPrewarmFailure;
    private static volatile String disabledReason="",noticeFailure="",prewarmFailure="",prewarmNoticeFailure="";
    private static long frames,skipped,coalesced;
    private static final LongBuffer stats=MemoryUtil.memAllocLong(16);

    private OcclusionCulling(){}

    public static Mode mode(){return mode;}

    public static void setMode(Mode next){
        requestedMode=next;
        mode=failed?Mode.OFF:next;
        if(next==Mode.OFF)collecting=false;
    }

    public static Mode parse(String name){
        return switch(name.toLowerCase(Locale.ROOT)){
            case "off","false"->Mode.OFF;
            case "cull","on","true"->Mode.CULL;
            default->null;
        };
    }

    static void configure(JsonObject json){
        if(json.has("occlusion")){
            Mode parsed=parse(json.get("occlusion").getAsString());
            if(parsed==null)throw new IllegalArgumentException("occlusion must be off or cull");
            setMode(parsed);
        }
    }

    public static boolean available(){
        return MetalMetrics.available&&MetalMetrics.fastTerrain&&!failed;
    }

    /** Camera position for this frame's occluder selection (before terrain preparation). */
    public static void camera(double x,double y,double z){cameraX=x;cameraY=y;cameraZ=z;}

    /** Start of fast terrain preparation. Returns whether this frame selects occluders. */
    static boolean begin(){
        result=null;terrain=null;sections=null;sectionCount=0;
        occluderCount=0;occluderMaxIndices=0;occluderQuads=0;
        collecting=mode!=Mode.OFF&&!failed&&MetalMetrics.available;
        return collecting;
    }

    /** A visible section's sequential SOLID draw (vanilla order). */
    static void solid(int instance,int originX,int originY,int originZ,GpuBuffer vertices,int baseVertex,int indexCount){
        if(occluderQuads>=budgetQuads||indexCount<=0||!(vertices instanceof MetalBuffer buffer))return;
        double reach=radiusSections*16.0;
        double dx=Math.max(0,Math.max(originX-cameraX,cameraX-(originX+16)));
        double dy=Math.max(0,Math.max(originY-cameraY,cameraY-(originY+16)));
        double dz=Math.max(0,Math.max(originZ-cameraZ,cameraZ-(originZ+16)));
        if(Math.max(dx,Math.max(dy,dz))>reach)return;
        if(occluders.capacity()<(occluderCount+1)*4)occluders=MemoryUtil.memRealloc(occluders,occluders.capacity()*2);
        int at=occluderCount*4;
        occluders.put(at,buffer.handle).put(at+1,baseVertex).put(at+2,indexCount).put(at+3,instance);
        occluderCount++;occluderQuads+=indexCount/6;
        if(indexCount>occluderMaxIndices)occluderMaxIndices=indexCount;
    }

    /** End of a successful fast preparation. */
    static void end(ChunkSectionsToRender prepared,GpuBufferSlice terrainTransform,GpuBufferSlice sectionInfos,int instances){
        if(!collecting)return;
        result=prepared;terrain=terrainTransform;sections=sectionInfos;sectionCount=instances;
    }

    /**
     * After {@code prepareTranslucents} (shared index buffers resized), before the main pass and before
     * GPU ICB generation reads the commands.
     */
    public static void run(ChunkSectionsToRender prepared){
        if(!collecting){publish();return;}
        collecting=false;
        try{
            if(prepared==null||prepared!=result||sectionCount<=0||occluderCount==0){skipped++;return;}
            if(!(dev.anneal.BuildProfile.DEVELOPMENT&&dev.anneal.client.play.ExactnessCheck.active())&&!policy.encode(lastTested,lastHidden,lastOccluders))return;
            long pipe=pipeline();
            if(pipe==0){skipped++;return;}
            var target=Minecraft.getInstance().gameRenderer.mainRenderTarget();
            GpuBufferSlice projection=RenderSystem.getProjectionMatrixBuffer();
            GpuBuffer globals=RenderSystem.getGlobalSettingsUniform();
            if(target==null||projection==null||globals==null
                    ||!(projection.buffer() instanceof MetalBuffer projectionBuffer)||!(globals instanceof MetalBuffer globalsBuffer)
                    ||!(terrain.buffer() instanceof MetalBuffer terrainBuffer)||!(sections.buffer() instanceof MetalBuffer sectionBuffer)){skipped++;return;}
            var autoIndices=RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
            // Face lists can leave a SOLID range larger than this frame's request; occluders draw whole ranges.
            if(!(autoIndices.getBuffer(Math.max(6,occluderMaxIndices)) instanceof MetalBuffer indexBuffer)){skipped++;return;}
            var layers=((IndirectTerrainAccessor)prepared).anneal$drawGroups();
            // SOLID and CUTOUT command ranges. The preparer writes all layers' commands into one allocation
            // in layer order, so these groups usually tile one contiguous range: then one dispatch covers them.
            int groupCount=0;
            long rangeBuffer=0,rangeStart=Long.MAX_VALUE,rangeEnd=Long.MIN_VALUE,rangeRows=0;
            boolean oneBuffer=true;
            for(var layer:new ChunkSectionLayer[]{ChunkSectionLayer.SOLID,ChunkSectionLayer.CUTOUT}){
                var groups=layers.get(layer);if(groups==null)continue;
                for(var group:groups){
                    var commands=group.indirectCommandBuffer();
                    if(group.drawCount()<=0||!(group.vertexBuffer().buffer() instanceof MetalBuffer)||!(commands.buffer() instanceof MetalBuffer commandBuffer))continue;
                    if(groupList.capacity()<(groupCount+1)*3)groupList=MemoryUtil.memRealloc(groupList,groupList.capacity()*2);
                    long rows=group.drawCount(),offset=commands.offset();
                    groupList.put(groupCount*3,commandBuffer.handle).put(groupCount*3+1,offset).put(groupCount*3+2,rows);
                    groupCount++;
                    if(rangeBuffer==0)rangeBuffer=commandBuffer.handle;else if(rangeBuffer!=commandBuffer.handle)oneBuffer=false;
                    rangeStart=Math.min(rangeStart,offset);rangeEnd=Math.max(rangeEnd,offset+rows*20);rangeRows+=rows;
                }
            }
            if(groupCount==0){skipped++;return;}
            // Non-overlapping groups whose rows add up to the whole span tile it exactly.
            if(groupCount>1&&oneBuffer&&rangeEnd-rangeStart==rangeRows*20){
                groupList.put(0,rangeBuffer).put(1,rangeStart).put(2,rangeRows);groupCount=1;coalesced++;
            }
            request.put(0,0).put(1,target.width).put(2,target.height)
                .put(3,globalsBuffer.handle).put(4,0).put(5,projectionBuffer.handle).put(6,projection.offset())
                .put(7,terrainBuffer.handle).put(8,terrain.offset()).put(9,sectionBuffer.handle).put(10,sections.offset())
                .put(11,sectionCount).put(12,0)
                .put(13,indexBuffer.handle).put(14,autoIndices.type().bytes)
                .put(15,occluderCount).put(16,MemoryUtil.memAddress(occluders))
                .put(17,groupCount).put(18,MemoryUtil.memAddress(groupList)).put(19,0);
            MetalNative.call(MetalNative.OCCLUSION,MemoryUtil.memAddress(request),pipe);
            frames++;
        }catch(RuntimeException|LinkageError error){
            // An optional optimisation must never take the frame down with it.
            fail(error);
        }finally{result=null;terrain=null;sections=null;}
        publish();
    }

    /** The most recently completed GPU frame's counts, into the gameplay recorder. */
    private static void publish(){
        if(mode==Mode.OFF||!MetalMetrics.available)return;
        if(MetalNative.call(MetalNative.OCCLUSION_STATS,MemoryUtil.memAddress(stats))<13)return;
        lastTested=stats.get(9);lastHidden=stats.get(10);lastOccluders=stats.get(12);
        if(dev.anneal.BuildProfile.DEVELOPMENT)PlayStages.add(PlayStages.OCC_OCCLUDER_QUADS,(int)stats.get(12));
        if(dev.anneal.BuildProfile.DEVELOPMENT)PlayStages.add(PlayStages.OCC_TESTED_QUADS,(int)stats.get(9));
        if(dev.anneal.BuildProfile.DEVELOPMENT)PlayStages.add(PlayStages.OCC_CULLED_QUADS,(int)stats.get(10));
        if(dev.anneal.BuildProfile.DEVELOPMENT)PlayStages.add(PlayStages.OCC_CULLED_DRAWS,(int)stats.get(8));
    }

    private static long pipeline(){
        var solid=MetalPipeline.solidTerrain();
        if(solid==null)return 0;
        if(solid!=source||pipeline==0){
            release();
            source=solid;
            long ready=takePrewarmed(solid);
            pipeline=ready!=0?ready:MetalNative.pipeline(solid.occluderDescription().toString());
        }
        return pipeline;
    }

    // The occluder twin of the newest SOLID pipeline, compiled while resources load (whatever the mode: a test leg
    // may turn culling on mid-session) instead of in the first frame that culls.
    private static MetalPipeline prewarmSource;
    private static long prewarmHandle;

    /** Resource load (any thread), right after the SOLID pipeline is created. */
    static void prewarm(MetalPipeline solid){
        prewarm(solid,p->MetalNative.pipeline(p.occluderDescription().toString()));
    }

    static void prewarm(MetalPipeline solid,java.util.function.ToLongFunction<MetalPipeline> compile){
        long handle;
        try{handle=compile.applyAsLong(solid);}
        catch(RuntimeException e){prewarmFailed(e);return;}
        long stale;
        synchronized(OcclusionCulling.class){stale=prewarmHandle;prewarmSource=solid;prewarmHandle=handle;}
        if(stale!=0)MetalNative.call(MetalNative.RELEASE,stale);
    }

    static synchronized void fail(Throwable error){
        if(firstFailure!=null){failed=true;mode=Mode.OFF;return;}
        firstFailure=error;disabledReason=error.toString();
        failed=true;mode=Mode.OFF;
        try{dev.anneal.client.support.Notices.warn("occlusion","Occlusion culling is off for this session",
                "Terrain will be drawn without occlusion culling. "+disabledReason);}
        catch(RuntimeException|LinkageError reporting){noticeFailure=reporting.toString();if(reporting!=error)error.addSuppressed(reporting);}
        try{AnnealClient.LOGGER.error("Anneal occlusion culling failed and is off for this session",error);}
        catch(RuntimeException|LinkageError reporting){if(reporting!=error)error.addSuppressed(reporting);}
    }

    private static synchronized void prewarmFailed(Throwable error){
        if(firstPrewarmFailure!=null)return;
        firstPrewarmFailure=error;prewarmFailure=error.toString();
        try{dev.anneal.client.support.Notices.warn("occlusion-prewarm","Occlusion prewarming did not finish",
                "Occlusion culling will try compiling when it is first used. "+prewarmFailure);}
        catch(RuntimeException|LinkageError reporting){prewarmNoticeFailure=reporting.toString();if(reporting!=error)error.addSuppressed(reporting);}
        try{AnnealClient.LOGGER.warn("Anneal occlusion pipeline prewarm failed; it compiles on first use",error);}
        catch(RuntimeException|LinkageError reporting){if(reporting!=error)error.addSuppressed(reporting);}
    }

    private static synchronized long takePrewarmed(MetalPipeline solid){
        if(prewarmSource!=solid||prewarmHandle==0)return 0;
        long handle=prewarmHandle;prewarmHandle=0;prewarmSource=null;
        return handle;
    }

    static void release(){
        if(pipeline!=0){MetalNative.call(MetalNative.RELEASE,pipeline);pipeline=0;}
        source=null;
    }

    public static JsonObject diagnostics(){
        var out=new JsonObject();
        out.addProperty("mode",mode.name().toLowerCase(Locale.ROOT));
        out.addProperty("requested_mode",requestedMode.name().toLowerCase(Locale.ROOT));
        out.addProperty("enabled",available()&&mode!=Mode.OFF);
        out.addProperty("disabled_reason",disabledReason);
        out.addProperty("notice_failure",noticeFailure);
        var warm=new JsonObject();warm.addProperty("failure",prewarmFailure);warm.addProperty("notice_failure",prewarmNoticeFailure);
        out.add("prewarm",warm);
        out.addProperty("radius_sections",radiusSections);
        out.addProperty("budget_quads",budgetQuads);
        out.addProperty("failed",failed);
        out.addProperty("frames_encoded",frames);
        out.addProperty("frames_skipped",skipped);
        out.addProperty("frames_one_dispatch",coalesced);
        out.addProperty("min_hidden_pct",OcclusionPolicy.MIN_HIDDEN_PCT);
        out.addProperty("policy_decisions",policy.decisions());
        out.addProperty("policy_encoded_frames",policy.encodedFrames());
        out.addProperty("low_yield_skipped_frames",policy.skippedFrames());
        if(MetalMetrics.available&&MetalNative.call(MetalNative.OCCLUSION_STATS,MemoryUtil.memAddress(stats))>=13){
            String[] names={"gpu_frames","draws_tested","draws_hidden","quads_tested","quads_hidden","occluder_draws","occluder_quads",
                "last_draws_tested","last_draws_hidden","last_quads_tested","last_quads_hidden","last_occluder_draws","last_occluder_quads"};
            for(int i=0;i<names.length;i++)out.addProperty(names[i],stats.get(i));
        }
        out.addProperty("scope","Hidden = SOLID/CUTOUT draws whose box lies strictly behind the occluder depth pyramid.");
        return out;
    }

    /** The last completed GPU frame's hidden share, for the pixel check's report. */
    public static String lastFrameSummary(){
        if(!MetalMetrics.available||MetalNative.call(MetalNative.OCCLUSION_STATS,MemoryUtil.memAddress(stats))<13)return "";
        long tested=stats.get(9),hidden=stats.get(10);
        return String.format(Locale.ROOT,"occlusion hid %,d of %,d tested quads (%.0f%%) in the last culled frame",hidden,tested,tested==0?0.0:100.0*hidden/tested);
    }

    /** One line for chat. */
    public static String status(){
        var d=diagnostics();
        long tested=d.has("quads_tested")?d.get("quads_tested").getAsLong():0,hidden=d.has("quads_hidden")?d.get("quads_hidden").getAsLong():0;
        long lastTested=d.has("last_quads_tested")?d.get("last_quads_tested").getAsLong():0,lastHidden=d.has("last_quads_hidden")?d.get("last_quads_hidden").getAsLong():0;
        long occ=d.has("last_occluder_quads")?d.get("last_occluder_quads").getAsLong():0;
        String m=mode.name().toLowerCase(Locale.ROOT);
        if(failed)m+=" (failed; see log)";
        return String.format(Locale.ROOT,"occlusion %s: radius %d sections, last frame %,d occluder quads, %,d of %,d tested quads hidden (%.0f%%); lifetime %.0f%% hidden over %,d frames; policy %s, %,d of %,d frames encoded",
            m,radiusSections,occ,lastHidden,lastTested,lastTested==0?0.0:100.0*lastHidden/lastTested,tested==0?0.0:100.0*hidden/tested,
            d.has("gpu_frames")?d.get("gpu_frames").getAsLong():0,policy.describe(),
            policy.encodedFrames(),policy.decisions());
    }
}
