package dev.anneal.client.metal;

import dev.anneal.client.config.AnnealSettings;
import dev.anneal.client.support.Notices;
import dev.anneal.client.support.Texts;
import net.minecraft.client.Minecraft;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

/** Warns once about external-display VSync without changing the player's Minecraft settings. */
public final class VsyncPolicy {
    private VsyncPolicy() {}

    /** Keep the presenter aligned with the mode the layer actually accepted. */
    static void configured(boolean requested, boolean off) {
        MetalPresent.vsyncOff(off);
        if (!requested && !off) {
            Notices.warn("vsync-unavailable",
                Texts.get("anneal.vsync.unavailable.title"),
                Texts.get("anneal.vsync.unavailable.body"));
        } else {
            Notices.dismiss("vsync-unavailable");
        }
    }

    /** The warning also covers moving an unsynchronized window onto an external display. */
    public static void tick(Minecraft mc) {
        if (!MetalMetrics.available || !MetalPresent.vsyncOff()) return;
        var settings = AnnealSettings.get();
        if (settings.vsyncOffWarningShown) return;
        try (var stack = MemoryStack.stackPush()) {
            var display = stack.callocLong(3);
            MetalNative.call(MetalNative.VSYNC_DISPLAY, MemoryUtil.memAddress(display), 3, 0, 0, 0, 0);
            if (display.get(1) == 0 || display.get(0) != 0) return;
        }
        Notices.warn("vsync-external",
            Texts.get("anneal.vsync.warning.title"),
            Texts.get("anneal.vsync.warning.body"));
        settings.vsyncOffWarningShown = true;
        settings.save();
    }
}
