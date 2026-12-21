package dev.anneal.client.metal;

/** Original JNI bridge. Handles are retained Objective-C objects, never Java addresses. */
final class MetalNative {
    static final int PREWARM=56;
    static final int RENAME_WRITE=84,RGSS_EARLY_OUT=86;
    static final int OCCLUSION=93,OCCLUSION_STATS=94;
    static final int THERMAL_STATE=100;
    /** GPU_ICB_RING(out, capacity): the fixed-depth GPU ring's kAnnealIcbRing* counters (render thread). */
    static final int GPU_ICB_RING=150;
    /** Fixed keep-warm (native/anneal_gpu_keep_warm.h): GPU_KEEP_WARM_CONFIG(on, auto) returns 1 when applied;
     *  GPU_KEEP_WARM_STATS(out, capacity) lifetime counters. Both any thread. Ops 170-179 are reserved for presentation timing work. */
    static final int GPU_KEEP_WARM_CONFIG=170,GPU_KEEP_WARM_STATS=171;
    /** OVERLAP_SERIAL(which): 0 = retire serial (the open command buffer, else the last committed), 1 = completed watermark. CPU-only, render thread. */
    static final int OVERLAP_SERIAL=151;
    /** Ops 240-249: leak_watch diagnostics. DEVICE_MEMORY(): MTLDevice.currentAllocatedSize in bytes (-1 without a device);
     *  CPU-only, any thread. */
    static final int DEVICE_MEMORY=240;
    /** Presentation-only HUD observer. CPU-only, render thread. a: 0 stop, 1 start, 2 frame marker (b: nanoTime).
     * Full metric captures own their rows and reject these operations. */
    static final int PRESENTATION_OBSERVER=241;
    /** VSYNC_DISPLAY(longs, capacity) writes built-in flag, display ID and synchronized flag.
     * CPU-only, render thread. It does not change the display or the player's VSync choice. */
    static final int VSYNC_DISPLAY=270;
    /** Private live-scene source. PUBLISH(rows, count) GPU-copies 16-long revision records;
     * RESET(epoch) drops the previous view-area owner. Both render-thread only. */
    static final int SCENE_PUBLISH=280,SCENE_RESET=281;
    /** Private arena attribution: render-thread pass kind, no GPU work. */
    static final int ARENA_DIAGNOSTIC_PASS=283;
    /** SCENE_CONTROL: 0 disable, 1 initialize, 2 query the GPU capability without encoding work. */
    static final int SCENE_PICKER_FAILED=284,SCENE_CONTROL=285;
    static final int INIT=0, RELEASE=1, BUFFER=2, BUFFER_ADDRESS=3, TEXTURE=4, VIEW=5, SAMPLER=6,
        SURFACE=7, CONFIGURE=8, ACQUIRE=9, PRESENT=10, BLIT_SURFACE=11, SUBMIT=12,
        BEGIN_PASS=13, END_PASS=14, PIPELINE=15, UNIFORM_BUFFER=16, UNIFORM_TEXTURE=17,
        VERTEX_BUFFER=18, INDEX_BUFFER=19, DRAW_INDEXED=20, DRAW=21, SCISSOR=22,
        PUSH_CONSTANTS=23, WRITE_BUFFER=24, COPY_BUFFER=25, WRITE_TEXTURE=26,
        READ_TEXTURE=27, COPY_TEXTURE=28, TEXEL_BUFFER=29, WAIT=30, SHUTDOWN=31,
        DRAW_INDIRECT=32, DRAW_INDEXED_INDIRECT=33, MODE=36, FENCE=37, FENCE_WAIT=38, VIEWPORT=39, GPU_INDEXED_ICB=52, PREPARE_GPU_INDEXED_ICB=53;
    static synchronized void load() {
        if(loaded)return;
        try(var stream=MetalNative.class.getResourceAsStream("/native/macos-aarch64/libanneal_metal.dylib")) {
            if(stream==null)throw new IllegalStateException("Anneal native Metal library is missing");
            var root=net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir().resolve("anneal/native");
            var path=NativeLibraryCache.extract(root,stream);
            System.load(path.toAbsolutePath().toString()); loaded=true;
        } catch(Exception ex) { throw new IllegalStateException("Loading Anneal Metal",ex); }
    }
    private static boolean loaded;
    /** Whether the native library is loaded (CPU-only ops need nothing more; offline contracts never load it). */
    static boolean loaded() { return loaded; }
    static native long call(int op,long a,long b,long c,long d,long e,long f);
    static long call(int op) { return call(op,0,0,0,0,0,0); }
    static long call(int op,long a) { return call(op,a,0,0,0,0,0); }
    static long call(int op,long a,long b) { return call(op,a,b,0,0,0,0); }
    static native long pipeline(String description);
    static native String deviceName();
    static native String systemInfo();
    static native String terrainInfo();
    static native long[] metricSamples();
    static native void stopMetricCapture();
    static native long[] cpuSamples();
    static native long[] presentationSamples();
    /** JSON array of on-screen windows above the game's window that overlap it (owner, pid, layer, bounds, alpha). Any thread. */
    static native String overlayWindows();
    static native long[] drainMetricSamples();
    static native long[] drainCpuSamples();
    static native long[] drainPresentationSamples();
}
