package dev.anneal.client.metal;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import dev.anneal.client.AnnealClient;
import dev.anneal.client.play.PlayRecorder;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelTargetBundle;
import net.minecraft.resources.Identifier;

/**
 * {@code prewarm_pipelines} (default on): vanilla's render pipelines compile before their first use, so the render
 * thread never joins a compile in game.
 *
 * <p>Vanilla's reload precompiles {@code RenderPipelines.requiredPipelines()}, the values of a map keyed by location.
 * Pipelines that share a location overwrite each other there: {@code ITEM_CUTOUT} and {@code ITEM_CUTOUT_GLINT} lose to
 * {@code ITEM_CUTOUT_GLINT_SPECIAL}, {@code ITEM_TRANSLUCENT_GLINT} to its {@code _SPECIAL}. Those three compile at
 * first use inside {@code PipelineCache.get}, which joins on its caller.
 *
 * <ul>
 * <li>{@code RenderPipelinesMixin} records every registration (not the map's values). The optional list the reload
 * compiles then gets the registered pipelines that neither list holds, by identity. They compile on the reload's own
 * workers, in parallel with the rest, and vanilla's {@code apply} inserts them with the others. Optional, so a failed
 * compile only warns and the pipeline compiles at first use, as before. {@code FrontendGpuDeviceMixin} turns an
 * asynchronous compile that throws into "not compiled" for these pipelines alone (an exception would fail the whole
 * reload) and times each. Only that future is covered: {@code finishCompile} runs un-isolated on the reload executor
 * (trivial on Metal, a real program link on the OpenGL comparison instance).
 * <li>Post chains build their pipelines when first loaded (blur on the first blurred screen, entity_outline on the
 * first glowing entity), always on the render thread. After a reload, {@link #tick} loads them through
 * {@code ShaderManager.getPostChain} with the arguments vanilla passes, one chain per tick, once the loading overlay is
 * gone and no world is being played (the title screen, or a pause screen: {@link #held}). The cache then holds the
 * same {@code PostChain} objects the frames look up. A load that fails leaves vanilla's state alone: no
 * {@code Optional.empty()} in the chain cache and no resource-pack recovery ({@code ShaderManagerMixin}), so the first
 * real use fails and recovers exactly as in vanilla.
 * </ul>
 * Compile results are the same either way, only earlier, so rendering does not change. Everything here is best effort:
 * a failure is logged and leaves vanilla's lazy path in charge.
 */
public final class PipelinePrewarm {
    private static volatile boolean enabled=true;
    /** Every pipeline handed to a RenderPipelines.register*, once each, in order. Both lock on the list (written during class init). */
    private static final List<RenderPipeline> registered=new ArrayList<>();
    private static final Set<RenderPipeline> registeredIds=identitySet();
    // The reload in flight, then the last one (render thread; the first two are read by compile callbacks on workers).
    private static volatile Set<RenderPipeline> handedIds=identitySet();
    /** True while the reload submits its compiles: from building the lists until apply starts or the reload ends (however it ends). */
    private static volatile boolean reloading;
    private static List<RenderPipeline> handed=List.of();
    /** Per handed pipeline: nanoseconds from submitting its compile to its completion (queue wait included), and 1 if it succeeded. */
    private static final Map<RenderPipeline,long[]> compiles=new IdentityHashMap<>();
    private static int skipped,vanilla,inserted,reloads;
    // Reload timeline: lists built, apply entered; then the two spans of the last reload (list to apply, apply itself).
    private static long listedAt,applyAt,listedToApplyNanos,applyNanos;
    // Post chains: whether any are left, the next index into Chains.ALL, what this reload's steps found.
    private static boolean armed;
    private static int nextChain;
    private static volatile boolean stepping;
    private static final List<ChainResult> chainResults=new ArrayList<>();
    private static final ArrayDeque<Object[]> pending=new ArrayDeque<>();
    private static boolean failureLogged;
    private static volatile String failureReason="", noticeFailure="";
    private static volatile Throwable firstFailure;
    private static volatile long noticeEpoch;

    private PipelinePrewarm(){}

    /** A post chain vanilla loads lazily, with the target set it loads it with (so it validates the same way). */
    private record Chain(Identifier id,Set<Identifier> targets,boolean blur){}
    private record ChainResult(Identifier id,boolean ok,long nanos){}
    /** Loads one chain; false when it is absent or not valid for the targets (vanilla then decides at first use). */
    interface Loader{boolean load(Identifier id,Set<Identifier> targets);}
    /** Lazy, so registration during RenderPipelines' class init touches no other game class. */
    private static final class Chains{
        static final List<Chain> ALL=List.of(
            new Chain(Identifier.withDefaultNamespace("blur"),LevelTargetBundle.MAIN_TARGETS,true),
            new Chain(Identifier.withDefaultNamespace("entity_outline"),LevelTargetBundle.OUTLINE_TARGETS,false));
    }

