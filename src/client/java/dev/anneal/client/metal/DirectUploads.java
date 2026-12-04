package dev.anneal.client.metal;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.systems.RenderSystem;
import java.nio.ByteBuffer;
import java.util.function.LongSupplier;
import org.lwjgl.system.MemoryUtil;

/**
 * {@code direct_uploads} (on by default; exact): chunk-section uploads into vanilla's terrain heaps
 * ({@code UberGpuBuffer}) are written by the CPU straight into the shared-memory heap instead of a blit.
 *
 * <p>Why: a blit that writes a buffer an earlier render pass read waits for that whole pass (fragment stage included),
 * and the next frame's main pass waits for the blit. Uploads come at the end of almost every moving frame, so frames
 * can serialize otherwise independent frames.
 * On unified memory the blit is redundant: the bytes are already in CPU memory and the heap is shared storage.
 *
 * <p>Exactness rests on a completion quarantine: a freed heap range goes back to vanilla's TLSF allocator only after
 * every command buffer that could still read it has completed, so a fresh allocation is never read by an in-flight
 * frame while the CPU writes it. Frees from compile workers get the render thread's retire serial at the next drain
 * (conservative). Development comparisons can use immediate frees and blit writes; returning to direct writes is safe
 * only after every command buffer encoded before the last immediate free has completed (the guard). Player builds
 * keep direct uploads enabled, with the same completion quarantine.
 *
 * <p>Threads: frees come from the render thread and compile workers, always under vanilla's {@code copyLock}; drains,
 * writes and native calls happen on the render thread only.
 */
public final class DirectUploads {
    private DirectUploads() {}

    static volatile boolean requested = true;
    /** direct_arena_uploads: the same for face skip's index arena (FaceSkipArena owns its own quarantine). */
    static volatile boolean arenaRequested = true;

    /** Test hooks: the serial clocks (native op 151 by default). */
    static LongSupplier retireClock = () -> MetalNative.call(MetalNative.OVERLAP_SERIAL, 0);
    static LongSupplier completedClock = () -> MetalNative.call(MetalNative.OVERLAP_SERIAL, 1);
    static java.util.function.BooleanSupplier onRenderThread = RenderSystem::isOnRenderThread;

    static final long UNRESOLVED = -1;

    /** Ordered ring of deferred frees. Not on MemoryStack; grows by doubling. */
    static final class CompletionQuarantine {
        private Object[] owners = new Object[256];
        private Runnable[] frees = new Runnable[256];
        private long[] serials = new long[256];
        private int head, size, maxSize;
        long deferred, drained;

        synchronized void defer(Object owner, Runnable free, long serial) {
            if (size == serials.length) grow();
            int i = (head + size) % serials.length;
            owners[i] = owner; frees[i] = free; serials[i] = serial;
            size++; deferred++;
            if (size > maxSize) maxSize = size;
        }

        private void grow() {
            int n = serials.length * 2;
            Object[] o = new Object[n]; Runnable[] f = new Runnable[n]; long[] s = new long[n];
            for (int k = 0; k < size; k++) {
                int i = (head + k) % serials.length;
                o[k] = owners[i]; f[k] = frees[i]; s[k] = serials[i];
            }
            owners = o; frees = f; serials = s; head = 0;
        }

        /** Sets every worker-queued entry to {@code serial} (render thread, before draining). */
        synchronized void resolve(long serial) {
            for (int k = 0; k < size; k++) {
                int i = (head + k) % serials.length;
                if (serials[i] == UNRESOLVED) serials[i] = serial;
            }
        }

        /**
         * Frees, in order, every entry whose serial has completed. Stops at the first unresolved or pending entry, so
         * order (and thus vanilla's allocator sequence) is kept. Returns how many were freed.
         */
        synchronized int drain(long completed) {
            int n = 0;
            while (size > 0) {
                long s = serials[head];
                if (s == UNRESOLVED || s > completed) break;
                Runnable free = frees[head];
                owners[head] = null; frees[head] = null;
                head = (head + 1) % serials.length; size--;
                free.run();
                n++;
            }
            drained += n;
            return n;
        }

        /** Drops one owner's entries (its heaps are being closed). */
        synchronized void forget(Object owner) {
            int kept = 0;
            for (int k = 0; k < size; k++) {
                int i = (head + k) % serials.length;
                if (owners[i] == owner) continue;
                int j = (head + kept) % serials.length;
                owners[j] = owners[i]; frees[j] = frees[i]; serials[j] = serials[i];
                kept++;
            }
            for (int k = kept; k < size; k++) { int j = (head + k) % serials.length; owners[j] = null; frees[j] = null; }
            size = kept;
        }

        synchronized void clear() {
            java.util.Arrays.fill(owners, null); java.util.Arrays.fill(frees, null);
            head = 0; size = 0; maxSize = 0; deferred = 0; drained = 0;
        }

        synchronized int size() { return size; }
        synchronized int maxSize() { return maxSize; }
    }

    static final CompletionQuarantine HEAPS = new CompletionQuarantine();

    // Guard state (render thread except unsafePending).
    private static long unsafeUntil;
    private static volatile boolean unsafePending;
    private static int scope;
    private static long scopeUnsafeUntil;
    private static boolean scopeOn;

