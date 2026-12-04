package dev.anneal.client.bench;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.anneal.client.AnnealClient;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.function.Supplier;

/** Application frame timing, not GPU execution or display presentation timing. */
public final class FrameCapture {
    private static final int CAPACITY = 262_144;
    private static Capture active;
    private static Path lastResult;

    private FrameCapture() {}

    public static boolean isActive() { return active != null; }
    public static Path lastResult() { return lastResult; }
    public static double elapsedSeconds(){return active==null?0:(System.nanoTime()-active.captureStart)/1e9;}

    public static void start(int warmupSeconds, int durationSeconds) {
        start(warmupSeconds, durationSeconds, new JsonObject());
    }

    public static void start(int warmupSeconds, int durationSeconds, JsonObject context) {
        Minecraft mc = Minecraft.getInstance();
        if (active != null || dev.anneal.client.metal.MetalMetrics.captureActive()) throw new IllegalStateException("A capture is already running");
        if (mc.level == null || !mc.hasSingleplayerServer()) {
            throw new IllegalStateException("Open a singleplayer world first");
        }
        if (warmupSeconds < 0 || warmupSeconds > 300 || durationSeconds < 1 || durationSeconds > 300) {
            throw new IllegalArgumentException("Warmup: 0..300 seconds; measurement: 1..300 seconds");
        }
        boolean camera=context.has("camera_route")||context.has("yaw_rate_degrees_per_second")||(context.has("record_camera")&&context.get("record_camera").getAsBoolean());
        boolean nativeMetrics=!context.has("native_gpu_metrics")||context.get("native_gpu_metrics").getAsBoolean();
        boolean presentations=context.has("presentation_metrics")&&context.get("presentation_metrics").getAsBoolean();
        var candidate = new Capture(warmupSeconds, durationSeconds,camera);
        candidate.metadata.add("experiment", context.deepCopy());
        acquireResources(StageProfiler::prepare,()->dev.anneal.client.metal.MetalMetrics.start(nativeMetrics,presentations));
        active=candidate;
        lastResult=null;
        AnnealClient.LOGGER.info("Anneal capture: {} s warmup, {} s measurement", warmupSeconds, durationSeconds);
    }

    static void acquireResources(Supplier<StageProfiler.Prepared> prepare,Runnable acquireMetrics) {
        try(var stages=prepare.get()) {
            acquireMetrics.run();
            stages.commit();
        }
    }

    public static void beginFrame() {
        Capture c = active;
        if (c == null) return;
        if(!c.measurementSnapshotCaptured&&System.nanoTime()>=c.warmupEnd){
            long snapshotStart=System.nanoTime();
            c.metadata.add("workload_at_measurement_start",WorkloadSnapshot.capture(Minecraft.getInstance()));
            c.metadata.addProperty("measurement_workload_snapshot_ns",System.nanoTime()-snapshotStart);
            c.metadata.addProperty("measurement_workload_snapshot_scope","Boundary snapshot before timed frame entry; first interval is discarded and process CPU accounting starts on the following frame. Last extracted render state, not exact screenshot-frame inputs.");
            c.measurementSnapshotCaptured=true;
            c.previousStart=0;
        }
        c.frameStart = System.nanoTime();
        if(c.execution!=null)c.frameThreadCpuStart=StageProfiler.currentThreadCpuTime();
        if(c.processCpuStartNs<0&&c.frameStart>=c.warmupEnd&&c.previousStart!=0) {
            c.processCpuStartNs=processCpuTime();
            c.processWindowStartNs=System.nanoTime();
        }
        StageProfiler.frame(c.frameStart);
        dev.anneal.client.metal.MetalMetrics.frame(c.frameStart);
    }

