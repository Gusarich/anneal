package dev.anneal.client.ui;

import dev.anneal.client.config.AnnealSettings;
import dev.anneal.client.config.RecordingPolicy;
import dev.anneal.client.support.Notices;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;

/**
 * What needs a restart, computed rather than remembered: a setting is pending when its saved value differs from the
 * value the game started with. Switching a setting back clears it. Recording uses the effective launch policy,
 * including developer tooling and scripted-session exclusions. Actions on files are listed in ACTIONS.
 */
public final class Restart {
    static final Set<String> ACTIONS = new LinkedHashSet<>();
    private static RecordingPolicy recordingPolicy;
    private static boolean recordingAtLaunch;
    /** What the last restart notice listed: closing the settings again with the same list shows no new toast. */
    private static List<String> notified = List.of();

    private Restart() {}

    /** The same policy and enabled decision passed to the recorder at startup. */
    public static void recordingConfigured(RecordingPolicy policy, boolean enabled) {
        recordingPolicy = policy;
        recordingAtLaunch = enabled;
    }

    public static List<String> pending() {
        var now = AnnealSettings.get();
        var then = AnnealSettings.launch();
        var out = new ArrayList<>(ACTIONS);
        if (!now.renderer.equals(then.renderer)) out.add("Renderer");
        if (recordingPolicy != null && recordingPolicy.enabled(now.devCommands, now.recordSessions) != recordingAtLaunch)
            out.add("Record Sessions");
        return out;
    }

    /** "Restart Minecraft to apply 1 change" / "... 3 changes", or null when nothing is pending. */
    static Component line() {
        int n = pending().size();
        if (n == 0) return null;
        return (n == 1 ? Component.translatable("anneal.settings.restart.one") : Component.translatable("anneal.settings.restart", n))
            .withStyle(ChatFormatting.GOLD);
    }

    /** One notice, kept up to date: listed while something waits for a restart, gone when nothing does. */
    static void notice() {
        var p = pending();
        if (p.equals(notified)) return;
        notified = p;
        Notices.dismiss("restart");
        if (!p.isEmpty()) Notices.info("restart", "Restart Minecraft to apply Anneal changes", String.join(", ", p) + ".");
    }
}
