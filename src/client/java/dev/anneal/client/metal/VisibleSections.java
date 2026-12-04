package dev.anneal.client.metal;

import com.google.gson.JsonObject;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.List;
import java.util.function.Supplier;

/**
 * A dense index of the visible sections and a per-section "has block entities" flag.
 *
 * <p>{@code be_filter} (on): block-entity extraction visits only visible sections whose flag is non-zero instead of
 * chasing section, reference, mesh and list for every visible section. The development
 * {@code dense_walk} comparison uses the same index for the original flat-record terrain path.
 * Player block-entity filtering keeps its failure latch; there is no player switch.
 *
 * <p>Flag protocol (any thread; one section's mesh can be swapped by a worker and the render thread at once):
 * {@code flags[i]} bit 0 = the current mesh has renderable block entities, bits 1-31 = swaps in progress x2. A swap
 * adds 2 before it starts; when it returns it stores bit 0 from the mesh it then reads, re-reading until the mesh is
 * unchanged across the store, then subtracts 2. A reader that sees 0 sees no swap in progress and a bit stored after the
 * last swap's re-check, so vanilla reading the mesh then would find no block entities. Each section keeps a reference
 * to its view area's array, so a late writer on a discarded section never touches a new array.
 */
public final class VisibleSections {
    private VisibleSections() {}

    private static final VarHandle INTS = MethodHandles.arrayElementVarHandle(int[].class);

    static volatile boolean beFilter = true, denseWalk = dev.anneal.BuildProfile.DEVELOPMENT;
    private static volatile boolean beRequested = true, denseRequested = dev.anneal.BuildProfile.DEVELOPMENT;
    private static volatile String beFailure = "", denseFailure = "", beDisabledReason = "", denseDisabledReason = "", beNoticeFailure = "", denseNoticeFailure = "";
    private static long beNoticeEpoch, denseNoticeEpoch;
    private static volatile int[] flags = new int[0];

    /** The dense copy of the visible list (render thread). */
    public static final class Dense {
        int[] index = new int[0];
        Object[] sections = new Object[0];
        int count;
    }
    private static final Dense DENSE = new Dense();
    private static boolean stale = true;
    private static final ObjectArrayList<Object> beOut = new ObjectArrayList<>();
    private static int checkCursor;

    // Counters.
    private static long rebuilds, listChanges, beFrames, beSections, beChecks, races, violations, denseFrames;

    /** Implemented by RenderSection (VisibleSectionFlagsMixin). */
    public interface Flagged {
        int[] anneal$flags();
        void anneal$setFlags(int[] flags);
    }

    public static void configure(JsonObject json) {
        if (!dev.anneal.BuildProfile.DEVELOPMENT) return;
        setBeFilter(MetalBackend.flag(json, "be_filter", true));
        setDenseWalk(MetalBackend.flag(json, "dense_walk", true));
    }
    public static boolean beFilter() { return beFilter; }
    public static synchronized void setBeFilter(boolean on) {
        if (!dev.anneal.BuildProfile.DEVELOPMENT) return;
        if (on) {
            beNoticeEpoch++;
            beDisabledReason = "";beNoticeFailure = "";
            dev.anneal.client.support.Notices.dismiss("be-filter");
        }
        beRequested = on;beFilter = on;
    }
    public static boolean denseWalk() { return denseWalk; }
    public static synchronized void setDenseWalk(boolean on) {
        if (!dev.anneal.BuildProfile.DEVELOPMENT) return;
        if (on) {
            denseNoticeEpoch++;
            denseDisabledReason = "";denseNoticeFailure = "";
            dev.anneal.client.support.Notices.dismiss("dense-walk");
        }
        denseRequested = on;denseWalk = on;
    }

    /** A new view area (render thread): a fresh flag array for its sections. */
    public static int[] newArea(int sections) {
        int[] f = new int[Math.max(0, sections)];
        flags = f;
        stale = true;
        return f;
    }

    /** Any thread, HEAD of a mesh swap (setSectionMesh, reset). */
    public static void swapBegin(int[] f, int i) {
        if (f != null && i >= 0 && i < f.length) INTS.getAndAdd(f, i, 2);
    }

    /** Any thread, RETURN of a mesh swap: bit 0 from the mesh now installed (re-checked), then the swap is done. */
    public static void swapEnd(int[] f, int i, Supplier<Object> currentMesh, java.util.function.Predicate<Object> hasBlockEntities) {
        if (f == null || i < 0 || i >= f.length) return;
        Object m;
        do {
            m = currentMesh.get();
            int be = hasBlockEntities.test(m) ? 1 : 0;
            int v;
            do { v = (int) INTS.getVolatile(f, i); } while (!INTS.compareAndSet(f, i, v, (v & ~1) | be));
        } while (currentMesh.get() != m);
        INTS.getAndAdd(f, i, -2);
    }

    /** The visible list changed (frustum applied, list cleared). Render thread. */
    public static void listChanged() { stale = true; listChanges++; }


    /** Pure flag read for a section index: non-zero means "include" (out of range reads include). */
    static boolean include(int[] f, int idx) { return idx < 0 || idx >= f.length || (int) INTS.getVolatile(f, idx) != 0; }

    @SuppressWarnings("unchecked")
    private static Dense denseOf(List<?> visible, java.util.function.ToIntFunction<Object> indexOf) {
        int n = visible.size();
        if (stale || DENSE.count != n) {
            if (DENSE.index.length < n) { DENSE.index = new int[Math.max(n, DENSE.index.length * 2)]; DENSE.sections = new Object[DENSE.index.length]; }
            for (int k = 0; k < n; k++) { Object s = visible.get(k); DENSE.sections[k] = s; DENSE.index[k] = indexOf.applyAsInt(s); }
            for (int k = n; k < DENSE.count; k++) DENSE.sections[k] = null;
            DENSE.count = n; stale = false; rebuilds++;
        }
        return DENSE;
    }

