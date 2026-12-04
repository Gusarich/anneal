package dev.anneal.client.metal;

import com.google.gson.JsonObject;
import java.util.Locale;

/**
 * Runtime on/off switch for GPU-encoded terrain commands ({@code /anneal icb}, guided-test key {@code icb}).
 * The inactive path prepares no groups, so native indexed-indirect draws use the same per-draw loop and bindings.
 * Both paths read occlusion's indirect commands on the GPU. Render thread.
 */
public final class IcbMode {
    public enum Mode {
        ON, OFF;

        public String id() { return name().toLowerCase(Locale.ROOT); }

        /** On or off (also true/false); null otherwise. */
        public static Mode parse(String name) {
            return switch (name.toLowerCase(Locale.ROOT)) {
                case "on", "true" -> ON;
                case "off", "false" -> OFF;
                default -> null;
            };
        }
    }

    private static volatile Mode mode = Mode.ON;
    private static volatile boolean active = true;
    private IcbMode() {}

    private static final String[] RING_STATS = {"depth", "applied_depth", "sets", "sets_in_use", "max_sets_in_use", "fresh_sets",
            "resets_in_use", "frames", "retained_bytes", "execute_mismatches", "released_sets"};

    /** The native fixed-depth ring counters; empty off the Metal backend. Render thread. */
    public static JsonObject ringStats() {
        var out = new JsonObject();
        if (!MetalMetrics.available) return out;
        try (var stack = org.lwjgl.system.MemoryStack.stackPush()) {
            var v = stack.mallocLong(RING_STATS.length);
            long n = MetalNative.call(MetalNative.GPU_ICB_RING, org.lwjgl.system.MemoryUtil.memAddress(v), RING_STATS.length);
            for (int i = 0; i < n; i++) out.addProperty(RING_STATS[i], v.get(i));
        }
        return out;
    }

    /** The ring's actual ownership and allocation counters. */
    public static String ringSummary() {
        var s = ringStats();
        if (!s.has("sets")) return "GPU ICB ring depth 3";
        return String.format(Locale.ROOT, "GPU ICB ring %d: %d sets (%d fresh added, %d released), at most %d in use, %,d of %,d frames reset a set in use, %,d command-buffer mismatches",
                s.get("applied_depth").getAsLong(), s.get("sets").getAsLong(), s.get("fresh_sets").getAsLong(), counter(s, "released_sets"),
                s.get("max_sets_in_use").getAsLong(), s.get("resets_in_use").getAsLong(), s.get("frames").getAsLong(),
                counter(s, "execute_mismatches"));
    }

    private static long counter(JsonObject stats, String key) { return stats.has(key) ? stats.get(key).getAsLong() : 0; }

    public static Mode mode() { return mode; }
    public static boolean active() { return active; }

    /** Runtime switch, between frames. Callers record the setting. */
    public static void setMode(Mode next) {
        if (next == null) throw new IllegalArgumentException("icb must be on or off");
        mode = next;
        active = next == Mode.ON;
    }

    public static JsonObject diagnostics() {
        var out = new JsonObject();
        out.addProperty("mode", mode.id());
        out.addProperty("active", active);
        out.addProperty("gpu_indexed_icb_path", MetalMetrics.gpuIndexedIcbPath());
        out.add("ring", ringStats());
        return out;
    }

    /** One line for chat. */
    public static String status() {
        String path = MetalMetrics.gpuIndexedIcbPath() ? "" : " (no effect: gpu_indexed_icb was not chosen at launch)";
        String now = active ? "GPU-encoded ICBs (" + ringSummary() + ")" : "the per-draw loop";
        return "icb " + mode.id() + ": terrain draws through " + now + path;
    }
}
