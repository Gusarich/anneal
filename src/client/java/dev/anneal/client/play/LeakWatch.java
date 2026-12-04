package dev.anneal.client.play;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.anneal.client.AnnealClient;
import java.lang.management.BufferPoolMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongSupplier;
import net.minecraft.client.Minecraft;
import org.jspecify.annotations.Nullable;

/**
 * Developer-only memory growth diagnostics.
 *
 * <p>The render thread records the current level once a second through a weak reference.
 * A daemon samples JVM, Metal and feature counters. Sampling does not change game state.
 *
 * <p>Each closed minute records the minimum, peak and last value of each gauge. A growth
 * alarm requires nondecreasing minimums over the configured window, growth in at least
 * max(3, window / 3) minutes, and both the absolute and relative thresholds. A later alarm
 * requires another full threshold. A bound alarm fires once per excursion above a limit.
 *
 * <p>Alarms are rate-limited in the log and retained in the diagnostic session. Object-owned
 * caches have no central count. Their retained memory appears in JVM totals, and retained
 * levels appear in the reachable-level count.
 */
public final class LeakWatch {
    private LeakWatch() {}

    static final long SECOND = 1_000_000_000L, MINUTE = 60 * SECOND;
    static final long MIB = 1L << 20, GIB = 1L << 30;
    static final int DEFAULT_WINDOW = 10, MIN_WINDOW = 3, MAX_WINDOW = 30;
    /** Closed minutes kept per gauge: the longest window plus one. */
    static final int HISTORY = MAX_WINDOW + 1;
    /** A value nobody measured: the gauge's feature is off or not created, or the read failed. */
    static final long MISSING = Long.MIN_VALUE;
    static final int BOUND = 1, GROWTH = 2;
    /** Alarms logged per gauge (later ones only counted and recorded); alarm events per gauge. */
    static final int LOGGED_PER_GAUGE = 3, EVENTS_PER_GAUGE = 20, KEPT_MESSAGES = 16;
    static final String NOT_COVERED = "outline_memo (on their sequences), "
        + "nametag_memo (on entities), sign_lines (keeps nothing): no central count; their memory shows in jvm.heap_after_gc, a "
        + "level they keep alive in world.levels_alive";

    // ------------------------------------------------------------------ option

    private static volatile boolean enabled = false;
    private static volatile int window = DEFAULT_WINDOW;

    public static void configure(JsonObject json) {
        if (json.has("leak_watch")) {
            var v = json.get("leak_watch");
            if (!v.isJsonPrimitive() || !v.getAsJsonPrimitive().isBoolean()) throw new IllegalArgumentException("leak_watch must be boolean");
            enabled = v.getAsBoolean();
        } else enabled = false;
        if (json.has("leak_watch_minutes")) {
            var v = json.get("leak_watch_minutes");
            if (!v.isJsonPrimitive() || !v.getAsJsonPrimitive().isNumber()) throw new IllegalArgumentException("leak_watch_minutes must be a number");
            window = clampWindow(v.getAsDouble());
        } else window = DEFAULT_WINDOW;
    }

    static int clampWindow(double v) { return Double.isNaN(v) ? DEFAULT_WINDOW : (int) Math.max(MIN_WINDOW, Math.min(MAX_WINDOW, Math.rint(v))); }

    public static boolean enabled() { return enabled; }

    /**
     * Runtime switch. Off ends the watcher at its next wake (its history goes); on starts a new one at the next tick (also
     * after an error stopped it).
     */
    public static synchronized void setEnabled(boolean on) {
        if (on == enabled) return;
        enabled = on;
        generation++;
        if (on) {
            noticeEpoch++;
            disabledReason = "";noticeFailure = "";failed = false;
            dev.anneal.client.support.Notices.dismiss("leak-watch");
        }
        Thread t = thread;
        if (!on && t != null) LockSupport.unpark(t);
    }

    public static double windowMinutes() { return window; }

