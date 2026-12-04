package dev.anneal.client.play;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.anneal.client.AnnealClient;
import dev.anneal.client.bench.FrameCapture;
import dev.anneal.client.bench.StageProfiler;
import dev.anneal.client.metal.MetalMetrics;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.locks.LockSupport;
import java.util.zip.GZIPOutputStream;

/**
 * Developer-only recording of gameplay.
 *
 * <p>One row per {@code Minecraft.renderFrame} with nested stage timings and counters, native
 * Metal command-buffer GPU times and per-frame native CPU scopes, a per-second game and JVM
 * context, an event log and a JFR profile. The render thread only fills preallocated arrays and
 * hands off small batches once per second; formatting, compression, file I/O and JFR run on a
 * background thread. Any recorder error disables the recorder rather than reaching the game loop.
 * Not started for scripted benchmark or smoke sessions; paused while a benchmark capture owns
 * the native metrics.
 */
public final class PlayRecorder {
    private static final int CAPACITY=1<<13,MASK=CAPACITY-1;
    static final int FRAME_START=0,FRAME_END=1,PREVIOUS_END=2,THREAD_CPU=3,FLAGS=4,VISIBLE_SECTIONS=5,
        SECTION_UPDATES=6,ENTITIES=7,BLOCK_ENTITIES=8,GAME_CLOCK=9,PLANNED_DISPLAY=10,CORE_START=11,CORE_END=12,ALLOCATED=13,FIXED=14;
    /** First column of the keep-warm block, after the stage times. */
    static final int WARM=FIXED+PlayStages.COUNTERS+PlayStages.COUNT;
    /**
     * Keep-warm state per row from GpuKeepWarm.sample, -1 off the Metal
     * backend: warm_on native switch state (0/1); warm_submits dispatches submitted, warm_gpu_us GPU microseconds of
     * dispatches completed, warm_skips ticks skipped busy (2 in flight) or idle (no present for 500 ms), warm_blocked ticks
     * auto mode held back (battery, display under 200 Hz, uncapped preview), all since the previous row; warm_iterations the
     * kernel length now; warm_since_submit_us microseconds from the last submission to this row's frame end. Keep-warm
     * running: about 1e6 / period_us submits per second and ~work_us GPU microseconds each; stopped: warm_on 1 with no
     * submits, skips or blocks while warm_since_submit_us grows.
     */
    static final String[] WARM_NAMES={"warm_on","warm_submits","warm_gpu_us","warm_iterations","warm_skips","warm_blocked",
        "warm_since_submit_us"};
    static final int WIDTH=WARM+WARM_NAMES.length;
    static final String[] FIXED_NAMES={"frame_start_ns","frame_end_ns","previous_frame_end_ns","render_thread_cpu_ns",
        "flags","visible_sections","section_updates","entities","block_entities","game_clock_ns","planned_display_ns",
        "render_core_start","render_core_end","render_alloc_bytes"};
    public static final int FLAG_SCREEN=1,FLAG_UNFOCUSED=2,FLAG_NO_LEVEL=4,FLAG_PAUSED=8,FLAG_OVERLAY=16,FLAG_BENCHMARK_CAPTURE=32;
    private static final String CONTEXT_HEADER="time_ns,in_world,multiplayer,dimension,x,y,z,yaw,pitch,render_distance,"
        +"simulation_distance,loaded_chunks,entities,compile_queue,free_buffers,rx_packets_avg,tx_packets_avg,ping_ms,"
        +"game_time,vanilla_fps,screen,focused,vsync,framerate_limit,thermal_state,low_power";
    private static final long SECOND=1_000_000_000L;

    private static final long[] ring=new long[CAPACITY*WIDTH];
    private static volatile long published;
    private static final ConcurrentLinkedQueue<Object> queue=new ConcurrentLinkedQueue<>();

    private static Path gameDir;
    private static boolean enabled;

    // Render thread only.
    private static boolean started,nativeArmed,captureWasActive,environmentPending,threadCpu;
    private static long frameStart,previousEnd,previousCpu=-1,lastSecond,joinedAt;
    private static int coreStart=-1;
    /** The render thread's QoS class when recording began (session.json render_thread_qos). */
    private static volatile String renderQos="unknown";
    /** The render thread's allocated-bytes counter at the previous frame end (-1: unavailable). */
    private static long previousAllocated=-1;
    /** Keep-warm counter samples at this and the previous row (render thread; deltas need a previous sample). */
    private static final long[] warmNow=new long[dev.anneal.client.metal.GpuKeepWarm.S_COUNT],
        warmPrevious=new long[dev.anneal.client.metal.GpuKeepWarm.S_COUNT];
    private static boolean warmPrimed;
    private static Object lastLevel;
    private static final ThreadMXBean threads=ManagementFactory.getThreadMXBean();
    /** Exact per-thread allocation counters (HotSpot), or null. Declared after {@link #threads}: static order. */
    private static final com.sun.management.ThreadMXBean ALLOCATION=
        threads instanceof com.sun.management.ThreadMXBean bean&&bean.isThreadAllocatedMemorySupported()?bean:null;

    // Shared with the writer thread.
    private static volatile boolean failed,stopRequested;
    private static volatile Throwable firstFailure,firstNativeFailure;
    private static volatile String failureReason="",noticeFailure="",nativeFailureReason="",nativeNoticeFailure="",cleanupFailure="";
    private static volatile Path sessionDir;
    private static volatile long rowsWritten,rowsDropped;
    private static volatile String jfrState="not started";
    private static Thread writer;

