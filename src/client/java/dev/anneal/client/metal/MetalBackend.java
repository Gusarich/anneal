package dev.anneal.client.metal;

import com.mojang.renderpearl.api.device.*;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
import org.lwjgl.sdl.SDLVideo;

/** Native backend with explicit startup failure reporting. */
public final class MetalBackend implements GpuBackend {
    public String getName() { return "Anneal Metal"; }
    /**
     * Loads and configures the Metal renderer. A failure is never silent: it becomes a notice and a message box, the
     * start record stays behind (AnnealMode), and the next launch starts in safe mode with a report button. The game
     * cannot continue on another backend in this launch, because Anneal's other changes are already applied.
     */
    public void loadLibrary() throws BackendCreationException {
        dev.anneal.client.support.AnnealMode.startingMetal("metal renderer: loading the native library");
        try {
            loadLibraryUnchecked();
        } catch (Throwable t) {
            throw failed("start", t);
        }
    }

    /** Records the failure everywhere the player and a report will look, then shows it. */
    static BackendCreationException failed(String phase, Throwable t) {
        String reason = t.getMessage() == null ? t.toString() : t.getMessage();
        for (Throwable c = t.getCause(); c != null; c = c.getCause()) if (c.getMessage() != null) reason += " (" + c.getMessage() + ")";
        dev.anneal.client.AnnealClient.LOGGER.error("Anneal: the Metal renderer failed to {}", phase, t);
        dev.anneal.client.support.Notices.error("metal-start", "Anneal's Metal renderer could not start", reason);
        try {
            if(!dev.anneal.BuildProfile.DEVELOPMENT||!dev.anneal.client.development.DevelopmentBackend.suppressStartupDialog(net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir()))
            com.mojang.blaze3d.platform.MessageBox.error("Anneal's Metal renderer could not start.\n\n" + reason
                + "\n\nMinecraft will close. When you start it again, Anneal stays off until you turn it back on. Open Anneal's "
                + "settings " + dev.anneal.client.ui.AnnealUi.whereSettings() + " to send a report to the developer.");
        } catch (Throwable ignored) {
            // the log, the start record and the next launch's safe mode still say what happened
        }
        dev.anneal.client.support.AnnealMode.startingMetal("failed to "+phase+": "+reason);   // the next launch's safe mode shows this
        var guard=new Thread(()->{try{Thread.sleep(5000);}catch(InterruptedException ignored){}Runtime.getRuntime().halt(1);},"Anneal exit guard");
        guard.setDaemon(true);guard.start();
        System.exit(1);
        return new BackendCreationException("Anneal Metal: " + reason, BackendCreationException.Reason.PLATFORM_ERROR);
    }

