package dev.anneal.client;

import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;

/** Development-only worker-count control, applied before Minecraft classes load. */
public final class AnnealPreLaunch implements PreLaunchEntrypoint {
    @Override
    public void onPreLaunch() {
        String threads = dev.anneal.BuildProfile.DEVELOPMENT ? System.getProperty("anneal.bg_threads") : null;
        if (threads == null || System.getProperty("max.bg.threads") != null) return;
        try {
            int n = Integer.parseInt(threads.trim());
            if (n >= 1 && n <= 255) System.setProperty("max.bg.threads", Integer.toString(n));
        } catch (NumberFormatException ignored) {
            // A malformed value leaves vanilla's sizing.
        }
    }
}
