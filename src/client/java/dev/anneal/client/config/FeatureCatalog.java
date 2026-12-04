package dev.anneal.client.config;

import dev.anneal.client.support.ModCompat;
import dev.anneal.client.support.Notices;
import dev.anneal.client.support.Platform;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Feature metadata used by capability restrictions, developer switches and diagnostics.
 * Human titles use {@code anneal.feature.<id>}; these entries are not player settings.
 */
public final class FeatureCatalog {
    public enum Group { RENDERING, GAME, VISUAL, EXPERIMENTAL, SYSTEM }

    /** How a feature is written into the launch options: a boolean option, or one of the special encodings. */
    public enum Encoding { BOOLEAN, OCCLUSION }

    /**
     * @param id       diagnostic id and translation key suffix
     * @param option   key in the launch options (MetalOptionKeys)
     * @param toggle   name of the runtime switch (LiveSwitches' /anneal set registry), or null when it needs a restart
     * @param needs    why this Mac cannot run it (null when it can)
     */
    public record Feature(String id, Group group, boolean exact, boolean defaultOn, String option, String toggle, Encoding encoding,
                          Function<Platform.Info, String> needs) {
        public boolean runtime() { return toggle != null; }
    }

    private static final Map<String, Feature> FEATURES = new LinkedHashMap<>();

    private static void add(String id, Group group, boolean exact, boolean on, String option, String toggle) {
        FEATURES.put(id, new Feature(id, group, exact, on, option, toggle, Encoding.BOOLEAN, i -> null));
    }

    private static void add(String id, Group group, boolean exact, boolean on, String option, String toggle, Encoding enc,
                            Function<Platform.Info, String> needs) {
        FEATURES.put(id, new Feature(id, group, exact, on, option, toggle, enc, needs));
    }

    static {
        // The preview engine replaces these paths. Development builds retain
        // their defaults for isolated comparisons of the original renderer.
        boolean legacyTerrain = dev.anneal.BuildProfile.DEVELOPMENT;
        add("fast_terrain", Group.RENDERING, true, legacyTerrain, "fast_terrain", null);
        add("gpu_indexed_icb", Group.RENDERING, true, legacyTerrain, "gpu_indexed_icb", null);
        add("face_skip", Group.RENDERING, true, legacyTerrain, "face_skip", null);
        add("occlusion", Group.RENDERING, true, legacyTerrain, "occlusion", null, Encoding.OCCLUSION, i -> null);
        add("elide_empty_passes", Group.RENDERING, true, true, "elide_empty_passes", "elide_empty_passes");

        // Game and CPU: exact, on.
        add("particle_fast", Group.GAME, true, true, "particle_fast", "particle_fast");
        add("sign_lines", Group.GAME, true, true, "sign_lines", "sign_lines");
        add("outline_memo", Group.GAME, true, true, "outline_memo", "outline_memo");
        add("visgraph_fast", Group.GAME, true, true, "visgraph_fast", "visgraph_fast");
        add("light_thread", Group.GAME, true, true, "light_thread", null);
        add("light_sources_thread", Group.GAME, true, true, "light_sources_thread", "light_sources_thread");

    }

    /** Launch options every Anneal launch starts from (the configuration the renderer was measured with). */
    static final Map<String, Object> CORE = Map.of("transient_pool", true);

    private FeatureCatalog() {}

    public static List<Feature> all() { return List.copyOf(FEATURES.values()); }

    public static Feature get(String id) { return FEATURES.get(id); }

    /** The feature's human title for notices and reports, also before the game's language loads. */
    public static String title(Feature f) { return dev.anneal.client.support.Texts.get("anneal.feature." + f.id()); }

    /** Why the feature cannot run here (this Mac, another mod, a feature it needs), or null. */
    public static String unavailable(Feature f) {
        String hw = f.needs().apply(Platform.info());
        if (hw != null) return hw;
        var off = ModCompat.featuresOff().get(f.option());
        if (off == null) off = ModCompat.featuresOff().get(f.id());
        if (off != null) return "Off because " + off.name() + " is installed: " + off.rule().reason();
        if (f.id().equals("face_skip") && !enabled(get("fast_terrain"))) return "Needs Fast Terrain.";
        if (f.id().equals("gpu_indexed_icb") && !enabled(get("fast_terrain"))) return "Needs Fast Terrain.";
        return null;
    }

    /** The catalog default, restricted by this Mac and installed mods. */
    public static boolean enabled(Feature f) {
        if (!f.defaultOn()) return false;
        String hw = f.needs().apply(Platform.info());
        if (hw != null) return false;
        var off = ModCompat.featuresOff().get(f.option());
        return off == null && ModCompat.featuresOff().get(f.id()) == null;
    }

    /** Checks a requested enable before it changes state or clears a previous failure. */
    public static boolean allowEnable(String id) {
        if (unavailable(get(id)) == null) return true;
        reportUnavailable();
        return false;
    }

    /** Reports restrictions on enabled defaults once per launch. */
    public static void reportUnavailable() {
        var lines = new ArrayList<String>();
        for (Feature f : FEATURES.values()) {
            String why = unavailable(f);
            if (f.defaultOn() && why != null) lines.add(title(f) + ": " + why);
        }
        if (!lines.isEmpty())
            Notices.warn("features-unavailable", lines.size() + (lines.size() == 1 ? " Anneal feature is" : " Anneal features are") + " off on this setup",
                String.join("\n", lines));
    }
}