    private void loadLibraryUnchecked() {
        MetalNative.load();
        var game=net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir();
        MetalNative.call(MetalNative.INIT,dev.anneal.BuildProfile.DEVELOPMENT&&dev.anneal.client.development.DevelopmentBackend.validation(game)?1:0);
        try {
            String baseText=dev.anneal.BuildProfile.DEVELOPMENT?dev.anneal.client.development.DevelopmentBackend.baseText(game):"{}";
            var json=com.google.gson.JsonParser.parseString(baseText).getAsJsonObject();
            json=dev.anneal.client.config.LaunchOptions.apply(json);
            if(dev.anneal.BuildProfile.DEVELOPMENT)json=applyOnceOverlay(game,json,baseText);
            if(TerrainEngine.requested()&&!dev.anneal.BuildProfile.DEVELOPMENT){
                for(String key:java.util.List.of("face_skip","face_skip_worker","face_decisions","gpu_indexed_icb","fast_terrain"))
                    json.addProperty(key,false);
                json.addProperty("occlusion","off");
            }
            {
                MetalMetrics.configureGpuDefaults(json);
                if(dev.anneal.BuildProfile.DEVELOPMENT)MetalMetrics.terrainDrawCache=flag(json,"terrain_draw_cache",true);
                if(dev.anneal.BuildProfile.DEVELOPMENT)MetalMetrics.incrementalVerify=flag(json,"incremental_verify",true);
                if(dev.anneal.BuildProfile.DEVELOPMENT)dev.anneal.client.play.ScreenOpen.setFixes(flag(json,"screen_open_fixes",true));
                if(dev.anneal.BuildProfile.DEVELOPMENT)MetalMetrics.prepareEvictGroups=flag(json,"prepare_evict_groups",true);
                dev.anneal.client.flow.CompileQueueInbox.configure(json);   // compile_queue_nolock (default on)
                VisibleSections.configure(json);
                dev.anneal.client.blockentity.SignLines.configure(json);
                dev.anneal.client.text.OutlineMemo.configure(json);
                dev.anneal.client.text.NameTagMemo.configure(json);
                EncodeFilter.configure(json);   // encode_filter (default on): repeated draw state skipped
                DirectUploads.configure(json); // direct_uploads (default on): terrain uploads written by the CPU, no blit
                GpuKeepWarm.configure(json);   // automatic keep-warm for synchronized high-refresh frames
                OcclusionCulling.configure(json);
                PipelinePrewarm.configure(json);   // prewarm_pipelines (default on): the pipelines vanilla skips, compiled at the reload
                dev.anneal.client.flow.LightThread.configure(json);
                dev.anneal.client.flow.LightSources.configure(json);
                dev.anneal.client.particle.ParticleFast.configure(json);
                dev.anneal.client.flow.SectionGrid.configure(json);
                SectionTable.configure(json);
                MetalNative.call(MetalNative.RGSS_EARLY_OUT,MetalMetrics.rgssEarlyOut()?1:0);
                MetalMetrics.gpuIndexedIcb=json.has("gpu_indexed_icb")&&json.get("gpu_indexed_icb").getAsBoolean();
                MetalNative.call(MetalNative.GPU_INDEXED_ICB,MetalMetrics.gpuIndexedIcb?1:0);
                MetalMetrics.fastTerrain=json.has("fast_terrain")&&json.get("fast_terrain").getAsBoolean();
                // Order-preserving back-face omission with one shared 32-bit index arena. See FaceSkip.
                FaceListWorker.configure(json);
                FaceDecisions.configure(json);
                FaceSkip.configure(json,MetalMetrics.fastTerrain);
                if(dev.anneal.BuildProfile.DEVELOPMENT)dev.anneal.client.play.LeakWatch.configure(json);   // leak_watch (diagnostics only; default off until its first session), leak_watch_minutes
                dev.anneal.client.flow.VisGraphFast.configure(json);
                MetalNative.call(41,MetalMetrics.deferFences()?1:0);
                MetalNative.call(44,1,1,0,0,0,0);
                MetalPresent.startup();
            }
        }catch(java.io.IOException e){throw new IllegalStateException("Reading Metal options",e);}
        MetalNative.call(MetalNative.MODE,MetalMetrics.asyncSubmission()?1:0);
        MetalNative.call(MetalNative.PREWARM);
        TerrainEngine.configure(game);
    }
    public void unloadLibrary() { }

    /** Development launch options after the one-launch overlay. Player reports read effective runtime state. */
    public static volatile com.google.gson.JsonObject effectiveOptions=new com.google.gson.JsonObject();

    /** Development tests can override defaults without changing the player configuration. */
    static com.google.gson.JsonObject applyOnceOverlay(java.nio.file.Path game,com.google.gson.JsonObject base,String baseText)throws java.io.IOException{
        if(dev.anneal.BuildProfile.DEVELOPMENT)
            return dev.anneal.client.development.DevelopmentBackend.applyOnceOverlay(game,base,baseText);
        return base;
    }
    static int intOption(com.google.gson.JsonObject json,String name,int fallback){
        if(!json.has(name))return fallback;
        var value=json.get(name);
        if(!value.isJsonPrimitive()||!value.getAsJsonPrimitive().isNumber())throw new IllegalArgumentException(name+" must be a number");
        return value.getAsInt();
    }
    static boolean flag(com.google.gson.JsonObject json,String name,boolean fallback){
        if(!json.has(name))return fallback;
        var value=json.get(name);
        if(!value.isJsonPrimitive()||!value.getAsJsonPrimitive().isBoolean())throw new IllegalArgumentException(name+" must be boolean");
        return value.getAsBoolean();
    }
    public long createWindow(String title,int width,int height,long flags) {
        return SDLVideo.SDL_CreateWindow(title,width,height,flags|SDLVideo.SDL_WINDOW_METAL);
    }
    public GpuDevice createDevice(String appName,int appVersion,GpuDebugOptions debug) throws BackendCreationException {
        try {
            return new FrontendGpuDevice(new MetalDevice(),debug);
        } catch (Throwable t) {
            throw failed("create its device", t);
        }
    }
}
