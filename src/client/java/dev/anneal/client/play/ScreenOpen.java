package dev.anneal.client.play;

/**
 * Avoids redundant narration and window-title work when a screen opens.
 *
 * <p>Fixes ({@code screen_open_fixes}, on by default, no visible change):
 * <ul>
 *   <li>Narration: vanilla builds the full narration text of every new screen whenever the text-to-speech library is
 *   loaded (always on macOS), even with the narrator option OFF, and then discards it. With the option OFF it is
 *   skipped.</li>
 *   <li>Window title: vanilla re-sets the SDL window title on every screen change. An unchanged title is skipped.</li>
 * </ul>
 */
public final class ScreenOpen {
    private ScreenOpen() {}

    private static volatile boolean fixes = true;
    public static boolean fixes() { return !dev.anneal.BuildProfile.DEVELOPMENT || fixes; }
    public static void setFixes(boolean on) { if (dev.anneal.BuildProfile.DEVELOPMENT) fixes = on; }

    private static long titlesSkipped, narrationsSkipped;

    public static void titleSkipped() { titlesSkipped++; }
    public static void narrationSkipped() { narrationsSkipped++; }
    public static long titlesSkipped() { return titlesSkipped; }
    public static long narrationsSkipped() { return narrationsSkipped; }
}
