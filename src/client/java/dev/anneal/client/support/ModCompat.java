package dev.anneal.client.support;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;

/**
 * Renderer conflicts disable Anneal for the launch. Targeted overlaps disable
 * only the affected feature. Test evidence is bounded by each row's reason;
 * unknown mods remain visible in the compatibility report.
 */
public final class ModCompat {
    public enum Kind { CONFLICT, ADJUSTED, TESTED, UNTESTED }

    /** One table row: the outcome, a short reason and, for ADJUSTED, the Anneal option keys turned off. */
    public record Rule(Kind kind, String reason, List<String> featuresOff) {}

    /** One installed mod with its rule (null rule: not in the table). */
    public record Found(String id, String name, String version, Rule rule) {}

    private static final Map<String, Rule> RULES = new LinkedHashMap<>();

    private static void conflict(String reason, String... ids) {
        for (String id : ids) RULES.put(id, new Rule(Kind.CONFLICT, reason, List.of()));
    }

    private static void adjusted(String reason, List<String> off, String... ids) {
        for (String id : ids) RULES.put(id, new Rule(Kind.ADJUSTED, reason, off));
    }

    private static void tested(String reason, String... ids) {
        for (String id : ids) RULES.put(id, new Rule(Kind.TESTED, reason, List.of()));
    }

    private static void untested(String reason, String... ids) {
        for (String id : ids) RULES.put(id, new Rule(Kind.UNTESTED, reason, List.of()));
    }

    static {
        conflict("Replaces the terrain renderer, which Anneal also replaces.", "sodium", "embeddium", "rubidium", "celeritas");
        conflict("Requires Sodium's OpenGL renderer.", "iris", "oculus");
        conflict("Requires Sodium.", "sodium-extra", "reeses-sodium-options", "indium", "chloride", "sodiumleafculling",
            "sodiumdynamiclights", "sodium-extras", "nvidium");
        conflict("Replaces the graphics backend, which Anneal also replaces.", "vulkanmod");
        conflict("Replaces the graphics backend, which Anneal also replaces.", "mcopt-metal", "metallum", "ciderlight");
        conflict("Requires OpenGL for distant terrain.", "distanthorizons");
        conflict("Requires Sodium's OpenGL renderer.", "voxy");
        conflict("Replaces the renderer, which Anneal also replaces.", "optifabric", "optifine");
        conflict("Moves rendering off the main thread, which Anneal uses for Metal presentation.", "ixeris");

        adjusted("Replaces lighting. Anneal's lighting threads are off.", List.of("light_thread", "light_sources_thread"),
            "scalablelux", "starlight", "moonrise");
        adjusted("Replaces particle processing. Anneal's particle optimizations are off.", List.of("particle_fast"),
            "asyncparticles", "particle_core", "particlecore");

        tested("Basic gameplay checks passed on Minecraft 26.3.", "lithium", "ferritecore",
            "entityculling", "immediatelyfast", "debugify", "entity-view-distance",
            "forcecloseworldloadingscreen", "ksyxis", "hugestructureblocks");
        tested("Basic singleplayer checks passed. Server features were not covered.", "krypton", "noxesium",
            "packetfixer", "servercore", "vmp", "fastipping", "serverpingerfixer");
        tested("Basic gameplay checks passed. Background frame limiting was not covered.", "dynamic_fps", "fpsreducer");
        tested("Basic gameplay checks passed. World pregeneration was not covered.", "chunky");
        tested("Basic gameplay checks passed. Redstone behavior was not covered.", "alternate-current");
        tested("Basic gameplay checks passed. Boat views were not covered.", "boatiview");
        tested("Basic gameplay checks passed. This mod can change terrain appearance.", "cullleaves", "bettergrass");
        tested("Gameplay, travel and dimension checks passed.", "modernfix", "c2me");
        tested("Settings integration and update-check preference passed.", "modmenu");
        tested("Language changes and text rendering checks passed.", "languagereload");
        tested("In-world resource reload checks passed.", "rrls", "gnetum");
        tested("Cloud rendering, Fabulous graphics and resource reload checks passed.", "betterclouds");
        tested("Gameplay, travel, dimension and resource reload checks passed.", "badoptimizations");

        untested("Changes block-model culling. Its settings can change the picture.", "moreculling", "cull-less-leaves");
        untested("Bakes block entities into terrain.", "enhancedblockentities", "betterblockentities", "better-block-entities");
        untested("This version has not been checked with Anneal.", "memoryleakfix", "fastquit",
            "lambdynlights", "continuity", "xaerominimap", "xaeroworldmap", "journeymap", "replaymod",
            "voicechat", "appleskin", "jei", "rei", "emi", "zoomify", "mousetweaks");
    }

