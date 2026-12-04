package dev.anneal.client.bench;

import com.google.gson.*;
import dev.anneal.client.AnnealClient;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.TitleScreen;
import jdk.jfr.Configuration;
import jdk.jfr.Recording;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

/** One-shot, in-game controlled experiment driver. Requests are local files, never network commands. */
public final class BenchmarkRunner {
    private final JsonObject config;
    private final JsonArray cases, results=new JsonArray();
    private final Path game=FabricLoader.getInstance().getGameDir();
    private final Path session;
    private final long started=System.nanoTime();
    private int index=-1;
    private int measuredTicks;
    private boolean opening, configured, waiting, capturing, exporting, finished;
    private volatile boolean serverReady;
    private boolean visibilityRebuilt;
    private boolean atlasReset;
    private boolean readinessRebuildRequested;
    private long readinessStableSince;
    private int readinessWaitingChunks=-1;
    private ZeroWaitingReadiness zeroWaitingReadiness;
    private long readinessStartedAt,readinessLastLog;
    private long settleUntil;
    private Recording recording;
    private java.util.concurrent.CompletableFuture<Void> reload;

    private BenchmarkRunner(JsonObject config) throws Exception {
        this.config=config; cases=config.getAsJsonArray("cases");
        if(cases==null||cases.isEmpty())throw new IllegalArgumentException("No benchmark cases");
        for(var item:cases) {
            JsonObject c=item.getAsJsonObject();
            int requested=requestedDistance(c);
            if(requested<2||requested>32)throw new IllegalArgumentException("Requested exact render distance "+requested+" exceeds supported 2..32");
            if(c.has("vsync")&&(!c.get("vsync").isJsonPrimitive()||
                    !c.getAsJsonPrimitive("vsync").isBoolean()||!c.get("vsync").getAsBoolean()))
                throw new IllegalArgumentException("VSync must remain enabled on this development machine");
            if(c.has("rebuild_visibility_after_seconds") && (number(c,"rebuild_visibility_after_seconds",0)<0 ||
                    number(c,"rebuild_visibility_after_seconds",0)+5>=integer(c,"warmup_seconds",30)))
                throw new IllegalArgumentException("Visibility rebuild must finish well before timed measurement");
            if(c.has("fixed_end_crystal_age")&&(!Double.isFinite(number(c,"fixed_end_crystal_age",0))||number(c,"fixed_end_crystal_age",0)<0||number(c,"fixed_end_crystal_age",0)>100000))
                throw new IllegalArgumentException("Fixed crystal age must be finite in 0..100000");
            if(c.has("require_zero_waiting_chunks")&&(!c.get("require_zero_waiting_chunks").isJsonPrimitive()
                    ||!c.getAsJsonPrimitive("require_zero_waiting_chunks").isBoolean()))
                throw new IllegalArgumentException("require_zero_waiting_chunks must be boolean");
        }
        String name=config.get("session").getAsString();
        if(!name.matches("[A-Za-z0-9_-]{1,80}"))throw new IllegalArgumentException("Unsafe session name");
        String world=config.get("world").getAsString();
        if(!world.matches("[A-Za-z0-9_-]{1,80}")||!Files.isDirectory(game.resolve("saves").resolve(world)))throw new IllegalArgumentException("World missing or unsafe name");
        session=game.resolve("anneal/sessions").resolve(name+"-"+Instant.now().toString().replace(':','-'));
        Files.createDirectories(session);
        Files.writeString(session.resolve("request.json"),new GsonBuilder().setPrettyPrinting().create().toJson(config));
        BenchmarkSceneControl.arm(bool(cases.get(0).getAsJsonObject(),"freeze_from_first_server_tick",false));
    }
    public static BenchmarkRunner load() {
        Path p=FabricLoader.getInstance().getGameDir().resolve("anneal-benchmark-request.json");
        if(!Files.exists(p))return null;
        try {
            var runner=new BenchmarkRunner(JsonParser.parseString(Files.readString(p)).getAsJsonObject());
            Files.move(p,p.resolveSibling("anneal-benchmark-consumed-"+System.currentTimeMillis()+".json"));
            AnnealClient.LOGGER.info("ANNEAL_SESSION_ARMED {}",runner.session);
            return runner;
        } catch(Exception e) { AnnealClient.LOGGER.error("Anneal benchmark request failed",e);return null; }
    }
    private static int integer(JsonObject j,String key,int fallback){return j.has(key)?j.get(key).getAsInt():fallback;}
    private static double number(JsonObject j,String key,double fallback){return j.has(key)?j.get(key).getAsDouble():fallback;}
    private static boolean bool(JsonObject j,String key,boolean fallback){return j.has(key)?j.get(key).getAsBoolean():fallback;}
    /** Profiling-only settings; this perturbs timing and is never a performance comparison. */
    /** Also used by the play recorder for a one-launch deep profile (anneal-jfr-deep-once.txt). */
    public static void enableDeepProfiling(Recording recording){
        recording.enable("jdk.ExecutionSample").withPeriod(java.time.Duration.ofMillis(1));
        recording.enable("jdk.NativeMethodSample").withPeriod(java.time.Duration.ofMillis(5));
        recording.enable("jdk.ObjectAllocationSample").with("throttle","2000/s").withStackTrace();
        recording.enable("jdk.GCPhaseConcurrent").withThreshold(java.time.Duration.ZERO);
        recording.enable("jdk.GCPhasePause").withThreshold(java.time.Duration.ZERO);
        recording.enable("jdk.GarbageCollection").withThreshold(java.time.Duration.ZERO);
        recording.enable("jdk.ZAllocationStall").withThreshold(java.time.Duration.ZERO);
        recording.enable("jdk.Compilation").withThreshold(java.time.Duration.ofMillis(1));
        recording.enable("jdk.Deoptimization").withStackTrace();
        recording.enable("jdk.ThreadPark").withThreshold(java.time.Duration.ofMillis(1)).withStackTrace();
        recording.enable("jdk.JavaMonitorEnter").withThreshold(java.time.Duration.ofMillis(1)).withStackTrace();
    }
    private static String string(JsonObject j,String key,String fallback){return j.has(key)?j.get(key).getAsString():fallback;}
    private static int requestedDistance(JsonObject c){
        if(!c.has("render_distance"))return 16;
        var value=c.get("render_distance");
        if(!value.isJsonPrimitive()||!value.getAsJsonPrimitive().isNumber())throw new IllegalArgumentException("Integer render_distance required");
        try{return value.getAsBigDecimal().intValueExact();}
        catch(ArithmeticException invalid){throw new IllegalArgumentException("Integer render_distance required",invalid);}
    }

