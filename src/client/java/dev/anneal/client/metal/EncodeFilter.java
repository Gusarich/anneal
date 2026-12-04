package dev.anneal.client.metal;

import com.google.gson.JsonObject;

/**
 * Omits native state operations that repeat the open encoder's current state.
 * FilteringSink sits below PassRecorder; the frontend hook also skips uniform
 * reapplication when the same pipeline is set again. Pass changes and external
 * encoders invalidate the cached state.
 */
public final class EncodeFilter {
    private EncodeFilter() {}

    static volatile boolean enabled = true;
    static final long[] seen = new long[32], skipped = new long[32];
    static long resetsBegin, resetsEnd, resetsClear, resetsExternal, frontEndSkips;

    public static void configure(JsonObject json) {
        if (dev.anneal.BuildProfile.DEVELOPMENT) enabled = MetalBackend.flag(json, "encode_filter", true);
    }

    public static boolean enabled() { return !dev.anneal.BuildProfile.DEVELOPMENT || enabled; }
    public static void setEnabled(boolean on) { if (dev.anneal.BuildProfile.DEVELOPMENT) enabled = on; }

    /** Whether the shared backend and front-end state filters may skip repeats. */
    static boolean allowed() {
        return enabled();
    }

    /** The front-end re-apply skip: the same pipeline set again on Anneal's backend, with the filter allowed. */
    public static boolean skipReapply(Object backend, Object previous, Object next) {
        boolean skip = reapplySkippable(backend instanceof MetalPass, previous, next, allowed());
        if (skip) frontEndSkips++;
        return skip;
    }

    /** Pure: the decision {@link #skipReapply} takes. */
    static boolean reapplySkippable(boolean metalBackend, Object previous, Object next, boolean allowed) {
        return allowed && metalBackend && previous != null && previous == next;
    }

    public static JsonObject diagnostics() {
        var o = new JsonObject();
        o.addProperty("enabled", enabled());
        long s = 0, k = 0;
        for (int i = 0; i < 32; i++) { s += seen[i]; k += skipped[i]; }
        o.addProperty("state_ops", s);
        o.addProperty("skipped", k);
        for (int op : new int[]{15, 16, 17, 18, 19, 22, 29}) if (seen[op] > 0) o.addProperty("skipped_op" + op, (double) skipped[op] / seen[op]);
        o.addProperty("resets_begin", resetsBegin); o.addProperty("resets_end", resetsEnd);
        o.addProperty("resets_clear", resetsClear); o.addProperty("resets_external", resetsExternal);
        o.addProperty("front_end_skips", frontEndSkips);
        return o;
    }

    public static String summary() {
        long s = 0, k = 0;
        for (int i = 0; i < 32; i++) { s += seen[i]; k += skipped[i]; }
        return "encode_filter skipped " + k + " of " + s + " state ops";
    }
}
