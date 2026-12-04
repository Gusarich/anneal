package dev.anneal.client.bench;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Opt-in CPU scopes and delayed real device timestamps. Never waits for the GPU. */
public final class StageProfiler {
    public static final int EXTRACT=0, DRAW=1, PREPARE=2, COMPILE=3, UPLOAD=4, LIMITER=5, COUNT=6;
    public static boolean gpuEnabled = true;
    public static boolean threadCpuEnabled;
    public static int visibleSections;
    private static StageProfiler active;
    private final long[] cpuStarts=new long[COUNT], cpuTimes=new long[COUNT];
    private static final java.lang.management.ThreadMXBean threads=java.lang.management.ManagementFactory.getThreadMXBean();
    private final boolean measureExecution;
    private final long[] executionStarts=new long[COUNT],executionTimes=new long[COUNT];
    private final GpuQueryPool pool;
    private static final int SLOTS=64, MAX=262144;
    private final long[] issuedFrame=new long[SLOTS], gpuFrames=new long[MAX], gpuTimes=new long[MAX];
    private final long[] gpuStarts=new long[MAX],gpuEnds=new long[MAX];
    private final boolean[] pending=new boolean[SLOTS];
    private long frameStart, ordinal;
    private int writeSlot, currentSlot=-1, results, skipped;

    private StageProfiler(Supplier<GpuQueryPool> pools,BooleanSupplier execution) {
        // Instance arrays are allocated before a native pool is acquired.
        GpuQueryPool acquired=pools.get();
        try {
            measureExecution=execution.getAsBoolean();
        } catch(RuntimeException|Error failure) {
            if(acquired!=null)try{acquired.close();}catch(RuntimeException|Error cleanup){
                if(cleanup!=failure)failure.addSuppressed(cleanup);
            }
            throw failure;
        }
        pool=acquired;
    }
    StageProfiler(GpuQueryPool pool) { this(()->pool,StageProfiler::initializeExecution); }
    private static boolean initializeExecution() {
        boolean measure=threadCpuEnabled&&threads.isCurrentThreadCpuTimeSupported();
        if(measure&&!threads.isThreadCpuTimeEnabled())threads.setThreadCpuTimeEnabled(true);
        return measure;
    }
    static Prepared prepare() {
        return prepare(()->gpuEnabled?RenderSystem.getDevice().createTimestampQueryPool(SLOTS*2):null,
            StageProfiler::initializeExecution);
    }
    static Prepared prepare(Supplier<GpuQueryPool> pools,BooleanSupplier execution) {
        if(active!=null)throw new IllegalStateException("A timestamp capture is already running");
        // Allocate the handle first; a failed handle allocation must not abandon a pool.
        var prepared=new Prepared();
        prepared.candidate=new StageProfiler(pools,execution);
        return prepared;
    }
    static final class Prepared implements AutoCloseable {
        private StageProfiler candidate;
        void commit() {
            if(candidate!=null){active=candidate;candidate=null;}
        }
        public void close() {
            var p=candidate;candidate=null;
            if(p!=null&&p.pool!=null)p.pool.close();
        }
    }
    public static void start() { try(var prepared=prepare()){prepared.commit();} }
    public static void frame(long start) {
        var p=active; if(p==null)return;
        p.frameStart=start; p.ordinal++; Arrays.fill(p.cpuTimes,0);Arrays.fill(p.executionTimes,0);p.collect();
    }
    public static void begin(int stage) { dev.anneal.client.play.PlayStages.begin(stage); var p=active;if(p!=null){p.cpuStarts[stage]=System.nanoTime();if(p.measureExecution)p.executionStarts[stage]=threads.getCurrentThreadCpuTime();} }
    public static void end(int stage) { dev.anneal.client.play.PlayStages.end(stage); var p=active;if(p!=null&&p.cpuStarts[stage]!=0){p.cpuTimes[stage]+=System.nanoTime()-p.cpuStarts[stage];p.cpuStarts[stage]=0;if(p.measureExecution)p.executionTimes[stage]+=threads.getCurrentThreadCpuTime()-p.executionStarts[stage];} }
    public static long time(int stage) { return active==null?0:active.cpuTimes[stage]; }
    public static long executionTime(int stage){return active==null?0:active.executionTimes[stage];}
    public static boolean executionAvailable(){return threads.isCurrentThreadCpuTimeSupported();}
    public static long currentThreadCpuTime(){return threads.getCurrentThreadCpuTime();}
    public static void gpuBegin() {
        var p=active; if(p==null||p.pool==null||p.ordinal%8!=0)return;
        int slot=p.writeSlot;
        if(p.pending[slot]) { p.skipped++; return; }
        p.currentSlot=slot; p.issuedFrame[slot]=p.frameStart;
        RenderSystem.getDevice().createCommandEncoder().writeTimestamp(p.pool,slot*2);
    }
    public static void gpuEnd() {
        var p=active; if(p==null||p.currentSlot<0)return;
        int slot=p.currentSlot;
        RenderSystem.getDevice().createCommandEncoder().writeTimestamp(p.pool,slot*2+1);
        p.pending[slot]=true; p.currentSlot=-1; p.writeSlot=(slot+1)%SLOTS;
    }
    private void collect() {
        if(pool==null)return;
        for(int slot=0;slot<SLOTS;slot++) {
            if(!pending[slot])continue;
            var end=pool.getValue(slot*2+1); if(end.isEmpty())continue;
            var start=pool.getValue(slot*2); if(start.isEmpty())continue;
            if(results<MAX) {
                gpuFrames[results]=issuedFrame[slot];
                gpuStarts[results]=start.getAsLong();gpuEnds[results]=end.getAsLong();
                gpuTimes[results]=(long)((end.getAsLong()-start.getAsLong())*(double)RenderSystem.getDevice().getDeviceInfo().timestampPeriod());
                results++;
            }
            pending[slot]=false;
        }
    }
    /** Drop a capture whose export did not reach finish. Detach first so repeated cleanup cannot close twice. */
    public static void discard() {
        var p=active;active=null;
        if(p!=null&&p.pool!=null)p.pool.close();
    }
    public static void finish(Path out,long warmupEnd) throws IOException {
        var p=active; active=null; if(p==null)return;
        try(var pool=p.pool) {
            p.collect();
            try(var w=Files.newBufferedWriter(out.resolve("gpu.csv"))) {
                w.write("frame_start_ns,gpu_render_ns,raw_gpu_start,raw_gpu_end\n");
                for(int i=0;i<p.results;i++)if(p.gpuFrames[i]>=warmupEnd)w.write(p.gpuFrames[i]+","+p.gpuTimes[i]+","+p.gpuStarts[i]+","+p.gpuEnds[i]+"\n");
            }
            int awaiting=0; for(boolean b:p.pending)if(b)awaiting++;
            Files.writeString(out.resolve("gpu-scope.txt"),"Device timestamp interval around GameRenderer.render; includes GPU timeline gaps between these markers, excludes later surface blit/present. Every eighth application frame. No GPU wait. Query slots still pending at export: "+awaiting+"; skipped slots: "+p.skipped+"; enabled: "+(p.pool!=null)+"\n");
        }
    }
}