    /** leak_watch_minutes: the growth window, 3 to 30 minutes; applies from the next closed minute. */
    public static void setWindowMinutes(double v) { window = clampWindow(v); }

    // ------------------------------------------------------------------ gauges

    /**
     * One size counter. {@code read} returns a negative number when there is nothing to measure (the feature is off or not
     * created); {@code bound} a negative number when the structure has no design bound. {@code minGrowth} {@code <= 0}: no
     * growth alarm (bounded or report-only). {@code renderThread}: read on the render thread (a weak or locked table only it
     * uses), else on the watcher thread (thread-safe structures, or plain fields read racily: a stale value is fine here).
     */
    record Gauge(String name, String unit, boolean renderThread, LongSupplier read, LongSupplier bound, long minGrowth,
                 int minGrowthPct, String what) {}

    private static final LongSupplier UNBOUNDED = () -> -1;

    private static Gauge watch(String name, String unit, LongSupplier read, long minGrowth, int pct, String what) {
        return new Gauge(name, unit, false, read, UNBOUNDED, minGrowth, pct, what);
    }

    private static Gauge bounded(String name, String unit, LongSupplier read, LongSupplier bound, String what) {
        return new Gauge(name, unit, false, read, bound, 0, 0, what);
    }

    /** Every gauge, in report order. New ones go at the end of their group. */
    static final Gauge[] GAUGES = {
        // The process: what any leak eventually shows in.
        watch("jvm.heap_after_gc", "bytes", LeakWatch::heapAfterGc, 512 * MIB, 25, "old generation in use after its last collection (live data)"),
        // Report only: between major collections generational ZGC's old garbage lifts the floor for many minutes.
        watch("jvm.heap_used", "bytes", LeakWatch::heapUsed, 0, 0, "heap in use, garbage included (report only)"),
        watch("jvm.metaspace", "bytes", LeakWatch::metaspace, 64 * MIB, 20, "class metadata"),
        watch("jvm.classes", "count", LeakWatch::classes, 5_000, 20, "loaded classes"),
        watch("jvm.threads", "count", LeakWatch::threads, 16, 25, "live Java threads"),
        watch("jvm.direct_buffers", "bytes", LeakWatch::directBuffers, 256 * MIB, 50, "NIO direct buffers"),
        watch("gpu.allocated", "bytes", dev.anneal.client.metal.MetalMetrics::deviceAllocatedBytes, 512 * MIB, 20,
            "MTLDevice.currentAllocatedSize: every buffer, texture and heap of the process"),
        watch("world.levels_alive", "count", LeakWatch::levelsAlive, 3, 0,
            "client levels not yet collected (one while in a world; old ones should go after a hop)"),
        // Completion-owned arenas and quarantine queues.
        bounded("face_skip.arena_used_bytes", "bytes", dev.anneal.client.metal.FaceSkip::arenaUsedBytes,
            dev.anneal.client.metal.FaceSkip::arenaCapacity, "face-list index arena in use (bound: its size)"),
        watch("face_skip.arena_quarantined_bytes", "bytes", dev.anneal.client.metal.FaceSkip::arenaQuarantinedBytes, 64 * MIB, 100,
            "freed arena ranges waiting for their command buffers"),
        watch("direct_uploads.quarantined", "count", dev.anneal.client.metal.DirectUploads::quarantined, 4_096, 100,
            "heap frees waiting for their command buffers"),
        watch("terrain_groups.live_groups", "count", dev.anneal.client.metal.MetalMetrics::terrainLiveGroups, 4_096, 100,
            "terrain draw groups alive at the last sweep"),
    };

    static final int RENDER_GAUGES = countRender();

    private static int countRender() {
        int n = 0;
        for (Gauge g : GAUGES) if (g.renderThread()) n++;
        return n;
    }

    // ------------------------------------------------------------------ the render thread's part

