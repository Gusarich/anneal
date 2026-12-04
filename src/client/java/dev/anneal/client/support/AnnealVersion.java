package dev.anneal.client.support;

import net.fabricmc.loader.api.FabricLoader;

/**
 * Anneal's version: {@code 0.1.0+mc26.3} stable, {@code 0.1.0-preview.1+mc26.3} preview,
 * {@code 0.1.0-ci.57+mc26.3.1a2b3c4} CI and {@code 0.1.0-local+mc26.3.1a2b3c4} local builds. The part after "+" is
 * build metadata: the Minecraft version and, for CI and local builds, the commit.
 */
public final class AnnealVersion {
    private AnnealVersion() {}

    /** The whole version from fabric.mod.json. */
    public static String full() {
        return FabricLoader.getInstance().getModContainer("anneal")
            .map(m -> m.getMetadata().getVersion().getFriendlyString()).orElse("unknown");
    }

    /** Without the build metadata: "0.1.0", "0.1.0-preview.1", "0.1.0-ci.57". */
    public static String display() {
        String v = full();
        int plus = v.indexOf('+');
        return plus < 0 ? v : v.substring(0, plus);
    }

    /** A stable release has no pre-release part (such as -preview.1 or -ci.57). */
    public static boolean release() {
        return !display().contains("-");
    }

    /** A CI or local build: made for testing Anneal itself, not for players (previews are for players). */
    public static boolean development() {
        String v = display();
        return v.contains("-ci.") || v.endsWith("-local") || v.equals("unknown");
    }
}
