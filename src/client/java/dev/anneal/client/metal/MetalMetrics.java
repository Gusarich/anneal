package dev.anneal.client.metal;

import java.nio.file.Files;
import java.nio.file.Path;
import java.io.IOException;

/** Backend status and presentation tracking. Full recording is development-only. */
public final class MetalMetrics {
    static boolean available;
    // Player builds use the measured backend configuration. Mutable values
    // below serve development comparisons only.
    private static boolean asyncSubmission=true;
    private static boolean deferFences=true;
    private static volatile boolean bufferRenaming=true;
    /** vertex_renaming (on by default; exact): small CPU-written vertex buffers (weather, world border) rename like uniforms. */
    private static volatile boolean vertexRenaming=true;
    static long renamedVertexWrites;
    public static boolean vertexRenaming(){return !dev.anneal.BuildProfile.DEVELOPMENT||vertexRenaming;}
    public static void setVertexRenaming(boolean on){if(dev.anneal.BuildProfile.DEVELOPMENT)vertexRenaming=on;}
    private static volatile boolean foldClears=true;
    /** Reuse per-texture single-level views for clears instead of creating one per clear (see MetalTexture.clearView). */
    private static volatile boolean cacheClearViews=true;
    /** Per-mesh cached solid/cutout draw records in terrain preparation (see TerrainDrawCache). */
    static boolean terrainDrawCache=dev.anneal.BuildProfile.DEVELOPMENT;
    public static boolean terrainDrawCache(){return dev.anneal.BuildProfile.DEVELOPMENT&&terrainDrawCache;}
    public static void setTerrainDrawCache(boolean on){if(dev.anneal.BuildProfile.DEVELOPMENT)terrainDrawCache=on;}
    /** Windows on screen above the game's window that overlap it, as JSON (DisplayPathGuard). Any thread. */
    public static String overlayWindows(){return MetalNative.overlayWindows();}
    /** NSProcessInfo thermal state (0..3) with low power mode in bit 8; -1 off the Metal backend. Any thread. */
    public static long thermalState(){return available?MetalNative.call(MetalNative.THERMAL_STATE):-1;}
    /** MTLDevice.currentAllocatedSize: every buffer, texture and heap the process holds (leak_watch gpu.allocated); -1 off the
     * Metal backend. Any thread (op 240 is CPU-only). */
    public static long deviceAllocatedBytes(){return available?MetalNative.call(MetalNative.DEVICE_MEMORY):-1;}
    /** Terrain draw groups alive at the last sweep (leak_watch terrain_groups.live_groups). Any thread, a racy read. */
    public static long terrainLiveGroups(){return TerrainGroups.liveGroups();}
    // Backend configuration. Development builds can change these values for A/B tests.
    public static boolean bufferRenaming(){return !dev.anneal.BuildProfile.DEVELOPMENT||bufferRenaming;}
    public static void setBufferRenaming(boolean on){if(dev.anneal.BuildProfile.DEVELOPMENT)bufferRenaming=on;}
    public static boolean foldClears(){return !dev.anneal.BuildProfile.DEVELOPMENT||foldClears;}
    /** Turning folding off takes effect at the next clear, which first runs every clear still deferred. */
    public static void setFoldClears(boolean on){if(dev.anneal.BuildProfile.DEVELOPMENT)foldClears=on;}
    public static boolean cacheClearViews(){return !dev.anneal.BuildProfile.DEVELOPMENT||cacheClearViews;}
    public static void setCacheClearViews(boolean on){if(dev.anneal.BuildProfile.DEVELOPMENT)cacheClearViews=on;}
    /** Development verification of the original terrain cache, spread across frames. */
    static volatile boolean incrementalVerify=dev.anneal.BuildProfile.DEVELOPMENT;
    public static boolean incrementalVerify(){return dev.anneal.BuildProfile.DEVELOPMENT&&incrementalVerify;}
    public static void setIncrementalVerify(boolean on){if(dev.anneal.BuildProfile.DEVELOPMENT)incrementalVerify=on;}
    /** Development comparison switch. Player terrain preparation always sweeps closed groups. */
    static volatile boolean prepareEvictGroups=true;
    public static boolean prepareEvictGroups(){return !dev.anneal.BuildProfile.DEVELOPMENT||prepareEvictGroups;}
    public static void setPrepareEvictGroups(boolean on){if(dev.anneal.BuildProfile.DEVELOPMENT)prepareEvictGroups=on;}
    /** Begin render passes at their first draw; discard passes that contain no work. */
    private static volatile boolean elideEmptyPasses;
    public static boolean elideEmptyPasses(){return !dev.anneal.BuildProfile.DEVELOPMENT||elideEmptyPasses;}
    public static void setElideEmptyPasses(boolean on){if(dev.anneal.BuildProfile.DEVELOPMENT)elideEmptyPasses=on;}
    private static boolean rgssEarlyOut=true;
    static boolean asyncSubmission(){return !dev.anneal.BuildProfile.DEVELOPMENT||asyncSubmission;}
    static boolean deferFences(){return !dev.anneal.BuildProfile.DEVELOPMENT||deferFences;}
    static boolean rgssEarlyOut(){return !dev.anneal.BuildProfile.DEVELOPMENT||rgssEarlyOut;}
    static boolean transientPool(){return !dev.anneal.BuildProfile.DEVELOPMENT||transientPool;}