    private record NativeBatch(long[] commandBuffers,long[] frameScopes,long[] presentations){}
    private static int extractedEntities,extractedBlockEntities;
    private record ContextLine(String csv){}

    private PlayRecorder(){}

    public static void configure(Path dir,boolean on){gameDir=dir;enabled=on;}
    /** The effective launch decision, including developer and scripted-session gates. */
    public static boolean configured(){return enabled;}

    /** Render thread, at {@code renderFrame} HEAD. */
    public static void frameStart(long now){
        if(!enabled||failed)return;
        try{
            if(!started){renderQos=CpuCore.qosSelf();begin(now);}
            frameStart=now;
            coreStart=CpuCore.current();
            if(nativeArmed&&!FrameCapture.isActive())MetalMetrics.frame(now);
        }catch(Throwable t){fail("frame start",t);}
    }

    /** Render thread, at {@code renderFrame} RETURN. Publishes one row. */
    public static void frameEnd(long now){
        if(!started)return;
        if(failed){shutDownAfterFailure();return;}
        try{
            Minecraft mc=Minecraft.getInstance();
            long cpu=threadCpu?threads.getCurrentThreadCpuTime():-1;
            boolean capture=FrameCapture.isActive();
            long row=published;
            int base=(int)(row&MASK)*WIDTH;
            long[] r=ring;
            r[base+FRAME_START]=frameStart;
            r[base+FRAME_END]=now;
            r[base+PREVIOUS_END]=previousEnd;
            r[base+THREAD_CPU]=cpu>=0&&previousCpu>=0?cpu-previousCpu:-1;
            r[base+FLAGS]=(mc.gui.screen()!=null?FLAG_SCREEN:0)|(!mc.getWindow().isFocused()?FLAG_UNFOCUSED:0)
                |(mc.level==null?FLAG_NO_LEVEL:0)|(mc.isPaused()?FLAG_PAUSED:0)|(mc.gui.overlay()!=null?FLAG_OVERLAY:0)
                |(capture?FLAG_BENCHMARK_CAPTURE:0);
            r[base+VISIBLE_SECTIONS]=StageProfiler.visibleSections;
            var levelState=mc.gameRenderer.gameRenderState().levelRenderState;
            r[base+SECTION_UPDATES]=levelState.sectionUpdateRenderStates.size();
            r[base+ENTITIES]=extractedEntities;
            r[base+BLOCK_ENTITIES]=extractedBlockEntities;
            r[base+GAME_CLOCK]=0;
            r[base+PLANNED_DISPLAY]=0;
            r[base+CORE_START]=coreStart;
            r[base+CORE_END]=CpuCore.current();
            long allocated=ALLOCATION!=null?ALLOCATION.getCurrentThreadAllocatedBytes():-1;
            r[base+ALLOCATED]=allocated>=0&&previousAllocated>=0?allocated-previousAllocated:-1;
            previousAllocated=allocated;
            extractedEntities=0;
            extractedBlockEntities=0;
            PlayStages.drainInto(r,base+FIXED);
            warmColumns(r,base+WARM,now);
            published=row+1;
            previousEnd=now;
            previousCpu=cpu;
            if(mc.level!=lastLevel)levelChanged(mc,now);
            if(now-lastSecond>=SECOND){lastSecond=now;everySecond(mc,now,capture);}
        }catch(Throwable t){fail("frame end",t);}
    }

    /** The keep-warm block of one row: deltas of GpuKeepWarm's lifetime counters, -1 everywhere off the Metal backend. */
    private static void warmColumns(long[] r,int at,long frameEnd){
        if(!dev.anneal.client.metal.GpuKeepWarm.sample(warmNow)){
            for(int i=0;i<WARM_NAMES.length;i++)r[at+i]=-1;
            warmPrimed=false;
            return;
        }
        fillWarm(r,at,warmNow,warmPrimed?warmPrevious:null,frameEnd);
        System.arraycopy(warmNow,0,warmPrevious,0,warmNow.length);
        warmPrimed=true;
    }

    /** The {@link #WARM_NAMES} columns from two counter samples (GpuKeepWarm.S_* layout); previous null (first row): deltas 0. */
    static void fillWarm(long[] r,int at,long[] now,long[] previous,long frameEnd){
        int submitted=dev.anneal.client.metal.GpuKeepWarm.S_SUBMITTED,gpu=dev.anneal.client.metal.GpuKeepWarm.S_GPU_NS,
            busy=dev.anneal.client.metal.GpuKeepWarm.S_SKIPPED_BUSY,idle=dev.anneal.client.metal.GpuKeepWarm.S_SKIPPED_IDLE,
            blocked=dev.anneal.client.metal.GpuKeepWarm.S_AUTO_BLOCKED;
        r[at]=now[dev.anneal.client.metal.GpuKeepWarm.S_ENABLED];
        r[at+1]=previous==null?0:now[submitted]-previous[submitted];
        r[at+2]=previous==null?0:(now[gpu]-previous[gpu])/1000;
        r[at+3]=now[dev.anneal.client.metal.GpuKeepWarm.S_ITERATIONS];
        r[at+4]=previous==null?0:now[busy]+now[idle]-previous[busy]-previous[idle];
        r[at+5]=previous==null?0:now[blocked]-previous[blocked];
        long last=now[dev.anneal.client.metal.GpuKeepWarm.S_LAST_SUBMIT_NS];
        r[at+6]=last>0?Math.max(0,frameEnd-last)/1000:-1;
    }