    /** The values of the render-thread gauges at the last sample (indexed like {@link #GAUGES}); MISSING elsewhere. */
    private static final long[] renderValues = new long[GAUGES.length];
    private static volatile long renderStamp;
    private static long lastRenderSample, renderSamples;
    private static final WeakReference<Object> NO_LEVEL = new WeakReference<>(null);
    private static WeakReference<Object> lastLevel = NO_LEVEL;
    private static final List<WeakReference<Object>> LEVELS = new ArrayList<>();

    /** End of every client tick (EndOfTick), title screen included. */
    public static void tick(Minecraft mc) {
        if (!enabled || failed) return;
        try {
            ensureStarted();
            Object level = mc.level;
            if (level != lastLevel.get()) noteLevel(level);
            long now = System.nanoTime();
            if (now - lastRenderSample < SECOND) return;
            lastRenderSample = now;
            sampleRender();
        } catch (Throwable t) {
            fail("tick", t);
        }
    }

    /** Reads the render-thread gauges into {@link #renderValues}. No allocation (LeakWatchContracts measures it). */
    static void sampleRender() {
        Gauge[] gs = GAUGES;
        long[] out = renderValues;
        for (int i = 0; i < gs.length; i++) if (gs[i].renderThread()) out[i] = read(gs[i]);
        renderSamples++;
        renderStamp = System.nanoTime();
    }

    /** A level change (render thread): the census keeps a weak reference to each level seen. */
    static void noteLevel(@Nullable Object level) {
        if (level == null) { lastLevel = NO_LEVEL; return; }
        var ref = new WeakReference<Object>(level);
        lastLevel = ref;
        synchronized (LEVELS) { LEVELS.add(ref); }
    }

    /** Client levels seen and not yet collected (any thread). */
    static long levelsAlive() {
        synchronized (LEVELS) {
            LEVELS.removeIf(r -> r.get() == null);
            return LEVELS.size();
        }
    }

    // ------------------------------------------------------------------ the watcher thread

    private static volatile int generation;
    private static volatile int startedGeneration = -1;
    private static volatile @Nullable Thread thread;
    private static volatile boolean failed;
    private static volatile String disabledReason = "";
    private static volatile Throwable firstFailure;
    private static volatile String failureReason = "", noticeFailure = "";
    private static long noticeEpoch;
    /** Guards {@link #tracker}, the counters below and the kept messages. */
    private static final Object LOCK = new Object();
    private static @Nullable Tracker tracker;
    private static long samples, readErrors, alarmsTotal;
    private static final ArrayDeque<String> messages = new ArrayDeque<>();
    private static final long[] eventsByGauge = new long[GAUGES.length];
    private static volatile String firstError = "";

    /** The sampling period and the minute (contracts shorten both). */
    static volatile long sampleNanos = SECOND, minuteNanos = MINUTE;

    /** A watcher for the current generation, started once (render thread; contracts call it directly). */
    static void ensureStarted() {
        if (enabled && !failed && (thread == null || startedGeneration != generation)) start();
    }

    /** A watcher for this generation (the previous one ends at its next wake). */
    private static void start() {
        int gen = generation;
        startedGeneration = gen;
        Thread t = new Thread(() -> run(gen), "Anneal leak watch");
        t.setDaemon(true);
        thread = t;
        t.start();
    }