    /** The dense copy for the terrain walk, or null when dense_walk is off. */
    public static Dense dense(List<?> visible, java.util.function.ToIntFunction<Object> indexOf) {
        if (!denseWalk) return null;
        denseFrames++;
        return denseOf(visible, indexOf);
    }

    public static int index(Dense d, int k) { return d.index[k]; }
    public static Object section(Dense d, int k) { return d.sections[k]; }
    public static int count(Dense d) { return d.count; }

    /** Turns the dense walk off after a mismatch with the list (verification slice). */
    public static synchronized void denseMismatch(String what) {
        if (!denseWalk) return;
        if (denseFailure.isEmpty()) denseFailure = what;
        denseDisabledReason = what;
        denseWalk = false;
        long receipt = denseNoticeEpoch;
        try { dev.anneal.client.support.Notices.warn("dense-walk", "Dense terrain walk is off for this session",
                "The visible-section list is in use. " + what); }
        catch (RuntimeException | LinkageError reporting) { if (receipt == denseNoticeEpoch && !denseWalk) denseNoticeFailure = reporting.toString(); }
        try { dev.anneal.client.AnnealClient.LOGGER.error("Anneal dense_walk: the dense copy differed from the visible list ({}); off for this session", what); }
        catch (RuntimeException | LinkageError ignored) {}
    }

    /**
     * extractVisibleBlockEntities' list: the visible sections whose flag is non-zero, in visible order. With a rotating
     * self-check over excluded sections; any doubt returns the full list for this frame.
     */
    @SuppressWarnings("unchecked")
    public static <T> ObjectArrayList<T> blockEntitySections(ObjectArrayList<T> visible, java.util.function.ToIntFunction<Object> indexOf,
                                                  java.util.function.Predicate<Object> hasBlockEntities) {
        if (!beFilter) return visible;
        var d = denseOf(visible, indexOf);
        int[] f = flags;
        beOut.clear();
        int n = d.count;
        for (int k = 0; k < n; k++) if (include(f, d.index[k])) beOut.add(d.sections[k]);
        beFrames++; beSections += beOut.size();
        // Self-check: a rotating 1/64 slice (at least 8) of the excluded positions must really have no block entities.
        if (n > 0) {
            int slice = Math.min(n, Math.max(8, n / 64));
            int from = Math.floorMod(checkCursor, n);
            checkCursor = from + slice;
            for (int j = 0; j < slice; j++) {
                int k = (from + j) % n;
                if (include(f, d.index[k])) continue;
                beChecks++;
                if (!hasBlockEntities.test(d.sections[k])) continue;
                if (include(f, d.index[k])) { races++; return visible; }   // a swap completed between scan and check
                violations++;
                failBeFilter();
                return visible;
            }
        }
        return (ObjectArrayList<T>) (ObjectArrayList<?>) beOut;
    }

    private static synchronized void failBeFilter() {
        if (!beFilter) return;
        beDisabledReason = "A visible section with block entities had a zero flag.";
        if (beFailure.isEmpty()) beFailure = beDisabledReason;
        beFilter = false;
        long receipt = beNoticeEpoch;
        try { dev.anneal.client.support.Notices.warn("be-filter", "Block entity filter is off for this session",
                "All visible sections will be checked for block entities. " + beDisabledReason); }
        catch (RuntimeException | LinkageError reporting) { if (receipt == beNoticeEpoch && !beFilter) beNoticeFailure = reporting.toString(); }
        try { dev.anneal.client.AnnealClient.LOGGER.error("Anneal be_filter: a visible section with block entities had a zero flag; off for this session"); }
        catch (RuntimeException | LinkageError ignored) {}
    }

    public static JsonObject diagnostics() {
        var o = new JsonObject();
        o.addProperty("be_filter", beFilter);
        o.addProperty("dense_walk", denseWalk);
        var failures = new JsonObject();
        var be = new JsonObject();be.addProperty("requested", beRequested);be.addProperty("active", beFilter);
        be.addProperty("first_failure", beFailure);be.addProperty("disabled_reason", beRequested && !beFilter ? beDisabledReason : "");
        be.addProperty("notice_failure", beNoticeFailure);failures.add("be_filter", be);
        var dense = new JsonObject();dense.addProperty("requested", denseRequested);dense.addProperty("active", denseWalk);
        dense.addProperty("first_failure", denseFailure);dense.addProperty("disabled_reason", denseRequested && !denseWalk ? denseDisabledReason : "");
        dense.addProperty("notice_failure", denseNoticeFailure);failures.add("dense_walk", dense);
        o.add("failures", failures);
        o.addProperty("rebuilds", rebuilds);
        o.addProperty("list_changes", listChanges);
        o.addProperty("dense_frames", denseFrames);
        o.addProperty("be_frames", beFrames);
        o.addProperty("be_sections_per_frame", beFrames == 0 ? 0 : (double) beSections / beFrames);
        o.addProperty("be_checks", beChecks);
        o.addProperty("races", races);
        o.addProperty("violations", violations);
        return o;
    }

    public static String summary() {
        return "dense rebuilds " + rebuilds + ", block-entity sections/frame " + (beFrames == 0 ? 0 : beSections / beFrames)
            + ", checks " + beChecks + ", races " + races + ", violations " + violations;
    }

}
