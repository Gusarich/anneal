package dev.anneal.client.metal;

import com.google.gson.JsonObject;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

/**
 * Automatic GPU keep-warm: its own queue and private buffer keep light, synchronized high-refresh frames from
 * parking the GPU between presents. Native Auto permits work only on AC at 200 Hz or above; battery waits are parked.
 * Player builds keep the automatic policy fixed; development builds retain comparison controls.
 *
 * <p>{@link #sample} reads bounded lifetime counters for the recorder's warm_* columns without per-frame allocation.
 */
public final class GpuKeepWarm {
    static final String[] SCALARS = {"native_enabled", "period_us", "work_us", "submitted", "completed", "skipped_busy", "skipped_idle",
        "gpu_ns", "iterations", "late_ticks", "errors", "auto", "auto_blocked", "on_ac", "display_hz", "uncapped", "avoid", "avoid_shifts",
        "robust", "last_submit_ns", "min_iterations", "peak_iterations", "inflated", "floor_hits"};
    /** Indexes into {@link #SCALARS} (the native kWarm* layout) that {@link #sample} readers use. */
    public static final int S_ENABLED=0,S_SUBMITTED=3,S_COMPLETED=4,S_SKIPPED_BUSY=5,S_SKIPPED_IDLE=6,S_GPU_NS=7,S_ITERATIONS=8,
        S_ERRORS=10,S_AUTO_BLOCKED=12,S_LAST_SUBMIT_NS=19,S_COUNT=24;

    private static volatile boolean enabled = true;
    private static final int PERIOD_US = 1000, WORK_US = 20;
    /** gpu_keep_warm_auto: warm only on AC power, on a display of at least 200 Hz and outside uncapped preview (native decides). */
    private static volatile boolean auto = true;
    /** Off-heap buffer for {@link #sample} (render thread), allocated on first use and kept for the process. */
    private static long sampleBuffer;
    private static final long[] statusSample=new long[S_COUNT];
    interface Stats { boolean read(long[] out); }
    private static final Stats NATIVE_STATS=GpuKeepWarm::sample;
    private static final KeepWarmStatus STATUS=new KeepWarmStatus(new KeepWarmStatus.Notices(){
        public void failed(Throwable cause){dev.anneal.client.support.Notices.warn("gpu-keep-warm-failed",
            "GPU keep-warm is unavailable","See latest.log. "+cause);}
        public void recovered(){dev.anneal.client.support.Notices.dismiss("gpu-keep-warm-failed");}
    });

    private GpuKeepWarm() {}

    static void configure(JsonObject json) {
        boolean automatic=!dev.anneal.BuildProfile.DEVELOPMENT||MetalBackend.flag(json,"gpu_keep_warm_auto",true);
        STATUS.request(token->{
            enabled=true;auto=automatic;
            // Before device creation this is pending, not a claim that a worker already exists.
            apply(token,true);
        });
    }

    private static void apply(long token,boolean loaded) {
        if(!loaded&&!MetalMetrics.available)return;
        try {
            long result=MetalNative.call(MetalNative.GPU_KEEP_WARM_CONFIG,enabled()?1:0,auto()?1:0);
            if(result==0)STATUS.failed(token,new IllegalStateException("Native GPU keep-warm worker could not start"));
            else if(result!=1)STATUS.failed(token,new IllegalStateException("GPU keep-warm configuration result is unknown"));
            else if(MetalMetrics.available)STATUS.observe(token,enabled(),true,enabled(),0);
        } catch(RuntimeException|LinkageError error){STATUS.failed(token,error);}
    }

    public static boolean enabled() { return !dev.anneal.BuildProfile.DEVELOPMENT || enabled; }

    public static void setEnabled(boolean on) { if (dev.anneal.BuildProfile.DEVELOPMENT) STATUS.request(token->{enabled=on;apply(token,false);}); }

    public static boolean auto() { return !dev.anneal.BuildProfile.DEVELOPMENT || auto; }

    public static void setAuto(boolean on) { if (dev.anneal.BuildProfile.DEVELOPMENT) STATUS.request(token->{auto=on;apply(token,false);}); }

    /** Once per second on the normal client lifecycle, including when recording and HUD are off. */
    public static void tick(net.minecraft.client.Minecraft client) {
        poll(System.nanoTime(),MetalMetrics.available,NATIVE_STATS,STATUS);
    }
    static void poll(long now,boolean available,Stats stats,KeepWarmStatus status) {
        if(!available)return;
        long token=status.pollToken(now);if(token<0)return;boolean requested=enabled();
        try {
            if(!stats.read(statusSample))throw new IllegalStateException("GPU keep-warm status layout is unavailable");
            if((statusSample[S_ENABLED]!=0&&statusSample[S_ENABLED]!=1)||statusSample[S_ERRORS]<0)
                throw new IllegalStateException("GPU keep-warm status values are invalid");
            status.observe(token,requested,true,statusSample[S_ENABLED]!=0,statusSample[S_ERRORS]);
        }catch(RuntimeException|LinkageError error){status.failed(token,error);}
    }

    /** Lifetime counters for the session-end diagnostics. */
    public static JsonObject diagnostics() {
        var out = new JsonObject();
        out.addProperty("enabled", enabled());
        out.addProperty("requested_enabled",enabled());
        out.addProperty("status_failure",STATUS.failureText());
        out.addProperty("period_us", PERIOD_US);
        out.addProperty("work_us", WORK_US);
        out.addProperty("auto", auto());
        if (!MetalMetrics.available) return out;
        try (var stack = MemoryStack.stackPush()) {
            var v = stack.mallocLong(SCALARS.length);
            long n = MetalNative.call(MetalNative.GPU_KEEP_WARM_STATS, MemoryUtil.memAddress(v), SCALARS.length);
            if (n < SCALARS.length) {
                out.addProperty("layout_mismatch", n);
                return out;
            }
            for (int i = 0; i < SCALARS.length; i++) out.addProperty("native_" + SCALARS[i], v.get(i));
            out.addProperty("native_policy_enabled",v.get(S_ENABLED)!=0);
            long completed = v.get(4);
            out.addProperty("gpu_us_per_dispatch", completed == 0 ? 0 : v.get(7) / 1000.0 / completed);
            out.addProperty("scope", "Lifetime counts of keep-warm dispatches. skipped_busy: ticks skipped with 2 still in flight (the GPU was "
                + "busy anyway); skipped_idle: ticks while no frame was presented for 500 ms; gpu_ns: their summed GPU time; "
                + "min_iterations: the shortest kernel submitted after the first 1,000 dispatches (4 = the floor); "
                + "floor_hits: samples the floor bound; last_submit_ns: System.nanoTime domain.");
        }
        return out;
    }

    /**
     * The native lifetime counters into {@code out} (at least {@link #S_COUNT} long), for the per-frame recorder columns.
     * Returns false off the Metal backend or with an older native layout; never allocates after the first call.
     */
    public static boolean sample(long[] out) {
        if (!MetalMetrics.available || out.length < S_COUNT) return false;
        if (sampleBuffer == 0) sampleBuffer = MemoryUtil.nmemAllocChecked(8L * S_COUNT);
        long n = MetalNative.call(MetalNative.GPU_KEEP_WARM_STATS, sampleBuffer, S_COUNT);
        if (n < S_COUNT) return false;
        for (int i = 0; i < S_COUNT; i++) out[i] = MemoryUtil.memGetLong(sampleBuffer + 8L * i);
        return true;
    }
}