    public void tick(Minecraft mc) {
        if(finished)return;
        // During a measurement, poll the stop file and the window's display once per
        // second instead of every tick: both are system calls on the render thread that
        // otherwise land inside measured frame intervals.
        boolean poll=!capturing||measuredTicks++%20==0;
        Path stop=game.resolve("anneal-stop-request");
        if(poll&&Files.exists(stop)) {
            try {Files.delete(stop);}catch(Exception e){AnnealClient.LOGGER.error("Removing stop request",e);}
            fail(mc,"Stopped by local experiment controller",null);return;
        }
        mc.options.pauseOnLostFocus=false;
        mc.getFramerateLimitTracker().onInputReceived(); // Explicit scripted activity, prevents AFK throttling.
        if(System.nanoTime()-started>integer(config,"timeout_seconds",1800)*1_000_000_000L){fail(mc,"Session timed out",null);return;}
        if(!opening&&mc.isGameLoadFinished()&&mc.gui.screen() instanceof TitleScreen) {
            BenchmarkDisplay.prepare(mc.getWindow().handle());
            opening=true;
            mc.createWorldOpenFlows().openWorld(config.get("world").getAsString(),()->fail(mc,"World opening cancelled",null));
            return;
        }
        if(mc.level==null||mc.player==null||mc.gui.screen()!=null||exporting)return;
        try {
            if(poll)BenchmarkDisplay.requireTarget(mc.getWindow().handle());
            if(!configured) {
                index++;
                if(index==cases.size()) {
                    CameraScenario.clear();BenchmarkSceneControl.clear();
                    finished=true; Files.writeString(session.resolve("results.json"),new GsonBuilder().setPrettyPrinting().create().toJson(results));
                    AnnealClient.LOGGER.info("ANNEAL_SESSION_PASS {}",session); mc.stop(); return;
                }
                JsonObject c=cases.get(index).getAsJsonObject();
                visibilityRebuilt=false;atlasReset=false;
                readinessRebuildRequested=false;readinessStableSince=0;readinessWaitingChunks=-1;
                zeroWaitingReadiness=bool(c,"require_zero_waiting_chunks",false)?new ZeroWaitingReadiness():null;
                readinessStartedAt=System.nanoTime();readinessLastLog=0;
                CameraScenario.configure(c);
                BenchmarkSceneControl.configure(bool(c,"fixed_light_flicker",false),(float)number(c,"fixed_end_crystal_age",Double.NaN),bool(c,"fixed_atlas_animation",false));
                BenchmarkSceneControl.configureBook(bool(c,"record_enchanting_book",false),bool(c,"fixed_enchanting_book",false));
                BenchmarkSceneControl.configureDiagnosticFog((float)number(c,"diagnostic_atmospheric_fog_end_blocks",Double.NaN));
                if(c.has("test_bob_amplitude"))mc.options.bobView().set(true);
                mc.options.enableVsync().set(true);
                mc.options.framerateLimit().set(integer(c,"fps_limit",260));
                mc.options.renderDistance().set(requestedDistance(c));
                mc.options.simulationDistance().set(integer(c,"simulation_distance",5));
                if(c.has("improved_transparency"))mc.options.improvedTransparency().set(bool(c,"improved_transparency",false));
                // OptionInstance.set does not send the requested view distance.
                // Waiting first can deadlock against the previous case's server
                // tracking radius; keep the existing post-readiness disk save.
                mc.options.broadcastOptions();
                if(mc.options.renderDistance().get()!=requestedDistance(c))
                    throw new IllegalStateException("Render-distance option rejected requested "+requestedDistance(c)+"; configured "+mc.options.renderDistance().get());
                if(c.has("logical_width")||c.has("logical_height"))
                    mc.getWindow().setWindowed(integer(c,"logical_width",854),integer(c,"logical_height",480));
                StageProfiler.gpuEnabled=bool(c,"gpu_timestamps",true);
                StageProfiler.threadCpuEnabled=bool(c,"thread_cpu",false);
                serverReady=false;
                var server=mc.getSingleplayerServer();
                if(server==null)throw new IllegalStateException("Singleplayer server missing");
                String teleport=String.format(java.util.Locale.ROOT,"tp @a %.3f %.3f %.3f %.3f %.3f",number(c,"x",4.5),number(c,"y",118),number(c,"z",5.5),number(c,"yaw",0),number(c,"pitch",15));
                server.execute(()->{
                    var source=server.createCommandSourceStack();
                    var commands=server.getCommands();
                    commands.performPrefixedCommand(source,"tick unfreeze");
                    commands.performPrefixedCommand(source,"gamemode "+string(c,"gamemode","spectator")+" @a");
                    commands.performPrefixedCommand(source,"time set "+string(c,"time","noon"));
                    commands.performPrefixedCommand(source,"weather "+string(c,"weather","clear"));
                    if(c.has("setup_commands"))for(var command:c.getAsJsonArray("setup_commands"))commands.performPrefixedCommand(source,command.getAsString());
                    commands.performPrefixedCommand(source,teleport);
                    if(bool(c,"freeze",true))commands.performPrefixedCommand(source,"tick freeze");
                    serverReady=true;
                });
                configured=true; waiting=true; settleUntil=System.nanoTime()+integer(c,"settle_seconds",5)*1_000_000_000L;
                reload=bool(c,"reload_resources",false)?mc.reloadResourcePacks():null;
                AnnealClient.LOGGER.info("ANNEAL_CASE_CONFIGURED {}",c);
            }
            if(waiting&&serverReady&&(reload==null||reload.isDone())&&System.nanoTime()>=settleUntil) {
                if(reload!=null){reload.join();reload=null;}
                JsonObject c=cases.get(index).getAsJsonObject();
                if(mc.options.renderDistance().get()!=requestedDistance(c))
                    throw new IllegalStateException("Render-distance option rejected requested "+requestedDistance(c)+"; configured "+mc.options.renderDistance().get());
                if(mc.options.getEffectiveRenderDistance()!=requestedDistance(c)){
                    long now=System.nanoTime();
                    if(readinessLastLog==0||now-readinessLastLog>=5_000_000_000L){
                        readinessLastLog=now;
                        AnnealClient.LOGGER.info("ANNEAL_RENDER_DISTANCE_WAIT requested={} configured={} effective={} ceiling={}",
                                requestedDistance(c),mc.options.renderDistance().get(),mc.options.getEffectiveRenderDistance(),32);
                    }
                    return;
                }
                // The frozen-world caller skips TextureManager.tick entirely.
                // Explicitly upload frame zero after loading/reload, not merely
                // cancel future animation ticks at an arbitrary previous phase.
                if(!atlasReset){BenchmarkSceneControl.resetAtlases(mc);atlasReset=true;}
                if(bool(c,"settle_visibility",false)||zeroWaitingReadiness!=null){
                    var state=SceneReadiness.observe(mc);
                    if(zeroWaitingReadiness!=null){
                        var task=((dev.anneal.client.mixin.OcclusionGraphAccessor)mc.levelRenderer.sectionOcclusionGraph()).anneal$fullUpdateTask();
                        long now=System.nanoTime();
                        var action=zeroWaitingReadiness.observe(now,state.dispatcherEmpty(),state.settled(),state.fullUpdateFailed(),state.waitingForChunks(),task);
                        if(readinessLastLog==0||now-readinessLastLog>=5_000_000_000L){
                            readinessLastLog=now;
                            AnnealClient.LOGGER.info("ANNEAL_ZERO_WAITING_STATE case={} age_seconds={} state={} task_identity={} evidence={}",
                                    c.get("name"), (now-readinessStartedAt)/1_000_000_000L,state,System.identityHashCode(task),zeroWaitingReadiness.evidence());
                        }
                        if(action==ZeroWaitingReadiness.Action.FAILED)throw new IllegalStateException("Full visibility rebuild failed while requiring zero waiting chunks");
                        if(action==ZeroWaitingReadiness.Action.PREZERO_REBUILD){
                            mc.levelRenderer.sectionOcclusionGraph().invalidate();
                            AnnealClient.LOGGER.info("ANNEAL_ZERO_WAITING_PREZERO_REBUILD {} {}",state,zeroWaitingReadiness.evidence());return;
                        }
                        if(action==ZeroWaitingReadiness.Action.REBUILD){
                            mc.levelRenderer.sectionOcclusionGraph().invalidate();
                            AnnealClient.LOGGER.info("ANNEAL_ZERO_WAITING_REBUILD {}",zeroWaitingReadiness.evidence());return;
                        }
                        if(action!=ZeroWaitingReadiness.Action.READY)return;
                        AnnealClient.LOGGER.info("ANNEAL_ZERO_WAITING_READY {} {}",state,zeroWaitingReadiness.evidence());
                    }else{
                        if(!readinessRebuildRequested){
                            if(!state.dispatcherEmpty())return;
                            mc.levelRenderer.sectionOcclusionGraph().invalidate();readinessRebuildRequested=true;return;
                        }
                        if(!state.settled()||state.waitingForChunks()!=readinessWaitingChunks){
                            readinessStableSince=0;readinessWaitingChunks=state.waitingForChunks();return;
                        }
                        long now=System.nanoTime();if(readinessStableSince==0)readinessStableSince=now;
                        if(now-readinessStableSince<2_000_000_000L)return;
                    }
                    AnnealClient.LOGGER.info("ANNEAL_SCENE_QUEUES_SETTLED {}",state);
                }
                // Frozen-server weather does not ramp after a /weather command. An explicit
                // optional level gives both backends the same precipitation input.
                if(c.has("rain_level"))mc.level.setRainLevel((float)number(c,"rain_level",0));
                mc.options.save();
                AnnealClient.LOGGER.info("ANNEAL_RENDER_DISTANCE_READY requested={} effective={} ceiling={}",
                        requestedDistance(c),mc.options.getEffectiveRenderDistance(),32);
                if(bool(c,"jfr",false)) {
                    recording=new Recording(Configuration.getConfiguration("profile"));
                    // "jfr_deep" resolves millisecond-scale hiccups: 1 ms Java sampling,
                    // native sampling, allocation samples, GC phases and JIT events.
                    if(bool(c,"jfr_deep",false))enableDeepProfiling(recording);
                    // As in the play recorder: no periodic events that hold a safepoint for milliseconds.
                    recording.disable("jdk.ClassLoaderStatistics");
                    recording.disable("jdk.ThreadDump");
                    recording.setName("Anneal-"+c.get("name").getAsString()); recording.start();
                }
                CameraScenario.beforeFrame();
                JsonObject captureCase=c;
                if(zeroWaitingReadiness!=null){captureCase=c.deepCopy();captureCase.add("zero_waiting_readiness",new Gson().toJsonTree(zeroWaitingReadiness.evidence()));}
                FrameCapture.start(integer(c,"warmup_seconds",30),integer(c,"measurement_seconds",30),captureCase);
                waiting=false;capturing=true;
            }
            if(capturing&&FrameCapture.isActive()) {
                JsonObject c=cases.get(index).getAsJsonObject();
                double elapsed=FrameCapture.elapsedSeconds();
                if(!visibilityRebuilt&&c.has("rebuild_visibility_after_seconds")&&elapsed>=number(c,"rebuild_visibility_after_seconds",0)) {
                    if(elapsed>=integer(c,"warmup_seconds",30)-5)throw new IllegalStateException("Warmup stalled before visibility refresh; capture rejected");
                    mc.levelRenderer.sectionOcclusionGraph().invalidate();
                    visibilityRebuilt=true;
                    AnnealClient.LOGGER.info("ANNEAL_VISIBILITY_REBUILD warmup_seconds={} dispatcher_queue_empty={}",elapsed,mc.levelRenderer.hasRenderedAllSections());
                }
                CameraRoute.apply(mc,c,elapsed);
            }
            if(capturing&&!FrameCapture.isActive()&&FrameCapture.lastResult()!=null) {
                capturing=false;exporting=true;Path out=FrameCapture.lastResult();
                if(recording!=null){recording.stop();recording.dump(out.resolve("profile.jfr"));recording.close();recording=null;}
                JsonObject result=cases.get(index).getAsJsonObject().deepCopy(); result.addProperty("directory",out.toString());
                result.addProperty("sections_compiled",mc.levelRenderer.hasRenderedAllSections());
                result.add("end_environment",FrameCapture.environment()); results.add(result);
                Files.writeString(session.resolve("results.json"),new GsonBuilder().setPrettyPrinting().create().toJson(results));
                Screenshot.takeScreenshot(mc.gameRenderer.mainRenderTarget(),image->{
                    try(image){image.writeToFile(out.resolve("world.png"));}
                    catch(Exception e){AnnealClient.LOGGER.error("Benchmark screenshot failed",e);}
                    mc.execute(()->{exporting=false;configured=false;});
                });
                AnnealClient.LOGGER.info("ANNEAL_CASE_PASS {} {}",result.get("name"),out);
            }
        } catch(Exception e){fail(mc,"Benchmark case failed",e);}
    }
    private void fail(Minecraft mc,String message,Exception error) {
        CameraScenario.clear();BenchmarkSceneControl.clear();
        finished=true;
        if(recording!=null){recording.close();recording=null;}
        AnnealClient.LOGGER.error("ANNEAL_SESSION_FAIL: "+message,error);mc.stop();
    }
}