    /** Compile-time profile separation keeps benchmark switches out of the player configuration. */
    static void configureGpuDefaults(com.google.gson.JsonObject json){
        if(!dev.anneal.BuildProfile.DEVELOPMENT)return;
        asyncSubmission=MetalBackend.flag(json,"async_submission",true);
        deferFences=MetalBackend.flag(json,"defer_fences",true);
        bufferRenaming=MetalBackend.flag(json,"buffer_renaming",true);
        vertexRenaming=MetalBackend.flag(json,"vertex_renaming",true);
        foldClears=MetalBackend.flag(json,"fold_clears",true);
        cacheClearViews=MetalBackend.flag(json,"cache_clear_views",true);
        elideEmptyPasses=MetalBackend.flag(json,"elide_empty_passes",true);
        rgssEarlyOut=MetalBackend.flag(json,"rgss_early_out",true);
        transientPool=json.has("transient_pool")&&json.get("transient_pool").getAsBoolean();
    }
    static MetalEncoder activeEncoder;
    /** Native name of the arithmetic policy applied to vanilla-derived render pipelines. */
    static String arithmeticPolicyName(){
        if(!available)return "not_loaded";
        return com.google.gson.JsonParser.parseString(MetalNative.systemInfo()).getAsJsonObject()
                .getAsJsonObject("shader_preparation").get("arithmetic_policy").getAsString();
    }
    static boolean gpuIndexedIcb;
    private static boolean transientPool;
    static boolean fastTerrain;
    public static boolean isNativeBackend(){return available;}
    /** GPU-encoded ICBs draw this frame's terrain: the launch chose the path and {@link IcbMode} has them on. */
    public static boolean useGpuIndexedIcb(){return available&&gpuIndexedIcb&&IcbMode.active();}
    /** The launch chose the GPU ICB command path (ICB-translated pipelines; GpuTerrainCommands.prepare runs every frame). */
    public static boolean gpuIndexedIcbPath(){return available&&gpuIndexedIcb;}
    public static boolean useFastTerrain(){return available&&fastTerrain;}
    /** Current terrain ownership, sampled on demand without waiting for the GPU. */
    public static com.google.gson.JsonElement terrainMemory(){
        com.mojang.blaze3d.systems.RenderSystem.assertOnRenderThread();
        if(!available)return com.google.gson.JsonNull.INSTANCE;
        var info=com.google.gson.JsonParser.parseString(MetalNative.terrainInfo()).getAsJsonObject();
        NativeTerrainUpdates.appendQueueSnapshot(info);
        return info;
    }
    public static com.google.gson.JsonElement diagnostics(){
        if(!available)return com.google.gson.JsonNull.INSTANCE;
        var info=com.google.gson.JsonParser.parseString(MetalNative.systemInfo()).getAsJsonObject();
        if(com.mojang.blaze3d.systems.RenderSystem.isOnRenderThread())info.add("terrain_memory",terrainMemory());
        var options=new com.google.gson.JsonObject();
        options.addProperty("async_submission",asyncSubmission());
        options.addProperty("defer_fences",deferFences());
        options.addProperty("buffer_renaming",bufferRenaming());
        options.addProperty("vertex_renaming",vertexRenaming());
        options.addProperty("fold_clears",foldClears());
        options.addProperty("cache_clear_views",cacheClearViews());
        options.addProperty("terrain_draw_cache",terrainDrawCache());
        options.addProperty("incremental_verify",incrementalVerify());
        options.addProperty("screen_open_fixes",dev.anneal.client.play.ScreenOpen.fixes());
        options.addProperty("prepare_evict_groups",prepareEvictGroups());
        options.addProperty("elide_empty_passes",elideEmptyPasses());
        options.addProperty("gpu_keep_warm",GpuKeepWarm.enabled());
        options.addProperty("direct_uploads",DirectUploads.enabled());
        info.add("gpu_keep_warm",GpuKeepWarm.diagnostics());
        info.add("direct_uploads",DirectUploads.diagnostics());
        var vr=new com.google.gson.JsonObject();vr.addProperty("enabled",vertexRenaming());vr.addProperty("renamed_vertex_writes",renamedVertexWrites);
        info.add("vertex_renaming",vr);
        info.add("visible_sections",VisibleSections.diagnostics());
        info.add("face_decisions",FaceDecisions.diagnostics());
        info.add("encode_filter",EncodeFilter.diagnostics());
        info.add("sign_lines",dev.anneal.client.blockentity.SignLines.diagnostics());
        info.add("outline_memo",dev.anneal.client.text.OutlineMemo.diagnostics());
        info.add("sort_points",dev.anneal.client.fast.SortPoints.diagnostics());
        info.add("nametag_memo",dev.anneal.client.text.NameTagMemo.diagnostics());
        info.add("compile_queue",dev.anneal.client.flow.CompileQueueInbox.diagnostics());
        info.add("terrain_draw_cache",TerrainDrawCache.diagnostics());
        options.addProperty("rgss_early_out",rgssEarlyOut());
        options.addProperty("face_skip",FaceSkip.enabled());
        options.addProperty("occlusion",OcclusionCulling.mode().name().toLowerCase(java.util.Locale.ROOT));
        info.add("effective_backend_options",options);
        info.add("face_skip",FaceSkip.diagnostics());
        info.add("occlusion",OcclusionCulling.diagnostics());
        info.add("icb",IcbMode.diagnostics());
        info.add("pipeline_prewarm",PipelinePrewarm.diagnostics());
        info.add("light_thread",dev.anneal.client.flow.LightThread.diagnostics());
        info.add("particle_fast",dev.anneal.client.particle.ParticleFast.diagnostics());
        info.add("section_grid",dev.anneal.client.flow.SectionGrid.diagnostics());
        info.add("section_table",SectionTable.diagnostics());
        info.add("terrain_groups",TerrainGroups.diagnostics());
        if(dev.anneal.BuildProfile.DEVELOPMENT)info.add("leak_watch",dev.anneal.client.play.LeakWatch.diagnostics());
        if(dev.anneal.BuildProfile.DEVELOPMENT)info.add("play_recorder",dev.anneal.client.play.PlayRecorder.diagnostics());
        info.add("visgraph_fast",dev.anneal.client.flow.VisGraphFast.diagnostics());
        var encoder=activeEncoder;
        if(encoder!=null){
            var clears=new com.google.gson.JsonObject();
            clears.addProperty("enabled",foldClears());
            clears.addProperty("deferred",encoder.clears.deferredCount());
            clears.addProperty("absorbed_as_load_action",encoder.clears.absorbedCount());
            clears.addProperty("superseded",encoder.clears.supersededCount());
            clears.addProperty("executed_as_clear_pass",encoder.clears.flushedCount());
            clears.addProperty("scope","Lifetime counts of full-texture clears deferred by the encoder.");
            info.add("fold_clears",clears);
            var passes=new com.google.gson.JsonObject();
            passes.addProperty("enabled",elideEmptyPasses());
            passes.addProperty("opened",encoder.passes.openedCount());
            passes.addProperty("begun_at_open",encoder.passes.eagerCount());
            passes.addProperty("begun_at_first_draw",encoder.passes.begunAtDrawCount());
            passes.addProperty("elided",encoder.passes.elidedCount());
            passes.addProperty("clears_deferred_again",encoder.passes.deferredAgainCount());
            passes.addProperty("scope","Lifetime render-pass counts; elided passes had no draw and issued nothing.");
            info.add("elide_empty_passes",passes);
        }
        info.add("hud_presentations", dev.anneal.client.FrameStatsOverlay.presentationDiagnostics());
        return info;
    }
    private static boolean capturing;
    private static boolean presentations;
    private static volatile long presentationGeneration;
    /** Render-thread ownership generation. Pauses and restarts begin a new interval stream. */
    public static long presentationGeneration(){return presentationGeneration;}
    public static boolean captureActive(){return dev.anneal.BuildProfile.DEVELOPMENT&&capturing&&!play;}
    public static void start(boolean requested,boolean requestPresentations){
        start(requested,requestPresentations,NATIVE_ACQUISITION);
    }
    static void start(boolean requested,boolean requestPresentations,AcquisitionBackend backend){
        if(!dev.anneal.BuildProfile.DEVELOPMENT)throw new UnsupportedOperationException("Metrics recording requires a development build");
        if(captureActive())throw new IllegalStateException("Native metrics capture is already active");
        boolean acquire=available&&requested;
        if(acquire)backend.start(requestPresentations);
        else if(capturing)backend.stop();
        else if(presentationFeed)backend.stopObserver();
        // Native start commits atomically; failed acquisition leaves the previous stream intact.
        capturing=acquire;presentations=acquire&&requestPresentations;
        play=false;presentationFeed=false;presentationGeneration++;
    }
    public static void frame(long stamp){if(dev.anneal.BuildProfile.DEVELOPMENT&&capturing)MetalNative.call(35,stamp);}
    private static boolean play;
    /**
     * Continuous recording for the gameplay recorder: command buffers, frame scopes and drawable
     * presentation callbacks ({@code presentedTime}, a passive observer that does not change presentation).
     */
    public static boolean startPlay(){
        return startPlay(NATIVE_ACQUISITION);
    }
    static boolean startPlay(AcquisitionBackend backend){
        if(!dev.anneal.BuildProfile.DEVELOPMENT)return false;
        if(!available)return false;
        if(captureActive())return false;
        if(play&&capturing)return true;
        backend.start(true);
        capturing=true;presentations=true;play=true;presentationFeed=false;
        presentationGeneration++;
        return true;
    }
    public static boolean playRecording(){return dev.anneal.BuildProfile.DEVELOPMENT&&play&&capturing;}
    private static boolean presentationFeed;