    // Counters.
    private static long directWrites, directBytes, guardFallbacks;
    private static final java.util.concurrent.atomic.AtomicLong offThreadFrees = new java.util.concurrent.atomic.AtomicLong(),
        immediateFrees = new java.util.concurrent.atomic.AtomicLong();

    enum Route { DIRECT, BLIT }

    static Route decide(boolean on, boolean inScope, long completed, long unsafeUntil) {
        if (!on || !inScope) return Route.BLIT;
        return completed >= unsafeUntil ? Route.DIRECT : Route.BLIT;
    }

    public static void configure(JsonObject json) {
        if (!dev.anneal.BuildProfile.DEVELOPMENT) return;
        requested = MetalBackend.flag(json, "direct_uploads", true);
        arenaRequested = MetalBackend.flag(json, "direct_arena_uploads", true);
    }

    public static boolean enabled() { return !dev.anneal.BuildProfile.DEVELOPMENT || requested; }
    public static void setEnabled(boolean on) { if (dev.anneal.BuildProfile.DEVELOPMENT) requested = on; }
    public static boolean arenaEnabled() { return !dev.anneal.BuildProfile.DEVELOPMENT || arenaRequested; }
    public static void setArenaEnabled(boolean on) { if (dev.anneal.BuildProfile.DEVELOPMENT) arenaRequested = on; }

    /**
     * Called for every TLSF free of an {@code UberGpuBuffer} heap range (under vanilla's copyLock). With the option on
     * the free waits in the quarantine; off, it runs now and the guard remembers it.
     */
    public static void free(Object owner, Runnable original) {
        boolean render = onRenderThread.getAsBoolean();
        if (enabled()) {
            if (render) HEAPS.defer(owner, original, retireClock.getAsLong());
            else { offThreadFrees.incrementAndGet(); HEAPS.defer(owner, original, UNRESOLVED); }
        } else {
            original.run();
            immediateFrees.incrementAndGet();
            if (render) unsafeUntil = Math.max(unsafeUntil, retireClock.getAsLong());
            else unsafePending = true;
        }
    }

    private static void foldPending() {
        if (unsafePending) { unsafePending = false; unsafeUntil = Math.max(unsafeUntil, retireClock.getAsLong()); }
    }

    /** Head of every {@code uploadStagedAllocations} (render thread, under copyLock): frees what has completed. */
    public static void drainHeaps() {
        foldPending();
        if (HEAPS.size() == 0) return;
        HEAPS.resolve(retireClock.getAsLong());
        HEAPS.drain(completedClock.getAsLong());
    }

    public static void forgetHeaps(Object owner) { HEAPS.forget(owner); }

    /** leak_watch gauge (any thread; the quarantine is synchronized): heap frees waiting for their command buffers. */
    public static long quarantined() { return HEAPS.size(); }

    public static void beginScope() {
        foldPending();
        if (scope++ == 0) { scopeUnsafeUntil = unsafeUntil; scopeOn = enabled(); }
    }

    /** A scope with its own option and guard serial (face skip's arena). Render thread. */
    static void beginScope(boolean on, long guard) {
        if (scope++ == 0) { scopeUnsafeUntil = guard; scopeOn = on; }
    }

    public static void endScope() { if (scope > 0) scope--; }

    /** Render thread, from {@code MetalEncoder.writeToBuffer}. True when the bytes were written directly. */
    static boolean write(MetalBuffer buffer, long offset, ByteBuffer data) {
        if (scope == 0) return false;
        Route route = decide(scopeOn, true, scopeOn ? completedClock.getAsLong() : 0, scopeUnsafeUntil);
        if (route == Route.BLIT) {
            if (scopeOn) guardFallbacks++;
            return false;
        }
        long base = SharedBuffers.address(buffer);
        if (base == 0) return false;
        int n = data.remaining();
        MemoryUtil.memCopy(MemoryUtil.memAddress(data), base + offset, n);
        directWrites++; directBytes += n;
        return true;
    }

    static long directWrites() { return directWrites; }

    public static JsonObject diagnostics() {
        var o = new JsonObject();
        o.addProperty("enabled", enabled());
        o.addProperty("arena_enabled", arenaEnabled());
        o.addProperty("direct_writes", directWrites);
        o.addProperty("direct_bytes", directBytes);
        o.addProperty("guard_fallbacks", guardFallbacks);
        o.addProperty("deferred", HEAPS.deferred);
        o.addProperty("drained", HEAPS.drained);
        o.addProperty("queued", HEAPS.size());
        o.addProperty("max_queued", HEAPS.maxSize());
        o.addProperty("off_thread_frees", offThreadFrees.get());
        o.addProperty("immediate_frees", immediateFrees.get());
        return o;
    }

    public static String summary() { return "direct writes " + directWrites + ", bytes " + directBytes + ", guard fallbacks " + guardFallbacks; }

    /** Test hook: resets counters and guard state. */
    static void resetForTest() {
        HEAPS.clear();
        unsafeUntil = 0; unsafePending = false; scope = 0; scopeUnsafeUntil = 0; scopeOn = false;
        directWrites = directBytes = guardFallbacks = 0;
        offThreadFrees.set(0); immediateFrees.set(0);
    }
}