    /** frames.csv.gz header: fixed columns, counters, stage times, then the keep-warm block. */
    static String frameHeader(){
        var header=new StringBuilder(String.join(",",FIXED_NAMES));
        for(String name:PlayStages.COUNTER_NAMES)header.append(',').append(name);
        for(String name:PlayStages.NAMES)header.append(',').append(name).append("_ns");
        for(String name:WARM_NAMES)header.append(',').append(name);
        return header.toString();
    }

    /** Client stopping, render thread. Waits briefly so files and the JFR profile are complete. */
    public static void stop(){
        if(!started||writer==null)return;
        PlayStages.on=false;
        var end=event(System.nanoTime(),"session_end");
        // Lifetime counters of every subsystem (light thread, grid, records...), as at session end.
        try{end.add("native_diagnostics",dev.anneal.client.metal.MetalMetrics.diagnostics());}
        catch(Throwable t){end.addProperty("diagnostics_error",t.toString());}
        queue.add(end);
        stopRequested=true;
        LockSupport.unpark(writer);
        try{writer.join(15_000);}catch(InterruptedException e){Thread.currentThread().interrupt();}
    }

    /** Render thread, when level extraction returns: entity and block-entity render states extracted this frame. */
    public static void levelExtracted(int entities,int blockEntities){
        extractedEntities=entities;
        extractedBlockEntities=blockEntities;
    }

    /** Adds a timestamped marker, for example right after a noticed stutter. */
    public static boolean mark(String note){
        if(!started||failed)return false;
        var e=event(System.nanoTime(),"mark");
        if(note!=null&&!note.isBlank())e.addProperty("note",note);
        queue.add(e);
        return true;
    }

    /** A periodic diagnostics snapshot, as a {@code diagnostic} event. */
    public static boolean diagnostic(String name,JsonObject data){
        if(!started||failed)return false;
        var e=event(System.nanoTime(),"diagnostic");
        e.addProperty("name",name);
        e.add("data",data);
        queue.add(e);
        return true;
    }

    /** Records a live setting change (fast paths, present mode) so analysis can split the session. */
    public static boolean setting(String name,String value){
        if(!started||failed)return false;
        var e=event(System.nanoTime(),"setting");
        e.addProperty("name",name);
        e.addProperty("value",value);
        queue.add(e);
        return true;
    }

    public static boolean recording(){return started&&!failed;}
    /** The recorder will drain native samples. The HUD must not consume them. Render thread. */
    public static boolean drainsNative(){return started&&!failed&&nativeArmed;}
    /** The current session folder name, or null before the recorder starts. */
    public static String sessionName(){Path dir=sessionDir;return dir==null?null:dir.getFileName().toString();}

    private static long slowPacketSecond;
    private static int slowPacketsThisSecond;

    /** One packet took over 2 ms to handle (render thread): a {@code slow_packet} event, at most 10 per second. */
    public static void slowPacket(Object packet,long nanos){
        if(!started||failed)return;
        long now=System.nanoTime();
        if(now-slowPacketSecond>SECOND){slowPacketSecond=now;slowPacketsThisSecond=0;}
        if(++slowPacketsThisSecond>10)return;
        var e=event(now,"slow_packet");
        String name=packet.getClass().getSimpleName();
        try{
            var field=packet.getClass().getDeclaredFields();
            for(var f:field)if(net.minecraft.network.protocol.Packet.class.isAssignableFrom(f.getType())){
                f.setAccessible(true);Object inner=f.get(packet);if(inner!=null)name=inner.getClass().getSimpleName();break;
            }
        }catch(Throwable ignored){
            // The wrapper's own class name will do.
        }
        e.addProperty("class",name);
        e.addProperty("us",nanos/1000);
        queue.add(e);
    }

    private static long pipelineMissSecond;
    private static int pipelineMissesThisSecond;

    /**
     * A render pipeline was needed before its compile had finished (vanilla's PipelineCache joins it): a
     * {@code pipeline_miss} event {location, wait_us}, at most 20 per second. One 18 ms miss holds about four
     * refreshes at 240 Hz; recurring locations are candidates for a warm list.
     */
    public static void pipelineMiss(String location,long nanos){
        if(!started||failed)return;
        long now=System.nanoTime();
        synchronized(PlayRecorder.class){
            if(now-pipelineMissSecond>SECOND){pipelineMissSecond=now;pipelineMissesThisSecond=0;}
            if(++pipelineMissesThisSecond>20)return;
        }
        var e=event(now,"pipeline_miss");
        e.addProperty("location",location);
        e.addProperty("wait_us",nanos/1000);
        e.addProperty("thread",Thread.currentThread().getName());
        queue.add(e);
    }

    private static long screenOpenSecond;
    private static int screenOpensThisSecond;

    /**
     * One {@code Gui.setScreen} call that took at least 0.5 ms (render thread): a {@code screen_open} event
     * {screen, us, and per-part microseconds}, at most 10 per second. Parts are listed in {@link ScreenOpen}.
     */
    public static void screenOpen(String screen,long nanos,long[] parts,String[] names){
        if(!started||failed||nanos<500_000)return;
        long now=System.nanoTime();
        if(now-screenOpenSecond>SECOND){screenOpenSecond=now;screenOpensThisSecond=0;}
        if(++screenOpensThisSecond>10)return;
        var e=event(now,"screen_open");
        e.addProperty("screen",screen);
        e.addProperty("us",nanos/1000);
        for(int i=0;i<parts.length&&i<names.length;i++)e.addProperty(names[i],parts[i]/1000);
        e.addProperty("fixes",ScreenOpen.fixes());
        queue.add(e);
    }