    /** The HUD owns only presentation rows. A full capture always takes priority. Render thread. */
    public static boolean startPresentationFeed() { return startPresentationFeed(NATIVE_CAPTURE); }

    static boolean startPresentationFeed(CaptureBackend backend) {
        if (!available || (dev.anneal.BuildProfile.DEVELOPMENT && capturing)) return false;
        if (presentationFeed) return true;
        presentationFeed = backend.startObserver();
        if (presentationFeed) presentationGeneration++;
        return presentationFeed;
    }

    public static void presentationFrame(long stamp) {
        if (presentationFeed && (!dev.anneal.BuildProfile.DEVELOPMENT || !capturing)) MetalNative.call(MetalNative.PRESENTATION_OBSERVER, 2, stamp);
    }

    public static long[] drainPresentationFeed() {
        return presentationFeed && (!dev.anneal.BuildProfile.DEVELOPMENT || !capturing) ? MetalNative.drainPresentationSamples() : null;
    }

    public static void stopPresentationFeed() {
        stopPresentationFeed(NATIVE_ACQUISITION);
    }
    static void stopPresentationFeed(AcquisitionBackend backend) {
        if (!presentationFeed) return;
        // Native also rejects a stale stop after a full capture has taken ownership.
        if (!dev.anneal.BuildProfile.DEVELOPMENT || !capturing) {
            backend.stopObserver();
            presentationGeneration++;
        }
        presentationFeed = false;
    }