    public static synchronized void configure(JsonObject json){
        applyEnabled(!dev.anneal.BuildProfile.DEVELOPMENT || MetalBackend.flag(json,"prewarm_pipelines",true));
    }
    public static boolean enabled(){return enabled;}
    /** Applies from the next resource reload (pipelines) and the next tick (post chains). */
    public static synchronized void setEnabled(boolean on){
        if(dev.anneal.BuildProfile.DEVELOPMENT)applyEnabled(on);
    }
    private static void applyEnabled(boolean on){
        if(on){
            noticeEpoch++;failureLogged=false;failureReason="";noticeFailure="";firstFailure=null;
            dev.anneal.client.support.Notices.dismiss("pipeline-prewarm");
        }
        enabled=on;
    }
    /**
     * True only while {@link #tick} loads a post chain (render thread). Its compile waits are deliberate, not misses, and a
     * load that fails is not vanilla's failure yet: it neither caches the failure nor asks for pack recovery ({@code ShaderManagerMixin}).
     */
    public static boolean stepping(){return stepping;}

    private static <T> Set<T> identitySet(){return Collections.newSetFromMap(new IdentityHashMap<>());}

    // ---------------------------------------------------------------- registration and the reload's lists

    public static void collect(RenderPipeline pipeline){if(pipeline!=null)synchronized(registered){if(registeredIds.add(pipeline))registered.add(pipeline);}}

    /** Marks the start of vanilla's 26.4.1 precompile list construction during a resource reload. */
    public static void listingStarted(){
        listedAt=System.nanoTime();applyAt=0;skipped=0;inserted=0;
        handed=List.of();handedIds=identitySet();reloading=false;
    }

    /** The registered items (each once, in order) that neither list holds by identity: what vanilla's precompile skips. */
    static <T> List<T> skippedBy(Collection<? extends T> registered,Collection<? extends T> required,Collection<? extends T> optional){
        Set<T> known=identitySet();
        known.addAll(required);known.addAll(optional);
        var out=new ArrayList<T>();
        for(T item:registered)if(item!=null&&known.add(item))out.add(item);
        return out;
    }

    /**
     * {@code RenderPipelines.optionalPipelines()}'s result with the pipelines vanilla skips appended. Called once per
     * reload on the reload executor, before the compile futures are created, so the extras compile with the rest.
     */
    public static List<RenderPipeline> withSkipped(List<RenderPipeline> optional,List<RenderPipeline> required){
        long receipt=noticeEpoch;
        try{
            List<RenderPipeline> all;
            synchronized(registered){all=new ArrayList<>(registered);}
            var extra=skippedBy(all,required,optional);
            skipped=extra.size();vanilla=required.size()+optional.size();inserted=0;listedAt=System.nanoTime();applyAt=0;
            handed=enabled?extra:List.of();
            synchronized(compiles){compiles.clear();}
            Set<RenderPipeline> ids=identitySet();ids.addAll(handed);handedIds=ids;
            reloading=!handed.isEmpty();
            if(handed.isEmpty())return optional;
            var out=new ArrayList<RenderPipeline>(optional.size()+handed.size());
            out.addAll(optional);out.addAll(handed);
            return Collections.unmodifiableList(out);
        }catch(RuntimeException e){
            // Nothing reaches this reload, so no compile may be wrapped, whatever an earlier listing left behind.
            reloading=false;handed=List.of();handedIds=identitySet();
            failed(receipt,"listing the pipelines vanilla skips",e);return optional;
        }
    }

    /**
     * {@code FrontendGpuDevice.compilePipeline}'s future, for the reload only: a handed pipeline's compile is timed, and a
     * compile that throws becomes "not compiled" (apply then warns that an optional program failed, and the first use
     * compiles it as vanilla would). Anything else, including every compile after the reload, comes back unchanged. This
     * covers the asynchronous compile only; {@code finishCompile} runs on the reload executor, un-isolated.
     */
    public static CompletableFuture<CompiledRenderPipeline.Pending> isolate(RenderPipeline pipeline,CompletableFuture<CompiledRenderPipeline.Pending> compile){
        if(!reloading||!handedIds.contains(pipeline))return compile;
        long start=System.nanoTime(),receipt=noticeEpoch;
        return compile.handle((pending,error)->{
            synchronized(compiles){compiles.put(pipeline,new long[]{System.nanoTime()-start,error==null?1:0});}
            if(error==null)return pending;
            failed(receipt,"compiling "+pipeline.getLocation(),error);
            return CompiledRenderPipeline.Pending.NULL;
        });
    }

    /** {@code PipelineCache.insert}: counts the handed pipelines that reached the cache. */
    public static void inserted(RenderPipeline pipeline){if(handedIds.contains(pipeline))inserted++;}