    /** Exact versions with retained gameplay evidence for this release branch. */
    private static final Map<String, java.util.Set<String>> TESTED_VERSIONS = Map.ofEntries(
        Map.entry("lithium", java.util.Set.of("0.26.1+mc26.3", "0.26.3+mc26.3")),
        Map.entry("ferritecore", java.util.Set.of("9.0.0")),
        Map.entry("entityculling", java.util.Set.of("1.11.3")),
        Map.entry("immediatelyfast", java.util.Set.of("1.17.1+26.3")),
        Map.entry("debugify", java.util.Set.of("26.3.0.0")),
        Map.entry("modernfix", java.util.Set.of("5.27.20-build.2")),
        Map.entry("krypton", java.util.Set.of("0.3.2")),
        Map.entry("noxesium", java.util.Set.of("3.3.0")),
        Map.entry("dynamic_fps", java.util.Set.of("3.11.10")),
        Map.entry("languagereload", java.util.Set.of("1.7.8+26.3")),
        Map.entry("rrls", java.util.Set.of("5.2.8+mc.26.3")),
        Map.entry("gnetum", java.util.Set.of("4.6.4+26.3-fabric")),
        Map.entry("betterclouds", java.util.Set.of("1.15.0-beta.8+26.3-fabric")),
        Map.entry("badoptimizations", java.util.Set.of("2.4.1")),
        Map.entry("c2me", java.util.Set.of("0.4.2-alpha.0.114+26.3")),
        Map.entry("modmenu", java.util.Set.of("21.0.0")),
        Map.entry("cullleaves", java.util.Set.of("4.1.2")),
        Map.entry("bettergrass", java.util.Set.of("1.8.8+fabric.26.3")),
        Map.entry("entity-view-distance", java.util.Set.of("1.9.0+26.2")),
        Map.entry("alternate-current", java.util.Set.of("1.9.0")),
        Map.entry("boatiview", java.util.Set.of("0.0.11")),
        Map.entry("chunky", java.util.Set.of("1.5.3")),
        Map.entry("forcecloseworldloadingscreen", java.util.Set.of("2.3.7")),
        Map.entry("fastipping", java.util.Set.of("1.0.12")),
        Map.entry("fpsreducer", java.util.Set.of("26.3-2.18")),
        Map.entry("ksyxis", java.util.Set.of("1.4.6")),
        Map.entry("packetfixer", java.util.Set.of("3.3.6")),
        Map.entry("serverpingerfixer", java.util.Set.of("1.1.1")),
        Map.entry("servercore", java.util.Set.of("1.5.20+26.3")),
        Map.entry("hugestructureblocks", java.util.Set.of("1.1.11")),
        Map.entry("vmp", java.util.Set.of("0.2.0+beta.7.238+26.3"))
    );

    private static volatile List<Found> found;

    private ModCompat() {}

