package dev.anneal.client.development;

/** Development recorder timing for screen transitions. */
public final class ScreenOpenTiming {
    private ScreenOpenTiming() {}

    public static final int RELEASE_MOUSE = 0, ADDED = 1, INIT = 2, NARRATION = 3, RESYNC = 4, TITLE = 5, REMOVED = 6, PARTS = 7;
    static final String[] NAMES = {"release_mouse_us", "added_us", "init_us", "narration_us", "resync_us", "title_us", "removed_us"};

    private static final long[] parts = new long[PARTS];
    private static int depth;
    private static long start;

    /** Render thread only (vanilla's setScreen contract). Nested setScreen calls are timed as part of the outer one. */
    public static void begin() {
        if (depth++ == 0) {
            java.util.Arrays.fill(parts, 0);
            start = System.nanoTime();
        }
    }

    public static void end(Object screen) {
        if (--depth != 0) return;
        if (depth < 0) { depth = 0; return; }
        long total = System.nanoTime() - start;
        dev.anneal.client.play.PlayRecorder.screenOpen(screen == null ? "none" : screen.getClass().getSimpleName(), total, parts, NAMES);
    }

    public static boolean timing() { return depth > 0; }

    public static void add(int part, long nanos) { if (depth > 0) parts[part] += nanos; }

}