    /** A guided-test step with its extras (step JSON, effective settings, measure, plan name and hash) merged into the event. */
    public static boolean testStep(String kind,int index,int total,String present,boolean fast,String group,int seconds,JsonObject extra){
        if(!started||failed)return false;
        var e=event(System.nanoTime(),"cycle_block");
        e.addProperty("kind",kind);
        e.addProperty("index",index);
        e.addProperty("total",total);
        e.addProperty("present",present);
        e.addProperty("fast",fast);
        e.addProperty("group",group);
        e.addProperty("seconds",seconds);
        if(extra!=null)for(var entry:extra.entrySet())e.add(entry.getKey(),entry.getValue());
        queue.add(e);
        return true;
    }

    public static boolean cycleEnd(String reason){
        if(!started||failed)return false;
        var e=event(System.nanoTime(),"cycle_end");
        e.addProperty("reason",reason);
        queue.add(e);
        return true;
    }

    public static String status(){
        if(!enabled)return "Anneal play recorder is off for this launch.";
        if(failed)return "Anneal play recorder stopped after an error; see Status.";
        Path dir=sessionDir;
        if(dir==null)return "Anneal play recorder is starting.";
        return "Recording to "+dir+": "+rowsWritten+" frames written, "+rowsDropped+" dropped; JFR "+jfrState+".";
    }

    private static void begin(long now){
        started=true;
        threadCpu=threads.isCurrentThreadCpuTimeSupported();
        if(threadCpu&&!threads.isThreadCpuTimeEnabled())threads.setThreadCpuTimeEnabled(true);
        previousCpu=threadCpu?threads.getCurrentThreadCpuTime():-1;
        previousEnd=now;
        lastSecond=now;
        PlayStages.thread=Thread.currentThread();
        PlayStages.on=true;
        nativeArmed=armNative(now);
        var settings=event(now,"settings");
        settings.add("fast",dev.anneal.client.fast.FastPaths.snapshot());
        settings.addProperty("present",dev.anneal.client.metal.MetalPresent.name(dev.anneal.client.metal.MetalPresent.mode()));
        queue.add(settings);
        writer=new Thread(PlayRecorder::writerLoop,"Anneal play recorder");
        writer.setDaemon(true);
        writer.start();
    }

    private static boolean armNative(long now){
        try{
            boolean armed=MetalMetrics.startPlay();
            if(!armed)queue.add(event(now,"native_metrics_unavailable"));
            return armed;
        }catch(Throwable t){
            var e=event(now,"native_metrics_unavailable");e.addProperty("error",t.toString());queue.add(e);
            nativeFailure(t);
            return false;
        }
    }

    private static void levelChanged(Minecraft mc,long now){
        lastLevel=mc.level;
        var e=event(now,mc.level==null?"world_leave":"world_join");
        if(mc.level!=null){
            e.addProperty("multiplayer",!mc.hasSingleplayerServer());
            e.addProperty("dimension",mc.level.dimension().identifier().toString());
            joinedAt=now;
            environmentPending=true;
        }
        queue.add(e);
    }

    private static void everySecond(Minecraft mc,long now,boolean capture){
        if(capture!=captureWasActive){
            captureWasActive=capture;
            queue.add(event(now,capture?"benchmark_capture_started":"benchmark_capture_finished"));
        }
        if(!capture&&nativeArmed){
            if(!MetalMetrics.playRecording())nativeArmed=armNative(now);
            if(nativeArmed){
                long[][] drained=MetalMetrics.drainPlay();
                if(drained!=null){
                    queue.add(new NativeBatch(drained[0],drained[1],drained[2]));
                    dev.anneal.client.FrameStatsOverlay.presented(drained[2]);
                }
            }
        }
        queue.add(new ContextLine(context(mc,now)));
        if(environmentPending&&mc.level!=null&&now-joinedAt>=5*SECOND){
            environmentPending=false;
            var e=event(now,"environment");
            try{var environment=dev.anneal.client.support.Environment.snapshot();e.add("environment",environment);}
            catch(Throwable t){e.addProperty("error",t.toString());}
            queue.add(e);
        }
    }