    /**
     * Completed rows since the last drain: {command buffers (6 per row), frame scopes (13 per row),
     * presentations (14 per row)}. Render thread.
     */
    public static long[][] drainPlay(){
        if(!dev.anneal.BuildProfile.DEVELOPMENT)return null;
        if(!play||!capturing)return null;
        return new long[][]{MetalNative.drainMetricSamples(),MetalNative.drainCpuSamples(),
            presentations?MetalNative.drainPresentationSamples():new long[0]};
    }
    interface AcquisitionBackend {
        void start(boolean withPresentations);
        void stop();
        void stopObserver();
    }
    private static final AcquisitionBackend NATIVE_ACQUISITION=new AcquisitionBackend(){
        public void start(boolean withPresentations){if(dev.anneal.BuildProfile.DEVELOPMENT)MetalNative.call(34,withPresentations?1:0);}
        public void stop(){if(dev.anneal.BuildProfile.DEVELOPMENT)MetalNative.stopMetricCapture();}
        public void stopObserver(){MetalNative.call(MetalNative.PRESENTATION_OBSERVER,0);}
    };
    interface CaptureBackend {
        long[] cpuSamples();
        long[] metricSamples();
        long[] presentationSamples();
        void stop();
        boolean startObserver();
    }
    private static final CaptureBackend NATIVE_CAPTURE = new CaptureBackend() {
        public long[] cpuSamples(){return dev.anneal.BuildProfile.DEVELOPMENT?MetalNative.cpuSamples():null;}
        public long[] metricSamples(){return dev.anneal.BuildProfile.DEVELOPMENT?MetalNative.metricSamples():null;}
        public long[] presentationSamples(){return MetalNative.presentationSamples();}
        public void stop(){if(dev.anneal.BuildProfile.DEVELOPMENT)MetalNative.stopMetricCapture();}
        public boolean startObserver(){return MetalNative.call(MetalNative.PRESENTATION_OBSERVER,1)!=0;}
    };
    private record CaptureRelease(CaptureBackend backend) implements AutoCloseable {
        public void close(){stopCapture(backend);}
    }