    /**
     * {@code ShaderManager.apply} starts. Every compile of the reload has finished by now, so the handed pipelines are no
     * longer wrapped, also when apply goes on to throw (it does when a required program failed, and then never returns).
     */
    public static void applying(){reloading=false;applyAt=System.nanoTime();}

    /**
     * The reload's future, hooked when {@code ShaderManager.reload} returns it: however it completes, the wrapping ends.
     * A reload that fails before {@code apply} never reaches {@link #applying}. Reloads do not normally overlap
     * ({@code Minecraft.reloadResourcePacks} defers a manual one while a loading overlay is up, and a recovery reload starts
     * from the failed one's overlay), so a completion belongs to the window it closes.
     */
    public static void watchReload(CompletableFuture<?> reload){
        if(reload!=null)reload.whenComplete((result,error)->reloading=false);
    }

    /** {@code ShaderManager.apply} returned: the new cache is live. Reports the reload and arms the post chains. */
    public static void applied(){
        reloading=false;   // first, before anything below can throw
        try{
            reloads++;
            long now=System.nanoTime();
            listedToApplyNanos=listedAt==0||applyAt==0?0:applyAt-listedAt;
            applyNanos=applyAt==0?0:now-applyAt;
            var data=new JsonObject();
            data.addProperty("enabled",enabled);data.addProperty("registered",registeredCount());
            data.addProperty("vanilla_precompiled",vanilla);data.addProperty("skipped_by_vanilla",skipped);
            data.addProperty("handed",handed.size());data.addProperty("inserted",inserted);
            var where=new JsonArray();for(var p:handed)where.add(String.valueOf(p.getLocation()));
            var compile=compileMicros();
            data.add("locations",where);data.add("compile_us",compile);
            data.addProperty("listed_to_apply_us",listedToApplyNanos/1000);data.addProperty("apply_us",applyNanos/1000);
            report("pipeline_prewarm",data);
            AnnealClient.LOGGER.info("Anneal pipeline prewarm {}: vanilla's precompile skips {} of {} registered pipelines; {} joined the reload and {} reached "
                +"the cache (compiles {} us from submission to completion); {} ms from building the pipeline lists to apply (every compile, then the wait "
                +"for the other reload listeners), apply itself {} us",
                enabled?"on":"off",skipped,registeredCount(),handed.size(),inserted,compile,listedToApplyNanos/1_000_000,applyNanos/1000);
            arm();
        }catch(RuntimeException e){failed("reporting the reload",e);}
    }

    /** Per handed pipeline, in order: submission-to-completion microseconds of its compile, negative when it failed or did not finish. */
    private static JsonArray compileMicros(){
        var out=new JsonArray();
        synchronized(compiles){
            for(var p:handed){var r=compiles.get(p);out.add(r==null?-1:r[1]==1?r[0]/1000:-1);}
        }
        return out;
    }

    // ---------------------------------------------------------------- post chains

    /** End of every client tick (render thread): at most one post chain per tick, never inside a gameplay tick ({@link #held}). */
    public static void tick(Minecraft mc){
        try{
            flushReports();
            if(!armed)return;
            var screen=mc.gui.screen();
            step(held(mc.gui.overlay()!=null,mc.level!=null,screen!=null&&screen.isPauseScreen()),mc.options.getMenuBackgroundBlurriness()>=1,(id,targets)->{
                var shaders=mc.getShaderManager();
                return shaders.getAvailablePostEffects().anyMatch(id::equals)&&shaders.isPostEffectValid(id,targets)&&shaders.getPostChain(id,targets)!=null;
            });
        }catch(RuntimeException|LinkageError t){armed=false;stepping=false;failed("loading a post chain",t);}
    }

    /**
     * Whether loading a post chain now would land in a gameplay tick: a loading overlay is up (a reload is still going), or
     * a world is running without a pause screen. Vanilla loads blur at the first blurred screen and entity_outline at the
     * first glowing entity, so in a world the prewarm waits for a pause screen (where vanilla loads blur anyway) or for the
     * title screen, and is never worse than vanilla. After startup the title screen is where it runs.
     */
    static boolean held(boolean overlay,boolean level,boolean pauseScreen){return overlay||level&&!pauseScreen;}

    /** The post chains are due again (a reload replaced the cache); with the option off there is nothing to load. */
    static void arm(){armed=enabled;nextChain=0;chainResults.clear();}