    private static String context(Minecraft mc,long now){
        var level=mc.level;
        var player=mc.player;
        var connection=mc.getConnection();
        var sb=new StringBuilder(256);
        sb.append(now).append(',').append(level!=null?1:0).append(',').append(level!=null&&!mc.hasSingleplayerServer()?1:0).append(',');
        sb.append(level!=null?level.dimension().identifier().toString():"").append(',');
        if(player!=null)sb.append(decimal(player.getX())).append(',').append(decimal(player.getY())).append(',').append(decimal(player.getZ()))
            .append(',').append(decimal(player.getYRot())).append(',').append(decimal(player.getXRot()));
        else sb.append(",,,,");
        sb.append(',').append(mc.options.getEffectiveRenderDistance()).append(',').append(mc.options.simulationDistance().get());
        sb.append(',').append(level!=null?level.getChunkSource().getLoadedChunksCount():-1);
        sb.append(',').append(level!=null?level.getEntityCount():-1);
        var dispatcher=mc.levelRenderer.sectionRenderDispatcher();
        sb.append(',').append(dispatcher!=null?dispatcher.getCompileQueueSize():-1);
        sb.append(',').append(dispatcher!=null?dispatcher.getFreeBufferCount():-1);
        if(connection!=null){
            var network=connection.getConnection();
            sb.append(',').append(decimal(network.getAverageReceivedPackets())).append(',').append(decimal(network.getAverageSentPackets()));
            var info=player!=null?connection.getPlayerInfo(player.getUUID()):null;
            sb.append(',').append(info!=null?info.getLatency():-1);
        }else sb.append(",,,-1");
        sb.append(',').append(level!=null?level.getGameTime():-1);
        sb.append(',').append(mc.getFps());
        var screen=mc.gui.screen();
        sb.append(',').append(screen!=null?screen.getClass().getSimpleName():"");
        sb.append(',').append(mc.getWindow().isFocused()?1:0);
        sb.append(',').append(mc.options.enableVsync().get()?1:0).append(',').append(mc.options.framerateLimit().get());
        long thermal=MetalMetrics.thermalState();   // NSProcessInfo thermalState (0 nominal..3 critical) | low power << 8; -1 off Metal
        sb.append(',').append(thermal<0?-1:thermal&255).append(',').append(thermal<0?-1:(thermal>>8)&1);
        sb.append('\n');
        return sb.toString();
    }

    private static String decimal(double value){return String.format(Locale.ROOT,"%.3f",value);}

    private static JsonObject event(long now,String type){
        var e=new JsonObject();
        e.addProperty("time_ns",now);
        e.addProperty("type",type);
        return e;
    }

    private static void fail(String where,Throwable t){
        if(failed)return;
        recordFailure(where,t);
        shutDownAfterFailure();
    }

    private static synchronized void recordFailure(String where,Throwable error){
        if(firstFailure!=null){failed=true;return;}
        firstFailure=error;failureReason=where+": "+error;
        failed=true;
        try{dev.anneal.client.support.Notices.warn("play-recorder","Session recording stopped",failureReason);}
        catch(RuntimeException|LinkageError reporting){noticeFailure=reporting.toString();if(reporting!=error)error.addSuppressed(reporting);}
        try{AnnealClient.LOGGER.error("Anneal play recorder disabled after an error in {}",where,error);}
        catch(RuntimeException|LinkageError reporting){if(reporting!=error)error.addSuppressed(reporting);}
        var e=event(System.nanoTime(),"recorder_error");e.addProperty("where",where);e.addProperty("error",error.toString());queue.add(e);
    }

    private static synchronized void nativeFailure(Throwable error){
        if(firstNativeFailure!=null)return;
        firstNativeFailure=error;nativeFailureReason=error.toString();
        try{dev.anneal.client.support.Notices.warn("play-recorder-native","GPU timing recording unavailable",
                "The session continues without native timing samples. "+nativeFailureReason);}
        catch(RuntimeException|LinkageError reporting){nativeNoticeFailure=reporting.toString();if(reporting!=error)error.addSuppressed(reporting);}
    }

    public static JsonObject diagnostics(){
        var out=new JsonObject();out.addProperty("requested",enabled);
        Thread current=writer;out.addProperty("enabled",enabled&&!failed);
        out.addProperty("running",started&&!failed&&current!=null&&current.isAlive());
        out.addProperty("failure",failed?failureReason:"");out.addProperty("first_failure",failureReason);
        out.addProperty("notice_failure",noticeFailure);out.addProperty("cleanup_failure",cleanupFailure);
        var nativeState=new JsonObject();nativeState.addProperty("armed",nativeArmed);nativeState.addProperty("active",MetalMetrics.playRecording());
        nativeState.addProperty("failure",!nativeArmed&&!MetalMetrics.playRecording()?nativeFailureReason:"");
        nativeState.addProperty("first_failure",nativeFailureReason);nativeState.addProperty("notice_failure",nativeNoticeFailure);
        out.add("native_metrics",nativeState);
        return out;
    }

    private static void shutDownAfterFailure(){
        if(!PlayStages.on&&!nativeArmed)return;
        PlayStages.on=false;
        if(nativeArmed&&!FrameCapture.isActive()){
            nativeArmed=false;
            try{MetalMetrics.stopPlay();}catch(Throwable cleanup){cleanupFailure=cleanup.toString();Throwable first=firstFailure;if(first!=null&&cleanup!=first)first.addSuppressed(cleanup);}
        }
        stopRequested=true;
        if(writer!=null)LockSupport.unpark(writer);
    }

    private static void writerLoop(){
        Session session=null;
        try{
            Path dir=gameDir.resolve("anneal/play-sessions").resolve(Instant.now().toString().replace(':','-'));
            Files.createDirectories(dir);
            session=new Session(dir);
            session.writeDescription();
            sessionDir=dir;
            // For tools (scripts/live.py): which folder this launch records into, without guessing by time.
            try{Files.writeString(gameDir.resolve("anneal/last-session.txt"),dir.getFileName().toString()+"\n");}
            catch(java.io.IOException e){AnnealClient.LOGGER.warn("Anneal play recorder: last-session.txt",e);}
            session.startJfr();
            AnnealClient.LOGGER.info("Anneal play recorder: {} (JFR {})",dir,jfrState);
            long nextSecond=System.nanoTime();
            while(true){
                boolean stop=stopRequested;
                session.drainRows();
                session.drainQueue();
                long now=System.nanoTime();
                if(now>=nextSecond){session.jvmSample(now);session.energySample(now);session.flush();nextSecond=now+SECOND;}
                if(stop)break;
                LockSupport.parkNanos(250_000_000L);
            }
            session.drainRows();
            session.drainQueue();
            session.close();
            AnnealClient.LOGGER.info("Anneal play recorder closed: {} frames, {} dropped, JFR {}",rowsWritten,rowsDropped,jfrState);
        }catch(Throwable t){
            recordFailure("writer",t);
            if(session!=null)session.closeQuietly();
        }
    }