    private static void run(int gen) {
        try {
            var tr = new Tracker(GAUGES.length, HISTORY);
            synchronized (LOCK) {
                tracker = tr;
                samples = 0;
                java.util.Arrays.fill(eventsByGauge, 0);
            }
            long[] values = new long[GAUGES.length], bounds = new long[GAUGES.length], growth = new long[GAUGES.length];
            int[] pct = new int[GAUGES.length];
            for (int i = 0; i < GAUGES.length; i++) { growth[i] = GAUGES[i].minGrowth(); pct[i] = GAUGES[i].minGrowthPct(); }
            List<Object[]> alarms = new ArrayList<>();
            Tracker.Sink sink = (g, kind, value, reference, minutes, rises) -> alarms.add(new Object[] {g, kind, value, reference, minutes, rises});
            long next = System.nanoTime(), minuteStart = next;
            while (enabled && gen == generation) {
                long period = sampleNanos, minuteLength = minuteNanos;
                next += period;
                long wait;
                while ((wait = next - System.nanoTime()) > 0 && enabled && gen == generation) LockSupport.parkNanos(wait);
                if (!enabled || gen != generation) break;
                long now = System.nanoTime();
                if (now - next > 5 * period) next = now;   // the process was stopped: no burst of catch-up samples
                boolean freshRender = now - renderStamp <= 3 * Math.max(period, SECOND);
                for (int i = 0; i < GAUGES.length; i++) {
                    Gauge g = GAUGES[i];
                    values[i] = g.renderThread() ? (freshRender ? renderValues[i] : MISSING) : read(g);
                    bounds[i] = boundOf(g);
                }
                JsonObject minute = null;
                synchronized (LOCK) {
                    samples++;
                    tr.sample(values, bounds, sink);
                    if (now - minuteStart >= minuteLength) {
                        minuteStart = now - (now - minuteStart) % minuteLength;
                        tr.closeMinute(window, growth, pct, sink);
                        minute = minuteEvent(tr);
                    }
                }
                if (minute != null) PlayRecorder.diagnostic("leak_watch", minute);
                for (Object[] a : alarms) report(tr, (int) a[0], (int) a[1], (long) a[2], (long) a[3], (int) a[4], (int) a[5]);
                alarms.clear();
            }
        } catch (Throwable t) {
            fail("watcher", t);
        }
    }

    /** A gauge's design bound now, or -1 (none, or its supplier failed). */
    static long boundOf(Gauge g) {
        try { return g.bound().getAsLong(); } catch (Throwable e) { return -1; }
    }

    /** One gauge read; a negative value or a throw is MISSING (a throw is counted and named once). */
    static long read(Gauge g) {
        try {
            long v = g.read().getAsLong();
            return v < 0 ? MISSING : v;
        } catch (Throwable t) {
            readErrors++;
            if (firstError.isEmpty()) firstError = g.name() + ": " + t;
            return MISSING;
        }
    }