    /** Every installed mod that is in the table or is not a library, with its rule. Read once. */
    public static List<Found> installed() {
        List<Found> f = found;
        if (f != null) return f;
        var out = new ArrayList<Found>();
        try {
            for (ModContainer mod : FabricLoader.getInstance().getAllMods()) {
                var meta = mod.getMetadata();
                String id = meta.getId();
                if (!listed(id, mod.getContainingMod().isPresent(), meta.getType().equals("builtin"))) continue;
                Rule rule = ruleForVersion(id, meta.getVersion().getFriendlyString());
                if (rule == null && looksLikeRenderer(id, meta.getName()))
                    rule = new Rule(Kind.UNTESTED, "Looks like another renderer mod. Two renderers cannot run together; if the game misbehaves, remove one of them.", List.of());
                out.add(new Found(id, meta.getName(), meta.getVersion().getFriendlyString(), rule));
            }
        } catch (RuntimeException e) {
            // a loader without metadata access leaves the list empty; the page says so
        }
        out.sort((a, b) -> a.name().compareToIgnoreCase(b.name()));
        found = List.copyOf(out);
        return found;
    }

    /** Installed mods that make Anneal turn itself off. */
    public static List<Found> conflicts() {
        var out = new ArrayList<Found>();
        for (Found f : installed()) if (f.rule() != null && f.rule().kind() == Kind.CONFLICT) out.add(f);
        // the table's order: the root renderer (Sodium) before the add-ons that need it (Iris)
        var order = new ArrayList<>(RULES.keySet());
        out.sort((a, b) -> Integer.compare(order.indexOf(a.id()), order.indexOf(b.id())));
        return out;
    }

    /** Anneal option key -> the installed mod that turns it off. */
    public static Map<String, Found> featuresOff() {
        var out = new LinkedHashMap<String, Found>();
        for (Found f : installed())
            if (f.rule() != null && f.rule().kind() == Kind.ADJUSTED)
                for (String key : f.rule().featuresOff()) out.putIfAbsent(key, f);
        return out;
    }

    private static final java.util.Set<String> LIGHT_WORKER_MIXINS = java.util.Set.of(
        "LevelLightEngineThreadMixin", "LevelChunkLightSourcesMixin", "LightEnginePaletteMixin",
        "ClientChunkCacheLightMixin", "ClientLightUpdateMixin");

    private static final java.util.Set<String> PARTICLE_FAST_MIXINS = java.util.Set.of(
        "ParticleLightMixin", "ParticleRotationMixin", "ParticleGroupFastMixin", "QuadParticleStateMixin");

    /** Runtime feature flags cannot prevent two mixins from replacing the same instruction. */
    public static boolean mixinAllowed(String name, java.util.Set<String> unavailable) {
        if (unavailable.contains("light_thread") && LIGHT_WORKER_MIXINS.contains(name)) return false;
        return !(unavailable.contains("particle_fast") && PARTICLE_FAST_MIXINS.contains(name));
    }

    /** A historical success is not evidence for every future version of a mod. */
    static Rule ruleForVersion(String id, String version) {
        Rule rule = RULES.get(id);
        if (rule != null && rule.kind() == Kind.TESTED
                && !TESTED_VERSIONS.getOrDefault(id, java.util.Set.of()).contains(version))
            return new Rule(Kind.UNTESTED, "This version has not been checked with Anneal.", rule.featuresOff());
        return rule;
    }

    /** Known conflicts and overlaps apply even when their mod is bundled inside another jar. */
    static boolean listed(String id, boolean bundled, boolean builtin) {
        return !ignored(id) && (RULES.containsKey(id) || (!bundled && !builtin));
    }

    private static boolean ignored(String id) {
        return id.equals("anneal") || id.equals("minecraft") || id.equals("java") || id.equals("fabricloader") || id.equals("mixinextras")
            || id.startsWith("fabric-") || id.equals("fabric-api") || id.equals("fabric");
    }

    private static boolean looksLikeRenderer(String id, String name) {
        String s = (id + " " + name).toLowerCase(Locale.ROOT);
        return s.contains("metal") || s.contains("vulkan") || s.contains("renderer") || s.contains("opengl");
    }

    /** Short status word for the page. */
    public static String label(Rule rule) {
        if (rule == null) return "Not tested";
        return switch (rule.kind()) {
            case CONFLICT -> "Conflict: Anneal is off";
            case ADJUSTED -> "Some Anneal features off";
            case TESTED -> "Checks passed";
            case UNTESTED -> "Not tested";
        };
    }
}