    private static final class Session {
        final Path dir;
        final Writer frames,commandBuffers,frameScopes,presentations,context,jvm,events;
        /** ProcessEnergy sampled once a second into energy.csv.gz. */
        final Writer energy;
        final long[] energyRow=new long[ProcessEnergy.COLUMNS.length];
        final long[] row=new long[WIDTH];
        final StringBuilder line=new StringBuilder(1024);
        final List<GarbageCollectorMXBean> collectors=ManagementFactory.getGarbageCollectorMXBeans();
        final java.lang.management.OperatingSystemMXBean os=ManagementFactory.getOperatingSystemMXBean();
        long written;
        jdk.jfr.Recording recording;

        Session(Path dir) throws IOException {
            this.dir=dir;
            frames=gzip("frames.csv.gz");
            frames.write(frameHeader()+"\n");
            commandBuffers=gzip("gpu-command-buffers.csv.gz");
            commandBuffers.write("frame_start_ns,submission,cpu_commit_ns,gpu_start_ns,gpu_end_ns,draw_count\n");
            frameScopes=gzip("native-frame-scopes.csv.gz");
            frameScopes.write("frame_start_ns,fence_calls,fence_wait_ns,drawable_acquire_ns,api_buffer_allocate_ns,api_buffer_allocations,"
                +"write_buffer_ns,write_buffer_calls,reserved_8,reserved_9,reserved_10,gpu_icb_encoded_groups,gpu_icb_pool_allocations\n");
            presentations=gzip("presentations.csv.gz");
            presentations.write("frame_start_ns,frame_host_ns,acquire_host_ns,presented_host_ns,drawable_id,callback_received,reserved_6,reserved_7,reserved_8,presentation_command_commit_host_ns,presentation_command_scheduled_host_ns,"
                +"presentation_gpu_start_host_ns,presentation_gpu_end_host_ns,reserved_13\n");
            context=gzip("context.csv.gz");
            context.write(CONTEXT_HEADER+"\n");
            jvm=gzip("jvm.csv.gz");
            var jvmHeader=new StringBuilder("time_ns,heap_used,heap_committed,process_cpu_ns,process_cpu_load,system_cpu_load,threads");
            for(var collector:collectors){String name=collector.getName().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+","_");jvmHeader.append(',').append(name).append("_count,").append(name).append("_ms");}
            jvm.write(jvmHeader.append('\n').toString());
            events=Files.newBufferedWriter(dir.resolve("events.jsonl"),StandardCharsets.UTF_8);
            energy=gzip("energy.csv.gz");
            energy.write("time_ns,"+String.join(",",ProcessEnergy.COLUMNS)+"\n");
        }

        private Writer gzip(String name) throws IOException {
            return new BufferedWriter(new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(dir.resolve(name)),1<<16,true),StandardCharsets.US_ASCII),1<<16);
        }

