package dev.anneal.client.support;

import dev.anneal.client.config.AnnealSettings;
import java.nio.file.Files;
import net.fabricmc.loader.api.FabricLoader;

/** Developer tooling exists only in CI and local builds. */
public final class DevTools {
    private DevTools() {}

    /** On regardless of the setting: a CI or local build, the system property, or a prepared or running guided test. */
    public static boolean forced() {
        return dev.anneal.BuildProfile.DEVELOPMENT && (AnnealVersion.development() || Boolean.getBoolean("anneal.devCommands")
            || Files.exists(FabricLoader.getInstance().getGameDir().resolve("anneal-test-once.json"))
            || (AnnealMode.active() && dev.anneal.client.play.TestState.planArmedOrRunning()));
    }

    public static boolean commands() {
        return dev.anneal.BuildProfile.DEVELOPMENT && (forced() || AnnealSettings.get().devCommands);
    }
}