    public static void endFrame() {
        Capture c = active;
        if (c == null) return;
        long now = System.nanoTime();
        long frameThreadCpuEnd=c.execution!=null?StageProfiler.currentThreadCpuTime():0;
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) { finish("world disconnected"); return; }
        if (c.frameStart < c.warmupEnd) { c.previousStart = 0; return; }
        if (c.frameStart >= c.deadline) { finish("duration reached"); return; }
        if (c.count == CAPACITY) { finish("sample capacity reached"); return; }
        // Drop the first interval, which straddles the warmup boundary.
        if (c.previousStart != 0) {
            int i = c.count++;
            c.starts[i] = c.frameStart;
            c.intervals[i] = c.frameStart - c.previousStart;
            c.renderCalls[i] = now - c.frameStart;
            c.lastRecordedEnd=now;
            c.visibleSections[i]=StageProfiler.visibleSections;
            if(c.renderExecution!=null)c.renderExecution[i]=frameThreadCpuEnd-c.frameThreadCpuStart;
            for(int stage=0;stage<StageProfiler.COUNT;stage++)c.stages[stage][i]=StageProfiler.time(stage);
            if(c.execution!=null)for(int stage=0;stage<StageProfiler.COUNT;stage++)c.execution[stage][i]=StageProfiler.executionTime(stage);
            c.flags[i] = (byte) ((mc.gui.screen() != null ? 1 : 0) | (!mc.getWindow().isFocused() ? 2 : 0));
            if(c.camera!=null){var camera=mc.gameRenderer.mainCamera();var pos=camera.position();
                c.camera[0][i]=pos.x;c.camera[1][i]=pos.y;c.camera[2][i]=pos.z;c.camera[3][i]=camera.yRot();c.camera[4][i]=camera.xRot();}
        }
        c.previousStart = c.frameStart;
    }

    private static void finish(String reason) {
        Capture c = active;
        active = null; // No file I/O or analysis is included in recorded samples.
        try {
            finishExport(() -> export(c,reason),StageProfiler::discard,dev.anneal.client.metal.MetalMetrics::stopCapture);
        } catch (IOException e) {
            AnnealClient.LOGGER.error("Could not write Anneal capture", e);
        }
    }

    @FunctionalInterface
    interface Export { void write() throws IOException; }
    private record Release(Runnable action) implements AutoCloseable {
        public void close(){action.run();}
    }
    static void finishExport(Export export,Runnable discardStages,Runnable stopMetrics) throws IOException {
        // Resources close in reverse order, and preserve the export error with cleanup failures suppressed.
        try(var metrics=new Release(stopMetrics);var stages=new Release(discardStages)){export.write();}
    }

    private static void export(Capture c,String reason) throws IOException {
        long processCpuEnd=processCpuTime(), processWindowEnd=System.nanoTime();
        c.metadata.addProperty("measurement_first_frame_ns",c.count==0?0:c.starts[0]);
        c.metadata.addProperty("measurement_last_frame_end_ns",c.lastRecordedEnd);
        var process=new JsonObject();
        boolean valid=c.processCpuStartNs>=0&&processCpuEnd>=c.processCpuStartNs&&processWindowEnd>c.processWindowStartNs;
        process.addProperty("available",valid);
        if(valid) {
            process.addProperty("cpu_seconds",(processCpuEnd-c.processCpuStartNs)/1e9);
            process.addProperty("wall_seconds",(processWindowEnd-c.processWindowStartNs)/1e9);
            process.addProperty("average_busy_cores",(double)(processCpuEnd-c.processCpuStartNs)/(processWindowEnd-c.processWindowStartNs));
            process.addProperty("window_start_ns",c.processWindowStartNs);
            process.addProperty("window_end_ns",processWindowEnd);
        }
        process.addProperty("scope","Whole JVM CPU across all threads, including workers/JIT/server; boundary window can include the final unrecorded deadline frame. Excludes export. Not CPU power.");
        c.metadata.add("process_cpu_measurement",process);
        Path out = FabricLoader.getInstance().getGameDir().resolve("anneal/benchmarks")
                .resolve(Instant.now().toString().replace(':', '-'));
        Files.createDirectories(out);
        try (var w = Files.newBufferedWriter(out.resolve("frames.csv"))) {
            w.write("frame,start_ns,frame_interval_ns,render_call_wall_ns,screen_open,unfocused,extract_ns,draw_cpu_ns,prepare_ns,compile_ns,upload_ns,limiter_ns,visible_sections\n");
            for (int i = 0; i < c.count; i++) {
                w.write(i + "," + c.starts[i] + "," + c.intervals[i] + "," + c.renderCalls[i]
                        + "," + (c.flags[i] & 1) + "," + ((c.flags[i] >> 1) & 1));
                for(int stage=0;stage<StageProfiler.COUNT;stage++)w.write(","+c.stages[stage][i]);
                w.write(","+c.visibleSections[i]);
                w.write("\n");
            }
        }
        if(c.camera!=null)try(var w=Files.newBufferedWriter(out.resolve("camera.csv"))){
            w.write("frame,start_ns,capture_elapsed_seconds,x,y,z,yaw,pitch\n");
            for(int i=0;i<c.count;i++){w.write(i+","+c.starts[i]+","+((c.starts[i]-c.captureStart)/1e9));for(int axis=0;axis<5;axis++)w.write(","+c.camera[axis][i]);w.write("\n");}
        }
        if(c.execution!=null)try(var w=Files.newBufferedWriter(out.resolve("thread-cpu.csv"))){
            w.write("frame_start_ns,render_thread_cpu_ns,extract_cpu_ns,draw_cpu_ns,prepare_cpu_ns,compile_cpu_ns,upload_cpu_ns,limiter_cpu_ns\n");
            for(int i=0;i<c.count;i++){w.write(c.starts[i]+","+c.renderExecution[i]);for(int stage=0;stage<StageProfiler.COUNT;stage++)w.write(","+c.execution[stage][i]);w.write("\n");}
        }
        c.metadata.addProperty("end_reason", reason);
        c.metadata.add("native_diagnostics_at_end",dev.anneal.client.metal.MetalMetrics.diagnostics());
        c.metadata.add("compilation_at_end",dev.anneal.client.metal.CompilationMetrics.snapshot());
        c.metadata.add("workload_at_end",WorkloadSnapshot.capture(Minecraft.getInstance()));
        c.metadata.addProperty("sample_count", c.count);
        StageProfiler.finish(out,c.warmupEnd);
        dev.anneal.client.metal.MetalMetrics.finish(out,c.count==0?Long.MAX_VALUE:c.starts[0],c.count==0?0:c.starts[c.count-1]);
        c.metadata.add("native_diagnostics_after_metrics_export",dev.anneal.client.metal.MetalMetrics.diagnostics());
        CommonOffscreenSurface.drainAll();
        c.metadata.add("common_offscreen_after_export",new GsonBuilder().create().toJsonTree(CommonOffscreenSurface.diagnostics()));
        c.metadata.addProperty("world_present_at_end", Minecraft.getInstance().level != null);
        c.metadata.addProperty("timing_contract", "renderFrame start-to-start wall time; render_call_wall_ns includes waits, not GPU time");
        c.metadata.addProperty("interval_work_alignment", "Row i frame_interval_ns ends at start_ns(i); it contains the preceding row's render work, not row i's work. The first saved interval has no saved predecessor.");
        Files.writeString(out.resolve("metadata.json"), new GsonBuilder().setPrettyPrinting().create().toJson(c.metadata));
        lastResult = out;
        AnnealClient.LOGGER.info("Anneal capture saved: {} ({} frames, {})", out, c.count, reason);
    }

    private static long processCpuTime() {
        return ProcessHandle.current().info().totalCpuDuration().map(java.time.Duration::toNanos).orElse(-1L);
    }

    public static JsonObject environment() {
        return environment(true);
    }

    /**
     * The run's environment. {@code workload} adds the per-section workload snapshot (about 1.25 MB of JSON built on
     * the render thread): scripted benchmarks want it; a play session's recorder does not take that frame spike.
     */
    public static JsonObject environment(boolean workload) {
        Minecraft mc = Minecraft.getInstance();
        JsonObject j = dev.anneal.client.support.Environment.snapshot();
        Path runContext = FabricLoader.getInstance().getGameDir().resolve("anneal-run-context.json");
        try {
            if (Files.exists(runContext)) j.add("run_context", JsonParser.parseString(Files.readString(runContext)));
        } catch (IOException e) {
            j.addProperty("run_context_error", e.toString());
        }
        j.addProperty("visible_sections", StageProfiler.visibleSections);
        if (workload) j.add("workload", WorkloadSnapshot.capture(mc));
        j.addProperty("player_eye_height", mc.player == null ? 0 : mc.player.getEyeHeight());
        j.addProperty("camera_fluid", mc.gameRenderer.mainCamera().getFluidInCamera().toString());
        var fog = mc.gameRenderer.gameRenderState().levelRenderState.cameraRenderState.fogData;
        var fogJson = new JsonObject();
        fogJson.addProperty("environmental_start", fog.environmentalStart);
        fogJson.addProperty("environmental_end", fog.environmentalEnd);
        fogJson.addProperty("render_distance_start", fog.renderDistanceStart);
        fogJson.addProperty("render_distance_end", fog.renderDistanceEnd);
        fogJson.addProperty("sky_end", fog.skyEnd);
        fogJson.addProperty("cloud_end", fog.cloudEnd);
        j.add("camera_fog", fogJson);
        j.add("compilation", dev.anneal.client.metal.CompilationMetrics.snapshot());
        var gson = new GsonBuilder().create();
        j.add("common_offscreen", gson.toJsonTree(CommonOffscreenSurface.diagnostics()));
        j.add("benchmark_display", BenchmarkDisplay.snapshot(mc.getWindow()));
        boolean bypassed = CommonOffscreenSurface.enabled();
        j.addProperty("limiter_bypassed", bypassed);
        if (bypassed) j.add("effective_fps_limit", com.google.gson.JsonNull.INSTANCE);
        j.addProperty("frame_pacing", bypassed ? "uncapped_common_offscreen" : "game_limiter_and_surface");
        j.addProperty("gpu_timestamp_sampling", StageProfiler.gpuEnabled);
        j.addProperty("thread_cpu_sampling", StageProfiler.threadCpuEnabled);
        j.addProperty("thread_cpu_available", StageProfiler.executionAvailable());
        if (mc.player != null) {
            j.addProperty("x", mc.player.getX());
            j.addProperty("y", mc.player.getY());
            j.addProperty("z", mc.player.getZ());
            j.addProperty("yaw", mc.player.getYRot());
            j.addProperty("pitch", mc.player.getXRot());
            j.addProperty("game_mode", mc.gameMode.getPlayerMode().getName());
        }
        return j;
    }

    private static final class Capture {
        final long[] starts = new long[CAPACITY], intervals = new long[CAPACITY], renderCalls = new long[CAPACITY];
        final byte[] flags = new byte[CAPACITY];
        final int[] visibleSections = new int[CAPACITY];
        final long[][] stages = new long[StageProfiler.COUNT][CAPACITY];
        final JsonObject metadata = environment();
        final long captureStart,warmupEnd, deadline;
        final double[][] camera;
        final long[][] execution;
        final long[] renderExecution;
        long frameStart, previousStart, frameThreadCpuStart, lastRecordedEnd, processWindowStartNs;
        long processCpuStartNs=-1;
        int count;
        boolean measurementSnapshotCaptured;

        Capture(int warmup, int duration,boolean recordCamera) {
            camera=recordCamera?new double[5][CAPACITY]:null;
            execution=StageProfiler.threadCpuEnabled&&StageProfiler.executionAvailable()?new long[StageProfiler.COUNT][CAPACITY]:null;
            renderExecution=execution!=null?new long[CAPACITY]:null;
            long anchorBefore=System.nanoTime();
            Instant wallAnchor=Instant.now();
            long anchorAfter=System.nanoTime();
            metadata.addProperty("wall_clock_anchor_epoch_ns",wallAnchor.getEpochSecond()*1_000_000_000L+wallAnchor.getNano());
            metadata.addProperty("wall_clock_anchor_mono_ns",anchorBefore+(anchorAfter-anchorBefore)/2);
            metadata.addProperty("wall_clock_anchor_uncertainty_ns",(anchorAfter-anchorBefore)/2);
            captureStart=System.nanoTime();
            warmupEnd = captureStart + warmup * 1_000_000_000L;
            deadline = warmupEnd + duration * 1_000_000_000L;
            metadata.addProperty("warmup_seconds", warmup);
            metadata.addProperty("measurement_seconds", duration);
            metadata.addProperty("capture_start_ns",captureStart);
        }
    }
}