        void writeDescription() throws IOException {
            var j=new JsonObject();
            j.addProperty("format","anneal-play-session-v1");
            long before=System.nanoTime();Instant wall=Instant.now();long after=System.nanoTime();
            j.addProperty("started_utc",wall.toString());
            j.addProperty("wall_clock_anchor_epoch_ns",wall.getEpochSecond()*1_000_000_000L+wall.getNano());
            j.addProperty("wall_clock_anchor_mono_ns",before+(after-before)/2);
            j.addProperty("wall_clock_anchor_uncertainty_ns",(after-before)/2);
            var mod=FabricLoader.getInstance().getModContainer("anneal");
            j.addProperty("anneal",mod.map(m->m.getMetadata().getVersion().getFriendlyString()).orElse("unknown"));
            j.addProperty("anneal_jar_sha256",mod.map(PlayRecorder::originHash).orElse("unknown"));
            j.addProperty("minecraft",Minecraft.getInstance().getLaunchedVersion());
            j.add("effective_options",dev.anneal.client.metal.MetalBackend.effectiveOptions);
            j.addProperty("java",System.getProperty("java.runtime.version"));
            var cpuLayout=CpuCore.layout();
            if(cpuLayout!=null)j.add("cpu_layout",cpuLayout);
            j.addProperty("render_thread_qos",renderQos);
            j.addProperty("energy_source",ProcessEnergy.source());
            var arguments=new JsonArray();
            for(String argument:ManagementFactory.getRuntimeMXBean().getInputArguments())arguments.add(argument);
            j.add("jvm_input_arguments",arguments);
            j.add("jvm_vm_options",JvmFlags.effective());
            var stages=new JsonArray();for(String name:PlayStages.NAMES)stages.add(name);j.add("stages",stages);
            var files=new JsonObject();
            files.addProperty("frames.csv.gz","One row per Minecraft.renderFrame. frame_start_ns/frame_end_ns are System.nanoTime at renderFrame HEAD/RETURN. "
                +"Stage times and counters cover (previous_frame_end_ns, frame_end_ns], which includes main-loop work before renderFrame "
                +"(events, packets, tasks, textures, client ticks, sound). Benchmark start-to-start intervals are differences of consecutive "
                +"frame_start_ns. Stage scopes nest (entity_extract inside level_extract inside extract; sync_compile inside compile inside "
                +"level_render inside draw); do not sum them. "
                +"render_thread_cpu_ns covers the same span (-1 if unavailable). render_core_start/render_core_end are the CPU numbers "
                +"(pthread_cpu_number_np) of the render thread at renderFrame HEAD and RETURN, -1 if unavailable; render_alloc_bytes is "
                +"what the render thread allocated since the previous row (ThreadMXBean, exact; -1 if unavailable); session.json cpu_layout "
                +"says which numbers are the top performance level. game_clock_ns and planned_display_ns are reserved (0). Flags: 1 screen open, "
                +"2 unfocused, 4 no world, 8 paused, 16 loading overlay, 32 benchmark capture active. "
                +"warm_* (last columns): gpu_keep_warm per row, -1 off the Metal backend: warm_on its switch state; since the "
                +"previous row warm_submits dispatches submitted, warm_gpu_us GPU microseconds of dispatches completed, warm_skips "
                +"ticks skipped busy or idle, warm_blocked ticks held back by auto mode; warm_iterations the kernel length now; "
                +"warm_since_submit_us the time from its last submission to frame_end_ns.");
            files.addProperty("gpu-command-buffers.csv.gz","Native MTLCommandBuffer GPUStartTime/GPUEndTime per submission, tagged with the "
                +"frame_start_ns of the frame being encoded. Host clock in the same mach-absolute-time domain as System.nanoTime. "
                +"Includes all encoders in the submission; not display presentation.");
            files.addProperty("native-frame-scopes.csv.gz","Native CPU scopes between consecutive frame starts: fence waits, drawable "
                +"acquisition, API buffer allocation, buffer writes and GPU ICB counters. reserved_8, reserved_9 and reserved_10 are zero.");
            files.addProperty("presentations.csv.gz","One row per acquired drawable: MTLDrawable presentedTime (presented_host_ns; 0 with "
                +"callback_received=1 means not presented/dropped; callback_received=0 means no callback yet at export), commit and "
                +"scheduled-handler host times, the presentation command buffer's GPU start and end (presentation_gpu_*: in late "
                +"mode the start is about when the display released the drawable; the end is when the frame was ready to show). "
                +"reserved_6, reserved_7, reserved_8 and reserved_13 are zero. Host times use mach absolute time in ns, the "
                +"System.nanoTime domain. presentedTime reports presentation, not optical scanout. Entities and block entities "
                +"in frames.csv.gz are counted when level extraction returns.");
            files.addProperty("context.csv.gz","Once per second, render thread: world, position, distances, chunk/entity counts, section "
                +"compile queue, network packet averages, ping, game time, vanilla FPS counter, screen class, focus, VSync and limit.");
            files.addProperty("jvm.csv.gz","Once per second, recorder thread: heap, process CPU time and load, threads, per-collector cumulative counts and milliseconds.");
            files.addProperty("energy.csv.gz","Once per second, recorder thread: this process's proc_pid_rusage (RUSAGE_INFO_V6), cumulative "
                +"since the process started except phys_footprint (bytes now). energy_nj is CPU energy in nanojoules (all clusters; not GPU "
                +"or display), p_energy_nj its part on performance cores; *_ns are CPU times converted from mach ticks: user/system, "
                +"their performance-core part (user_p_ns, system_p_ns), runnable_ns (running plus waiting for a CPU) and CPU time by "
                +"effective QoS class (qos_*_ns, summing to user + system); instructions, cycles and their performance-core part; billed and "
                +"serviced energy (vouchers); package-idle and interrupt wakeups. time_ns is System.nanoTime. Take deltas between rows "
                +"(scripts/session_metrics.py D25). ProcessEnergy.java; session.json energy_source says whether it was available.");
            files.addProperty("events.jsonl","World join/leave, environment snapshot five seconds after joining, user marks, settings at start and live setting changes (fast paths and presentation), guided-test steps (cycle_block), benchmark-capture pauses, recorder errors, session end.");
            files.addProperty("session.jfr","JFR profile settings, 1 GiB repository cap, written when the client stops (or on JVM exit).");
            j.add("files",files);
            j.addProperty("gc_log_alignment","When the JVM logs GC with the timenanos decorator, its timestamps are System.nanoTime and align with frames.");
            Files.writeString(dir.resolve("session.json"),new GsonBuilder().setPrettyPrinting().create().toJson(j));
        }

        static void quietSafepointEvents(jdk.jfr.Recording r){
            r.disable("jdk.ClassLoaderStatistics");
            r.disable("jdk.ThreadDump");
        }