    /** Contracts: stops the watcher and forgets its history, errors and the level census (the option stays as it is). */
    static void resetForTests() {
        generation++;
        Thread t = thread;
        if (t != null) {
            LockSupport.unpark(t);
            try { t.join(5_000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        thread = null;
        startedGeneration = -1;
        failed = false;
        disabledReason = "";
        firstFailure = null;failureReason = "";noticeFailure = "";noticeEpoch = 0;
        readErrors = 0;
        firstError = "";
        synchronized (LOCK) {
            tracker = null;
            samples = 0;
            alarmsTotal = 0;
            messages.clear();
            java.util.Arrays.fill(eventsByGauge, 0);
        }
        synchronized (LEVELS) { LEVELS.clear(); }
        lastLevel = NO_LEVEL;
        sampleNanos = SECOND;
        minuteNanos = MINUTE;
    }

    /** Contracts: the watcher's tracker (null before one started). */
    static @Nullable Tracker trackerForTests() {
        synchronized (LOCK) { return tracker; }
    }

    private static synchronized void fail(String where, Throwable t) {
        if (failed) return;
        disabledReason = where + ": " + t;
        if (firstFailure == null) { firstFailure = t;failureReason = disabledReason; }
        failed = true;
        long receipt = noticeEpoch;
        try { dev.anneal.client.support.Notices.warn("leak-watch", "Memory monitoring stopped", disabledReason); }
        catch (RuntimeException | LinkageError reporting) {
            if (receipt == noticeEpoch && failed) noticeFailure = reporting.toString();
            if (reporting != t) t.addSuppressed(reporting);
        }
        try { AnnealClient.LOGGER.warn("Anneal leak_watch stopped after an error in {}; nothing else changes", where, t); }
        catch (RuntimeException | LinkageError reporting) { if (reporting != t) t.addSuppressed(reporting); }
    }

    /** One alarm (watcher thread): a log line (the first few per gauge), a play-session event, the kept messages. */
    private static void report(Tracker tr, int g, int kind, long value, long reference, int minutes, int rises) {
        Gauge gauge = GAUGES[g];
        String text = message(gauge, kind, value, reference, minutes, rises);
        long logged;
        synchronized (LOCK) {
            alarmsTotal++;
            if (messages.size() == KEPT_MESSAGES) messages.removeFirst();
            messages.addLast(text);
            logged = tr.alarms[g];
            eventsByGauge[g]++;
            if (eventsByGauge[g] > EVENTS_PER_GAUGE) return;
        }
        if (logged <= LOGGED_PER_GAUGE) AnnealClient.LOGGER.warn("Anneal leak_watch: {}", text);
        var e = new JsonObject();
        e.addProperty("gauge", gauge.name());
        e.addProperty("kind", kind == BOUND ? "bound" : "growth");
        e.addProperty("unit", gauge.unit());
        e.addProperty("value", value);
        e.addProperty(kind == BOUND ? "bound" : "first", reference);
        if (kind == GROWTH) {
            e.addProperty("minutes", minutes);
            e.addProperty("rises", rises);
        }
        e.addProperty("message", text);
        PlayRecorder.diagnostic("leak_alarm", e);
    }

    static String message(Gauge gauge, int kind, long value, long reference, int minutes, int rises) {
        if (kind == BOUND)
            return String.format(Locale.ROOT, "%s %s is over its bound %s (%s)", gauge.name(), amount(value, gauge.unit()),
                amount(reference, gauge.unit()), gauge.what());
        String pct = reference > 0 ? String.format(Locale.ROOT, " (+%.0f%%)", 100.0 * (value - reference) / reference) : "";
        return String.format(Locale.ROOT, "%s grew %s -> %s%s over %d min, rising in %d of them (%s)", gauge.name(),
            amount(reference, gauge.unit()), amount(value, gauge.unit()), pct, minutes, rises, gauge.what());
    }

    static String amount(long v, String unit) {
        if (!unit.equals("bytes")) return String.format(Locale.ROOT, "%,d", v);
        if (v >= GIB) return String.format(Locale.ROOT, "%.2f GiB", v / (double) GIB);
        if (v >= MIB) return String.format(Locale.ROOT, "%.1f MiB", v / (double) MIB);
        return String.format(Locale.ROOT, "%,d B", v);
    }

    /** The {@code leak_watch} play-session event of the minute just closed: floor, peak and last per measured gauge. */
    static JsonObject minuteEvent(Tracker tr) {
        var o = new JsonObject();
        int m = tr.minutes - 1;
        o.addProperty("minute", m);
        o.addProperty("window_min", window);
        var floor = new JsonObject();
        var peak = new JsonObject();
        var last = new JsonObject();
        for (int g = 0; g < GAUGES.length; g++) {
            long f = tr.floor(g, m);
            if (f == MISSING) continue;
            floor.addProperty(GAUGES[g].name(), f);
            peak.addProperty(GAUGES[g].name(), tr.peak(g, m));
            last.addProperty(GAUGES[g].name(), tr.last(g, m));
        }
        o.add("floor", floor);
        o.add("peak", peak);
        o.add("last", last);
        var bytes = new JsonArray();
        var reportOnly = new JsonArray();
        for (Gauge g : GAUGES) {
            if (g.unit().equals("bytes")) bytes.add(g.name());
            if (g.minGrowth() <= 0 && boundOf(g) < 0) reportOnly.add(g.name());
        }
        o.add("bytes", bytes);   // the gauges counted in bytes (the others are counts)
        o.add("report_only", reportOnly);   // no growth rule and no bound: shown, never flagged
        return o;
    }

    // ------------------------------------------------------------------ the JVM's numbers (watcher thread)

    private static volatile List<MemoryPoolMXBean> oldPools, heapPools;
    private static volatile @Nullable MemoryPoolMXBean metaspacePool;
    private static volatile @Nullable BufferPoolMXBean directPool;

    private static void beans() {
        if (heapPools != null) return;
        var old = new ArrayList<MemoryPoolMXBean>();
        var heap = new ArrayList<MemoryPoolMXBean>();
        for (var pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP) {
                heap.add(pool);
                String name = pool.getName().toLowerCase(Locale.ROOT);
                if (name.contains("old") || name.contains("tenured")) old.add(pool);
            } else if (pool.getName().equals("Metaspace")) metaspacePool = pool;
        }
        for (var pool : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)) if (pool.getName().equals("direct")) directPool = pool;
        oldPools = old;
        heapPools = heap;
    }

    /** The old generation's use after its last collection (ZGC Old Generation, G1 Old Gen); all heap pools' without one. */
    static long heapAfterGc() {
        beans();
        long sum = 0;
        boolean any = false;
        for (var pool : oldPools.isEmpty() ? heapPools : oldPools) {
            MemoryUsage u = pool.getCollectionUsage();   // null: the pool does not report it
            if (u == null) continue;
            sum += u.getUsed();
            any = true;
        }
        return any ? sum : -1;
    }

    static long heapUsed() { return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed(); }

    static long metaspace() {
        beans();
        var pool = metaspacePool;
        return pool == null ? -1 : pool.getUsage().getUsed();
    }

    static long classes() { return ManagementFactory.getClassLoadingMXBean().getLoadedClassCount(); }

    static long threads() { return ManagementFactory.getThreadMXBean().getThreadCount(); }

    static long directBuffers() {
        beans();
        var pool = directPool;
        return pool == null ? -1 : pool.getMemoryUsed();
    }

    // ------------------------------------------------------------------ history and alarm rules

    /**
     * Per-gauge per-minute history and the two alarm rules; free of game classes (LeakWatchContracts). Not thread-safe: the
     * watcher holds {@link #LOCK}.
     */
    static final class Tracker {
        /** Receives alarms: gauge, BOUND or GROWTH, value, bound (BOUND) or the window's first floor (GROWTH), minutes, rises. */
        interface Sink { void alarm(int gauge, int kind, long value, long reference, int minutes, int rises); }

        final int n, capacity;
        final long[] minuteMin, minuteMax, minuteLast;
        final int[] minuteCount;
        final long[][] floors, peaks, lasts;
        /** Closed minutes. */
        int minutes;
        /** The first closed floor of each gauge, the minute it closed, and the largest peak seen. */
        final long[] firstFloor, maxPeak, now;
        final int[] firstMinute;
        /** The floor of the last growth alarm (MISSING before one); a bound excursion in progress; alarms per gauge. */
        final long[] alarmedFloor;
        final boolean[] over;
        final int[] alarms;

        Tracker(int n, int capacity) {
            this.n = n;
            this.capacity = capacity;
            minuteMin = new long[n]; minuteMax = new long[n]; minuteLast = new long[n]; minuteCount = new int[n];
            floors = new long[n][capacity]; peaks = new long[n][capacity]; lasts = new long[n][capacity];
            firstFloor = new long[n]; maxPeak = new long[n]; now = new long[n]; firstMinute = new int[n];
            alarmedFloor = new long[n]; over = new boolean[n]; alarms = new int[n];
            java.util.Arrays.fill(firstFloor, MISSING);
            java.util.Arrays.fill(maxPeak, MISSING);
            java.util.Arrays.fill(now, MISSING);
            java.util.Arrays.fill(alarmedFloor, MISSING);
        }

        /** One sample per gauge (MISSING: not measured) with its bound (negative: none). A bound excursion alarms once. */
        void sample(long[] values, long[] bounds, Sink sink) {
            for (int g = 0; g < n; g++) {
                long v = values[g];
                now[g] = v;
                if (v == MISSING) continue;
                if (minuteCount[g]++ == 0) { minuteMin[g] = v; minuteMax[g] = v; }
                else { if (v < minuteMin[g]) minuteMin[g] = v; if (v > minuteMax[g]) minuteMax[g] = v; }
                minuteLast[g] = v;
                long b = bounds[g];
                if (b >= 0 && v > b) {
                    if (!over[g]) {
                        over[g] = true;
                        alarms[g]++;
                        sink.alarm(g, BOUND, v, b, 0, 0);
                    }
                } else over[g] = false;
            }
        }

        /** Ends the current minute (floor = its minimum, peak, last value per gauge) and applies the growth rule. */
        void closeMinute(int window, long[] minGrowth, int[] minGrowthPct, Sink sink) {
            int slot = minutes % capacity;
            for (int g = 0; g < n; g++) {
                boolean measured = minuteCount[g] > 0;
                floors[g][slot] = measured ? minuteMin[g] : MISSING;
                peaks[g][slot] = measured ? minuteMax[g] : MISSING;
                lasts[g][slot] = measured ? minuteLast[g] : MISSING;
                minuteCount[g] = 0;
                if (measured) {
                    if (firstFloor[g] == MISSING) { firstFloor[g] = minuteMin[g]; firstMinute[g] = minutes; }
                    if (maxPeak[g] == MISSING || minuteMax[g] > maxPeak[g]) maxPeak[g] = minuteMax[g];
                }
            }
            minutes++;
            int w = Math.max(MIN_WINDOW, Math.min(window, capacity - 1));
            for (int g = 0; g < n; g++) growth(g, w, minGrowth[g], minGrowthPct[g], sink);
        }

        static int minRises(int window) { return Math.max(3, window / 3); }

        private void growth(int g, int window, long minGrowth, int minGrowthPct, Sink sink) {
            if (minGrowth <= 0 || minutes < window + 1) return;
            long first = floor(g, minutes - 1 - window), previous = first;
            if (first == MISSING) return;
            int rises = 0;
            for (int m = minutes - window; m < minutes; m++) {
                long f = floor(g, m);
                if (f == MISSING || f < previous) return;
                if (f > previous) rises++;
                previous = f;
            }
            long grew = previous - first;
            if (grew < minGrowth || rises < minRises(window)) return;
            if (first > 0 && (double) grew * 100 < (double) minGrowthPct * first) return;
            if (alarmedFloor[g] != MISSING && previous < alarmedFloor[g] + minGrowth) return;
            alarmedFloor[g] = previous;
            alarms[g]++;
            sink.alarm(g, GROWTH, previous, first, window, rises);
        }

        long floor(int g, int minute) { return kept(minute) ? floors[g][minute % capacity] : MISSING; }
        long peak(int g, int minute) { return kept(minute) ? peaks[g][minute % capacity] : MISSING; }
        long last(int g, int minute) { return kept(minute) ? lasts[g][minute % capacity] : MISSING; }
        private boolean kept(int minute) { return minute >= 0 && minute < minutes && minute >= minutes - capacity; }

        /** Least-squares slope of the kept floors, per minute (NaN with fewer than two). */
        double slope(int g) {
            double sx = 0, sy = 0, sxx = 0, sxy = 0;
            int k = 0;
            for (int m = Math.max(0, minutes - capacity); m < minutes; m++) {
                long f = floor(g, m);
                if (f == MISSING) continue;
                sx += m; sy += f; sxx += (double) m * m; sxy += (double) m * f; k++;
            }
            if (k < 2) return Double.NaN;
            double d = k * sxx - sx * sx;
            return d == 0 ? Double.NaN : (k * sxy - sx * sy) / d;
        }
    }

    // ------------------------------------------------------------------ reports

    public static JsonObject diagnostics() {
        var o = new JsonObject();
        o.addProperty("requested", enabled);
        o.addProperty("enabled", enabled && !failed);
        o.addProperty("first_failure", failureReason);
        o.addProperty("notice_failure", noticeFailure);
        o.addProperty("window_minutes", window);
        Thread t = thread;
        o.addProperty("running", t != null && t.isAlive() && enabled && !failed);
        o.addProperty("disabled_reason", disabledReason);
        o.addProperty("render_samples", renderSamples);
        o.addProperty("read_errors", readErrors);
        if (!firstError.isEmpty()) o.addProperty("first_read_error", firstError);
        o.addProperty("not_covered", NOT_COVERED);
        synchronized (LOCK) {
            var tr = tracker;
            o.addProperty("samples", samples);
            o.addProperty("minutes", tr == null ? 0 : tr.minutes);
            o.addProperty("alarms", alarmsTotal);
            var log = new JsonArray();
            for (String m : messages) log.add(m);
            o.add("alarm_log", log);
            var gauges = new JsonObject();
            for (int g = 0; g < GAUGES.length; g++) {
                Gauge gauge = GAUGES[g];
                var e = new JsonObject();
                e.addProperty("unit", gauge.unit());
                if (tr != null) {
                    if (tr.now[g] != MISSING) e.addProperty("now", tr.now[g]);
                    if (tr.firstFloor[g] != MISSING) {
                        e.addProperty("first_floor", tr.firstFloor[g]);
                        e.addProperty("first_minute", tr.firstMinute[g]);
                        e.addProperty("floor", tr.floor(g, tr.minutes - 1) == MISSING ? null : tr.floor(g, tr.minutes - 1));
                        e.addProperty("peak", tr.maxPeak[g]);
                        double s = tr.slope(g);
                        if (!Double.isNaN(s)) e.addProperty("per_min", Math.round(s * 10) / 10.0);
                    }
                    if (tr.alarms[g] > 0) e.addProperty("alarms", tr.alarms[g]);
                }
                long b = boundOf(gauge);
                if (b >= 0) e.addProperty("bound", b);
                if (gauge.minGrowth() > 0) {
                    e.addProperty("alarm_growth", gauge.minGrowth());
                    e.addProperty("alarm_growth_pct", gauge.minGrowthPct());
                }
                e.addProperty("thread", gauge.renderThread() ? "render" : "watcher");
                e.addProperty("what", gauge.what());
                gauges.add(gauge.name(), e);
            }
            o.add("gauges", gauges);
        }
        o.addProperty("scope", "Once a second; per gauge the minute's minimum (floor), maximum and last value. Growth alarm: the "
            + "floors of the last window_minutes minutes never fell, rose in at least max(3, window/3) of them and grew by "
            + "alarm_growth and alarm_growth_pct; bound alarm: a value over its bound. now = the last sample, per_min = the "
            + "least-squares slope of the kept floors. Session reports: Memory growth (D24).");
        return o;
    }

    /** One line for /anneal verify and the guided test. */
    public static String summary() {
        synchronized (LOCK) {
            var tr = tracker;
            String worst = "";
            double worstRatio = 0;
            if (tr != null) for (int g = 0; g < GAUGES.length; g++) {
                long f0 = tr.firstFloor[g], f1 = tr.floor(g, tr.minutes - 1);
                if (f0 == MISSING || f1 == MISSING || f0 <= 0 || GAUGES[g].minGrowth() <= 0) continue;
                double ratio = (double) (f1 - f0) / f0;
                if (ratio > worstRatio && ratio >= 0.01) {
                    worstRatio = ratio;
                    worst = String.format(Locale.ROOT, "; most growth: %s %s -> %s", GAUGES[g].name(), amount(f0, GAUGES[g].unit()),
                        amount(f1, GAUGES[g].unit()));
                }
            }
            return String.format(Locale.ROOT, "leak_watch %s (window %d min): %d gauges, %d samples, %d minutes, %d alarms%s%s",
                enabled ? "on" : "off", window, GAUGES.length, samples, tr == null ? 0 : tr.minutes, alarmsTotal, worst,
                disabledReason.isEmpty() ? "" : " (" + disabledReason + ")");
        }
    }
}