    /** One step: the next chain, unless it is {@link #held}. Blur is skipped when no menu is blurred. */
    static void step(boolean held,boolean blurry,Loader loader){
        if(!armed)return;
        if(!enabled){armed=false;return;}
        if(held)return;
        var chains=Chains.ALL;
        while(nextChain<chains.size()){
            var chain=chains.get(nextChain++);
            if(chain.blur()&&!blurry)continue;
            long start=System.nanoTime();boolean ok;
            stepping=true;
            try{ok=loader.load(chain.id(),chain.targets());}finally{stepping=false;}
            long took=System.nanoTime()-start;
            chainResults.add(new ChainResult(chain.id(),ok,took));
            var data=new JsonObject();
            data.addProperty("id",String.valueOf(chain.id()));data.addProperty("ok",ok);data.addProperty("us",took/1000);
            report("pipeline_prewarm_chain",data);
            break;   // one chain per tick
        }
        if(nextChain>=chains.size())armed=false;
    }

    static boolean armed(){return armed;}
    static int chainsLoaded(){return chainResults.size();}

    /** Contracts only: back to the state of a fresh launch (option on, nothing registered, no reload seen). */
    static void resetForTests(){
        synchronized(registered){registered.clear();registeredIds.clear();}
        handedIds=identitySet();handed=List.of();reloading=false;synchronized(compiles){compiles.clear();}
        skipped=vanilla=inserted=reloads=0;listedAt=applyAt=listedToApplyNanos=applyNanos=0;
        armed=false;nextChain=0;stepping=false;chainResults.clear();pending.clear();failureLogged=false;enabled=true;
        failureReason="";noticeFailure="";firstFailure=null;noticeEpoch++;
        dev.anneal.client.support.Notices.dismiss("pipeline-prewarm");
    }

    // ---------------------------------------------------------------- reporting

    static int registeredCount(){synchronized(registered){return registered.size();}}

    /** Recorder events wait until the recorder runs (the startup reload can finish before its first frame). */
    private static void report(String name,JsonObject data){
        if(pending.size()<32)pending.add(new Object[]{name,data});
        flushReports();
    }

    private static void flushReports(){
        if(dev.anneal.BuildProfile.DEVELOPMENT)while(!pending.isEmpty()&&PlayRecorder.recording()){
            var next=pending.peek();
            if(!PlayRecorder.diagnostic((String)next[0],(JsonObject)next[1]))return;
            pending.poll();
        }
    }

    private static synchronized void failed(String what,Throwable t){failed(noticeEpoch,what,t);}

    private static synchronized void failed(long receipt,String what,Throwable t){
        if(receipt!=noticeEpoch||failureLogged)return;
        failureLogged=true;firstFailure=t;failureReason=what+": "+t;
        try{AnnealClient.LOGGER.warn("Anneal pipeline prewarm failed while "+what+"; vanilla's lazy compile stays in charge",t);}
        catch(RuntimeException|LinkageError reporting){if(reporting!=t)t.addSuppressed(reporting);}
        if(receipt!=noticeEpoch||firstFailure!=t)return;
        try{dev.anneal.client.support.Notices.warn("pipeline-prewarm", "Pipeline prewarming did not finish", failureReason);}
        catch(RuntimeException|LinkageError reporting){
            if(receipt==noticeEpoch&&firstFailure==t)noticeFailure=reporting.toString();
            if(reporting!=t)t.addSuppressed(reporting);
        }
    }

    /** Session-end view: the last reload's numbers and post chains. */
    public static JsonObject diagnostics(){
        var out=new JsonObject();
        out.addProperty("enabled",enabled);out.addProperty("registered",registeredCount());out.addProperty("reloads",reloads);
        out.addProperty("failure",failureReason);out.addProperty("notice_failure",noticeFailure);
        out.addProperty("vanilla_precompiled",vanilla);out.addProperty("skipped_by_vanilla",skipped);
        out.addProperty("handed",handed.size());out.addProperty("inserted",inserted);out.add("compile_us",compileMicros());
        out.addProperty("listed_to_apply_us",listedToApplyNanos/1000);out.addProperty("apply_us",applyNanos/1000);
        var chains=new JsonArray();
        for(var r:chainResults){var o=new JsonObject();o.addProperty("id",String.valueOf(r.id()));o.addProperty("ok",r.ok());o.addProperty("us",r.nanos()/1000);chains.add(o);}
        out.add("post_chains",chains);
        out.addProperty("scope","Numbers of the last resource reload (reloads counts them all). listed_to_apply_us runs from building the pipeline lists to the "
            +"start of ShaderManager.apply: every pipeline compile of the reload (not only the handed ones), then the wait at the preparation barrier for the slowest "
            +"of all other reload listeners, then the wait for the main thread. It bounds the compiles from above and cannot tell how long they took. apply_us is "
            +"apply itself (the cache fill on the main thread). compile_us is per handed pipeline, from submitting its compile to its completion on a worker "
            +"(queue wait included; -1 failed). Post-chain loads run on the render thread after the loading overlay, at the title screen or a pause screen.");
        return out;
    }
}