        void startJfr(){
            if(Boolean.getBoolean("anneal.playRecorder.noJfr")){jfrState="disabled by property";return;}
            try{
                var r=new jdk.jfr.Recording(jdk.jfr.Configuration.getConfiguration("profile"));
                // One launch of 1 ms Java sampling, GC phases and stalls (the benchmark "jfr_deep" set),
                // requested by a token file that is consumed here.
                boolean deep=java.nio.file.Files.deleteIfExists(net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir().resolve("anneal-jfr-deep-once.txt"));
                if(deep)dev.anneal.client.bench.BenchmarkRunner.enableDeepProfiling(r);
                // Disable unused periodic class-loader statistics, thread dumps and deadlock searches.
                // Their safepoints would add pauses to the gameplay being measured.
                quietSafepointEvents(r);
                r.setName("anneal-play");
                r.setToDisk(true);
                r.setDumpOnExit(true);
                r.setMaxSize(1L<<30);
                r.setDestination(dir.resolve("session.jfr"));
                r.start();
                recording=r;
                jfrState=deep?"recording (deep: 1 ms samples, GC phases)":"recording (profile settings)";
            }catch(Throwable t){
                jfrState="unavailable: "+t;
            }
        }

        void drainRows() throws IOException {
            long target=published;
            long from=written;
            if(target-from>CAPACITY-256){
                long skip=target-(CAPACITY-256);
                rowsDropped+=skip-from;
                var e=event(System.nanoTime(),"rows_dropped");e.addProperty("rows",skip-from);
                events.write(e.toString());events.write("\n");
                from=skip;
            }
            long done=0;
            for(long r=from;r<target;r++){
                System.arraycopy(ring,(int)(r&MASK)*WIDTH,row,0,WIDTH);
                if(published-r>=CAPACITY){rowsDropped++;continue;}
                line.setLength(0);
                for(int i=0;i<WIDTH;i++){if(i>0)line.append(',');line.append(row[i]);}
                line.append('\n');
                frames.append(line);
                done++;
            }
            rowsWritten+=done;
            written=target;
        }

        void drainQueue() throws IOException {
            Object item;
            while((item=queue.poll())!=null){
                if(item instanceof ContextLine c)context.write(c.csv());
                else if(item instanceof NativeBatch b){
                    writeRows(commandBuffers,b.commandBuffers(),6);
                    writeRows(frameScopes,b.frameScopes(),13);
                    writeRows(presentations,b.presentations(),14);
                }
                else if(item instanceof JsonObject e){events.write(e.toString());events.write("\n");}
            }
        }

        private void writeRows(Writer out,long[] values,int stride) throws IOException {
            if(values==null)return;
            for(int i=0;i+stride<=values.length;i+=stride){
                line.setLength(0);
                for(int k=0;k<stride;k++){if(k>0)line.append(',');line.append(values[i+k]);}
                line.append('\n');
                out.append(line);
            }
        }

        void jvmSample(long now) throws IOException {
            var heap=ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
            line.setLength(0);
            line.append(now).append(',').append(heap.getUsed()).append(',').append(heap.getCommitted());
            if(os instanceof com.sun.management.OperatingSystemMXBean sun){
                line.append(',').append(sun.getProcessCpuTime()).append(',').append(decimal(sun.getProcessCpuLoad())).append(',').append(decimal(sun.getCpuLoad()));
            }else line.append(",-1,,");
            line.append(',').append(ManagementFactory.getThreadMXBean().getThreadCount());
            for(var collector:collectors)line.append(',').append(collector.getCollectionCount()).append(',').append(collector.getCollectionTime());
            line.append('\n');
            jvm.append(line);
        }

        /** One energy.csv.gz row (ProcessEnergy); nothing when proc_pid_rusage is unavailable or fails. */
        void energySample(long now) throws IOException {
            if(!ProcessEnergy.sample(energyRow))return;
            line.setLength(0);
            line.append(now);
            for(long value:energyRow)line.append(',').append(value);
            line.append('\n');
            energy.append(line);
        }

        void flush() throws IOException {
            frames.flush();commandBuffers.flush();frameScopes.flush();presentations.flush();context.flush();jvm.flush();events.flush();
            energy.flush();
        }

        void close() throws IOException {
            var e=event(System.nanoTime(),"recorder_closed");
            e.addProperty("rows_written",rowsWritten);e.addProperty("rows_dropped",rowsDropped);
            events.write(e.toString());events.write("\n");
            frames.close();commandBuffers.close();frameScopes.close();presentations.close();context.close();jvm.close();events.close();
            energySample(System.nanoTime());   // the session's energy runs to its last frame
            energy.close();
            stopJfr();
        }

        void closeQuietly(){
            for(Writer w:new Writer[]{frames,commandBuffers,frameScopes,presentations,context,jvm,events}){try{if(w!=null)w.close();}catch(IOException ignored){}}
            try{if(energy!=null)energy.close();}catch(IOException ignored){}
            stopJfr();
        }

        private void stopJfr(){
            var r=recording;recording=null;
            if(r==null)return;
            try{r.stop();jfrState="written to "+dir.resolve("session.jfr");}
            catch(Throwable t){jfrState="stop failed: "+t;}
            finally{try{r.close();}catch(Throwable ignored){}}
        }
    }

    private static String originHash(net.fabricmc.loader.api.ModContainer mod){
        try{
            var paths=mod.getOrigin().getPaths();
            if(paths.size()!=1||!Files.isRegularFile(paths.get(0)))return "not a single jar";
            var digest=MessageDigest.getInstance("SHA-256");
            try(InputStream in=Files.newInputStream(paths.get(0))){
                byte[] buffer=new byte[1<<16];int n;
                while((n=in.read(buffer))>0)digest.update(buffer,0,n);
            }
            return HexFormat.of().formatHex(digest.digest());
        }catch(Throwable t){return "unavailable: "+t;}
    }
}
