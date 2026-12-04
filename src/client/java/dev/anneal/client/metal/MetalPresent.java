package dev.anneal.client.metal;

import dev.anneal.client.play.PlayRecorder;
import java.util.Locale;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

/** Late presentation, with early acquisition for VSync off and the internal uncapped preview. */
public final class MetalPresent {
    public static final int EARLY = 0, LATE = 1;
    private static int mode = LATE;
    private static volatile int pending = -1;
    private static boolean uncapped;
    private static volatile int pendingUncapped = -1;
    private static int modeBeforeUncapped = -1;
    private static boolean vsyncOff;
    private static int modeBeforeVsyncOff = -1;

    private MetalPresent() {}

    public static String name(int m) {
        return m == EARLY ? "early" : m == LATE ? "late" : "unknown";
    }

    /** Native late acquisition and pre-drawable submission are already configured. */
    static void startup() {
        mode = LATE;
        pending = -1;
    }

    public static int mode() { return mode; }

    public static boolean late() { return mode == LATE; }

    public static boolean active() { return MetalMetrics.available; }

    /** Render uncapped while the display shows synchronized frames, using native op 91. */
    public static void requestUncapped(boolean on) {
        if (on && vsyncOff) {
            dev.anneal.client.AnnealClient.LOGGER.info("Anneal: uncapped preview is not needed while VSync is off; ignored");
            return;
        }
        pendingUncapped = on ? 1 : 0;
        if (on && mode != EARLY) {
            if (modeBeforeUncapped < 0) modeBeforeUncapped = mode;
            pending = EARLY;
        } else if (!on && modeBeforeUncapped >= 0) {
            pending = modeBeforeUncapped;
            modeBeforeUncapped = -1;
        }
    }

    public static boolean uncapped() { return uncapped; }

    /** VSync off uses early acquisition and ends uncapped preview. Render thread. */
    static void vsyncOff(boolean off) {
        if (off == vsyncOff) return;
        vsyncOff = off;
        if(dev.anneal.BuildProfile.DEVELOPMENT)PlayRecorder.setting("vsync", off ? "off" : "on");
        if (off) {
            int wanted = modeBeforeUncapped >= 0 ? modeBeforeUncapped : pending >= 0 ? pending : mode;
            modeBeforeUncapped = -1;
            if (uncapped || pendingUncapped == 1) pendingUncapped = 0;
            if (wanted != EARLY) modeBeforeVsyncOff = wanted;
            pending = mode == EARLY ? -1 : EARLY;
        } else if (modeBeforeVsyncOff >= 0) {
            pending = modeBeforeVsyncOff;
            modeBeforeVsyncOff = -1;
        }
    }

    public static boolean vsyncOff() { return vsyncOff; }

    /** Render thread, at the start of renderFrame. */
    public static void applyPending() {
        applyMode();
        int u = pendingUncapped;
        if (u >= 0 && MetalMetrics.available && mode == EARLY) {
            pendingUncapped = -1;
            if ((u == 1) != uncapped) {
                MetalNative.call(91, u);
                uncapped = u == 1;
                if(dev.anneal.BuildProfile.DEVELOPMENT)PlayRecorder.setting("uncapped", uncapped ? "on" : "off");
            }
        }
    }

    private static void applyMode() {
        int p = pending;
        if (p < 0) return;
        pending = -1;
        if (!MetalMetrics.available || p == mode) return;
        if (uncapped && p != EARLY) {
            MetalNative.call(91, 0);
            uncapped = false;
            if(dev.anneal.BuildProfile.DEVELOPMENT)PlayRecorder.setting("uncapped", "off");
        }
        boolean wasLate = mode == LATE, nowLate = p == LATE;
        // Early acquisition drains the extra queued frame left by late acquisition.
        if (wasLate != nowLate) MetalNative.call(44, nowLate ? 1 : 0, nowLate ? 1 : 0, nowLate ? 0 : 1, 0, 0, 0);
        mode = p;
        if(dev.anneal.BuildProfile.DEVELOPMENT)PlayRecorder.setting("present", name(p));
    }

    /** No display pacing is used. */
    public static long plannedDisplayNs() { return 0; }

    public static long periodNs() { return 0; }

    /** Uncapped preview counters for /anneal uncapped. */
    public static String uncappedStatus() {
        if (!MetalMetrics.available) return "The Anneal Metal backend is not active.";
        try (var stack = MemoryStack.stackPush()) {
            var values = stack.mallocLong(6);
            MetalNative.call(92, MemoryUtil.memAddress(values));
            return String.format(Locale.ROOT, "Anneal uncapped preview %s: %d frames rendered, %d shown on the display (VSync), %d not shown. "
                    + "The FPS overlay shows the render rate. /anneal uncapped <on|off>", values.get(0) != 0 ? "on" : "off", values.get(1), values.get(2), values.get(3));
        }
    }
}