    /** Release full-capture ownership without submission, sample allocation or export. Render thread. */
    public static void stopCapture(){stopCapture(NATIVE_CAPTURE);}
    static void stopCapture(CaptureBackend backend){
        if(!dev.anneal.BuildProfile.DEVELOPMENT)return;
        if(!capturing)return;
        backend.stop();
        // Keep Java ownership if native release fails: the HUD must not acquire a still-active capture.
        capturing=false;play=false;presentations=false;
        presentationGeneration++;
    }
    public static void stopPlay(){
        if(!dev.anneal.BuildProfile.DEVELOPMENT)return;
        if(!play)return;
        if(!capturing){play=false;return;}
        try(var release=new CaptureRelease(NATIVE_CAPTURE)){NATIVE_CAPTURE.metricSamples();}
    }
    public static void finish(Path out,long firstFrame,long lastFrame) throws IOException {
        finish(out,firstFrame,lastFrame,NATIVE_CAPTURE);
    }
    static void finish(Path out,long firstFrame,long lastFrame,CaptureBackend backend) throws IOException {
        if(!dev.anneal.BuildProfile.DEVELOPMENT)return;
        if(!capturing)return;
        boolean withPresentations=presentations;
        long[] cpu,samples,shown=null;
        try(var release=new CaptureRelease(backend)){
            cpu=backend.cpuSamples();
            samples=backend.metricSamples();
            if(withPresentations)shown=backend.presentationSamples();
        }
        // All native collection and ownership release precede the first file operation.
        try(var w=Files.newBufferedWriter(out.resolve("metal-cpu-scopes.csv"))){
            w.write("frame_start_ns,fence_calls,fence_wait_ns,drawable_acquire_ns,api_buffer_allocate_ns,api_buffer_allocations,write_buffer_ns,write_buffer_calls,reserved_8,reserved_9,reserved_10,gpu_icb_encoded_groups,gpu_icb_pool_allocations\n");
            for(int i=0;i<cpu.length;i+=13)if(cpu[i]>=firstFrame&&cpu[i]<=lastFrame){for(int k=0;k<13;k++){if(k>0)w.write(",");w.write(Long.toString(cpu[i+k]));}w.write("\n");}
        }
        if(withPresentations){
            try(var w=Files.newBufferedWriter(out.resolve("metal-presentations.csv"))){
                w.write("frame_start_ns,frame_host_ns,acquire_host_ns,presented_host_ns,drawable_id,callback_received,reserved_6,reserved_7,reserved_8,presentation_command_commit_host_ns,presentation_command_scheduled_host_ns,presentation_gpu_start_host_ns,presentation_gpu_end_host_ns,reserved_13\n");
                for(int i=0;i+14<=shown.length;i+=14)if(shown[i]>=firstFrame&&shown[i]<=lastFrame){for(int k=0;k<14;k++){if(k>0)w.write(",");w.write(Long.toString(shown[i+k]));}w.write("\n");}
            }
            Files.writeString(out.resolve("metal-presentation-scope.txt"),"MTLDrawable.presentedTime reported by addPresentedHandler. Host anchors use CACurrentMediaTime, not Java's unrelated nanoTime epoch. Zero with callback received means no reported presentation/dropped frame; zero without callback is still pending at export. Export waits for GPU completion, not for every display callback. Frame-start-to-presentation is not input-to-photon latency or optical scanout measurement. Presentation-command commit and scheduled-handler host timestamps diagnose queue/deadline timing; scheduled-handler delivery is not an optical display event. reserved_6, reserved_7, reserved_8 and reserved_13 are zero. Callback instrumentation is opt-in.\n");
        }
        try(var w=Files.newBufferedWriter(out.resolve("metal-command-buffers.csv"))) {
            w.write("frame_start_ns,submission,cpu_commit_ns,gpu_start_ns,gpu_end_ns,draw_count\n");
            for(int i=0;i<samples.length;i+=6)if(samples[i]>=firstFrame&&samples[i]<=lastFrame) {
                for(int k=0;k<6;k++){if(k>0)w.write(",");w.write(Long.toString(samples[i+k]));}w.write("\n");
            }
        }
        Files.writeString(out.resolve("metal-timing-scope.txt"),"Actual MTLCommandBuffer GPUStartTime/GPUEndTime after completion. Each row is one submission, tagged with the application frame at encoding. Includes all encoders in that submission (render/copy/clear/presentation blit), not display presentation or pure hardware busy time. Zero/unavailable times are invalid. Export waits only after measurement has ended.\n");
    }
}
