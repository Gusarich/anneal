package dev.anneal.client.support;

import com.mojang.blaze3d.Blaze3D;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.anneal.client.config.LiveSwitches;
import dev.anneal.client.config.AnnealSettings;
import dev.anneal.client.config.FeatureCatalog;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

/**
 * Creates a local report ZIP with versions, mode, notices, runtime diagnostics,
 * settings and bounded game/crash logs. Development builds also include their
 * effective launch options.
 *
 * <p>Every entry passes through the report scrubber. It removes known credential
 * fields, chat, monitor serials and user names in home paths, and masks the player
 * name and connection-line server addresses. Creating a report does not upload it.
 */
public final class DiagnosticsReport {
    private DiagnosticsReport() {}

    static Path game() { return FabricLoader.getInstance().getGameDir(); }

    public static Path folder() { return game().resolve("anneal").resolve("reports"); }

    /** Captured on the game thread. File reads and compression use this snapshot on a worker. */
    public record Snapshot(Path game, String summary, JsonObject diagnostics, String settings,
                           String player, List<String> privateNames) {
        public Snapshot {
            diagnostics = diagnostics.deepCopy();
            privateNames = List.copyOf(privateNames);
        }
    }

    public static Snapshot capture() {
        var mc = Minecraft.getInstance();
        var privateNames = new ArrayList<String>();
        privateNames.add(System.getProperty("user.name", ""));
        var context = new JsonObject();
        context.addProperty("kind", mc.level == null ? "main_menu" : mc.isLocalServer() ? "singleplayer" : "multiplayer");
        context.addProperty("resource_pack_count", mc.options.resourcePacks.size());
        context.addProperty("effective_render_distance", mc.options.getEffectiveRenderDistance());
        if (mc.level != null) context.addProperty("dimension", mc.level.dimension().identifier().toString());
        var server = mc.getCurrentServer();
        if (server != null) {
            privateNames.add(server.name);
            privateNames.add(server.ip);
            int colon = server.ip.lastIndexOf(':');
            if (colon > 0 && server.ip.indexOf(':') == colon) privateNames.add(server.ip.substring(0, colon));
        }
        if (mc.getSingleplayerServer() != null)
            privateNames.add(mc.getSingleplayerServer().getWorldData().getLevelName());
        var diagnostics = diagnostics();
        diagnostics.add("world_context", context);
        String settings = safeGameSettings(mc.options.dumpOptionsForReport())
            + "\nbobView: " + mc.options.bobView().get()
            + "\nmenuBackgroundBlurriness: " + mc.options.menuBackgroundBlurriness().get()
            + "\nhighContrastBlockOutline: " + mc.options.highContrastBlockOutline().get() + "\n";
        return new Snapshot(game(), summary(), diagnostics, settings, playerName(), privateNames);
    }

    /** Save is an explicit local export. It is never removed after another report is sent. */
    public static void createAndShow() {
        Snapshot snapshot;
        try { snapshot = capture(); }
        catch (RuntimeException e) {
            Notices.error("report-failed", "Could not create the report", e.toString());
            return;
        }
        var mc = Minecraft.getInstance();
        Thread.ofPlatform().daemon().name("Anneal report save").start(() -> {
            try {
                var draft = prepare(snapshot, "");
                mc.execute(() -> {
                    var zip = draft.archive();
                    mc.keyboardHandler.setClipboard(zip.toAbsolutePath().toString());
                    Notices.info("report-" + zip.getFileName(), "Report saved",
                        "Its path is on the clipboard. You can send this file to hello@annealmc.com.");
                    Blaze3D.openPath(zip.getParent());
                });
            } catch (IOException | RuntimeException e) {
                mc.execute(() -> Notices.error("report-failed", "Could not create the report", e.toString()));
            }
        });
    }

    public static void openFolder() {
        try {
            Files.createDirectories(folder());
            Blaze3D.openPath(folder());
        } catch (IOException | RuntimeException e) {
            Notices.warn("report-folder", "Could not open the reports folder", e.toString());
        }
    }

    /** Development capture entry point. Player UI uses capture then prepare on a worker. */
    public static Path create() throws IOException { return prepare(capture(), "").archive(); }

    public static ReportDraft prepare(Snapshot snapshot, String description) throws IOException {
        var entries = new LinkedHashMap<String, String>();
        put(entries, "report.txt", snapshot.summary(), snapshot);
        entries.put("diagnostics.json", scrubDiagnostics(snapshot.diagnostics(), snapshot.player(), snapshot.privateNames()).toString());
        put(entries, "settings/minecraft.txt", snapshot.settings(), snapshot);
        if (!description.isBlank()) put(entries, "description.txt", description, snapshot);
        var game = snapshot.game();
        copy(entries, "settings/anneal.json", game.resolve("config/anneal.json"), snapshot);
        if (dev.anneal.BuildProfile.DEVELOPMENT) {
            copy(entries, "settings/anneal-metal-options.json", game.resolve("anneal-metal-options.json"), snapshot);
            copy(entries, "settings/last-effective-options.json", game.resolve("anneal/last-effective-options.json"), snapshot);
        }
        for (String name : List.of("failed-start.json", "starting.json", "disabled-mods.json", "terrain-disabled.json"))
            copy(entries, "anneal/" + name, game.resolve("anneal").resolve(name), snapshot);
        Path lithium = game.resolve("config/lithium.properties");
        if (Files.isRegularFile(lithium)) {
            try {
                String safe = safeLithiumSettings(ReportText.read(lithium, snapshot.player(), 256 << 10));
                put(entries, "settings/lithium.properties", safe, snapshot);
            } catch (IOException e) {
                entries.put("settings/lithium.properties.omitted.txt", "The settings file could not be read.\n");
            }
        }
        put(entries, "contents.txt", "This report includes technical settings, versions, runtime state and bounded logs.\n"
            + "The collector does not read world saves or unknown mod configuration files.\n"
            + "Other mods are listed by ID and version. Only reviewed configuration formats are included.\n"
            + "Log filtering removes known private fields. Review each entry before sending.\n", snapshot);
        copyLog(entries, "logs/latest.log", game.resolve("logs/latest.log"), snapshot);
        for (Path file : newest(game.resolve("crash-reports"), "crash-", ".txt", 3))
            copyLog(entries, "crash-reports/" + file.getFileName(), file, snapshot);
        for (Path file : newest(game, "hs_err_pid", ".log", 2))
            copyLog(entries, "native-crashes/" + file.getFileName(), file, snapshot);
        return ReportDraft.create(game.resolve("anneal/reports"), entries);
    }

    /** Vanilla's dump also contains device and resource-pack names. Keep only known technical fields. */
    static String safeGameSettings(String dump) {
        var allowed = java.util.Set.of("ao", "biomeBlendRadius", "chunkSectionFadeInTime", "cutoutLeaves",
            "enableVsync", "entityDistanceScaling", "entityShadows", "forceUnicodeFont", "japaneseGlyphVariants",
            "fov", "fovEffectScale", "darknessEffectScale", "glintSpeed", "glintStrength", "preferredGraphicsBackend",
            "graphicsPreset", "prioritizeChunkUpdates", "fullscreen", "exclusiveFullscreen", "macFullscreenMenuVisibility",
            "gamma", "guiScale", "debugGuiScale", "maxAnisotropyBit", "textureFiltering", "maxFps", "improvedTransparency",
            "inactivityFpsLimit", "mipmapLevels", "narrator", "particles", "reducedDebugInfo", "renderClouds",
            "cloudRange", "renderDistance", "simulationDistance", "screenEffectScale", "vignette", "weatherRadius",
            "fullscreenResolution", "glDebugVerbosity", "overrideHeight", "overrideWidth", "syncChunkWrites", "useNativeTransport");
        var out = new StringBuilder();
        for (String line : dump.split("\\R")) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.length() <= 256 && allowed.contains(line.substring(0, colon)))
                out.append(line).append('\n');
        }
        return out.toString();
    }

    static String safeLithiumSettings(String source) {
        var out = new StringBuilder();
        for (String line : source.split("\\R")) {
            String stripped = line.strip();
            if (stripped.matches("mixin\\.[a-zA-Z0-9_.]+\\s*=\\s*(true|false)"))
                out.append(stripped).append('\n');
        }
        return out.toString();
    }

    /** The human-readable part: what a developer reads first. */
    public static String summary() {
        var b = new StringBuilder();
        var info = Platform.info();
        var anneal = FabricLoader.getInstance().getModContainer("anneal");
        b.append("Anneal report, ").append(LocalDateTime.now()).append("\n\n");
        b.append("Anneal ").append(anneal.map(m -> m.getMetadata().getVersion().getFriendlyString()).orElse("?"))
            .append(", Minecraft ").append(net.minecraft.SharedConstants.getCurrentVersion().name())
            .append(", Fabric Loader ").append(FabricLoader.getInstance().getModContainer("fabricloader").map(m -> m.getMetadata().getVersion().getFriendlyString()).orElse("?"))
            .append(", Java ").append(System.getProperty("java.version")).append(" (").append(System.getProperty("java.vm.name")).append(")\n");
        b.append("Mac: ").append(info.summary()).append(", GPU family ").append(info.gpuFamily()).append(", model ").append(info.model()).append("\n");
        b.append("JVM heap max ").append(Runtime.getRuntime().maxMemory() >> 20).append(" MiB, flags: ")
            .append(String.join(" ", java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
                .filter(a -> a.startsWith("-X") || a.startsWith("-XX")).toList())).append("\n\n");
        b.append("Mode: ").append(AnnealMode.kind()).append(AnnealMode.reason().isEmpty() ? "" : " - " + AnnealMode.reason()).append("\n\n");
        b.append("Notices:\n");
        var notices = Notices.all();
        if (notices.isEmpty()) b.append("  none\n");
        for (var n : notices)
            b.append("  [").append(n.level()).append("] ").append(n.title()).append(n.count() > 1 ? " (x" + n.count() + ")" : "")
                .append(" - first ").append(n.first()).append("\n").append(indent(n.detail())).append("\n");
        b.append("\nFeature defaults (runtime details are in diagnostics.json):\n");
        for (var f : FeatureCatalog.all()) {
            String why = FeatureCatalog.unavailable(f);
            b.append("  ").append(f.id()).append(": ").append(FeatureCatalog.enabled(f) ? "on" : "off")
                .append(" (default)").append(f.exact() ? "" : " [inexact]")
                .append(why == null ? "" : " - unavailable: " + why).append("\n");
        }
        var s = AnnealSettings.get();
        b.append("  hud: ").append(s.hud)
            .append("\n");
        b.append("\nMods:\n");
        for (var m : ModCompat.installed())
            b.append("  ").append(m.id()).append(" ").append(m.version()).append(": ").append(ModCompat.label(m.rule())).append("\n");
        return b.toString();
    }

    /** Machine-readable state. It does not initialize feature classes outside active mode. */
    static JsonObject diagnostics() {
        var out = new JsonObject();
        var environment = Environment.snapshot();
        out.add("environment", environment);
        if (AnnealMode.active()) {
            var terrain = new JsonObject();
            terrain.addProperty("requested", dev.anneal.client.metal.TerrainEngine.requested());
            terrain.addProperty("active", dev.anneal.client.metal.TerrainEngine.active());
            out.add("terrain_engine", terrain);
        }
        var features = new JsonObject();
        out.add("features", features);
        try {
            for (var feature : FeatureCatalog.all()) {
                var state = new JsonObject();
                features.add(feature.id(), state);
                try {
                    state.addProperty("option", feature.option());
                    state.addProperty("configured", FeatureCatalog.enabled(feature));
                    state.addProperty("unavailable", FeatureCatalog.unavailable(feature));
                    if (dev.anneal.BuildProfile.DEVELOPMENT && AnnealMode.active() && feature.toggle() != null)
                        state.addProperty("runtime", LiveSwitches.current(feature.toggle()));
                } catch (RuntimeException | LinkageError e) {
                    state.addProperty("error", e.toString());
                }
            }
        } catch (RuntimeException | LinkageError e) {
            out.addProperty("features_error", e.toString());
        }
        if (dev.anneal.BuildProfile.DEVELOPMENT && AnnealMode.active()) {
            var switches = new JsonObject();
            out.add("switches", switches);
            try {
                for (String name : LiveSwitches.settingNames()) {
                    try {
                        switches.addProperty(name, LiveSwitches.current(name));
                    } catch (RuntimeException | LinkageError e) {
                        switches.addProperty(name + "_error", e.toString());
                    }
                }
            } catch (RuntimeException | LinkageError e) {
                out.addProperty("switches_error", e.toString());
            }
        }
        var reasons = new JsonObject();
        out.add("self_disable_reasons", reasons);
        try {
            collectDisableReasons(environment.get("native_diagnostics"), "", reasons);
        } catch (RuntimeException | LinkageError e) {
            out.addProperty("self_disable_reasons_error", e.toString());
        }
        return out;
    }

    static void collectDisableReasons(JsonElement value, String path, JsonObject out) {
        if (value == null || !value.isJsonObject()) return;
        var object = value.getAsJsonObject();
        for (var entry : object.entrySet()) {
            String name = entry.getKey();
            String key = path.isEmpty() ? name : path + "." + name;
            JsonElement reason = entry.getValue();
            if (List.of("disabled_reason", "disabled", "failure", "failed", "off_reason").contains(name)
                    && reason.isJsonPrimitive()) {
                var primitive = reason.getAsJsonPrimitive();
                if (primitive.isBoolean() ? primitive.getAsBoolean()
                        : primitive.isNumber() ? primitive.getAsDouble() != 0 : !primitive.getAsString().isBlank())
                    out.add(key, reason.deepCopy());
            }
            if (reason.isJsonObject()) collectDisableReasons(reason, key, out);
        }
        if (object.has("row_mismatches") && object.has("enabled") && !object.get("enabled").getAsBoolean()
                && object.get("row_mismatches").getAsLong() > 0)
            out.add(path + ".row_mismatches", object.get("row_mismatches").deepCopy());
    }

    private static String indent(String s) {
        if (s == null || s.isEmpty()) return "";
        return "      " + s.replace("\n", "\n      ");
    }

    /** Removes credentials, chat, the player's name and server addresses. */
    static String scrub(String text, String player) {
        return ReportText.scrub(text, player);
    }

    private static String playerName() {
        try {
            return Minecraft.getInstance().getUser().getName();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static List<Path> newest(Path dir, String prefix, String suffix, int n) {
        if (!Files.isDirectory(dir)) return List.of();
        try (var files = Files.list(dir)) {
            var list = new ArrayList<>(files.filter(p -> {
                String name = p.getFileName().toString();
                return name.startsWith(prefix) && name.endsWith(suffix) && Files.isRegularFile(p);
            }).toList());
            list.sort(Comparator.comparingLong((Path p) -> {
                try {
                    return Files.getLastModifiedTime(p).toMillis();
                } catch (IOException e) {
                    return 0L;
                }
            }).reversed());
            return list.subList(0, Math.min(n, list.size()));
        } catch (IOException e) {
            return List.of();
        }
    }

    private static void copyLog(Map<String, String> entries, String name, Path file, Snapshot snapshot) {
        if (!Files.isRegularFile(file)) return;
        try { put(entries, name, ReportText.read(file, snapshot.player()), snapshot); }
        catch (IOException e) { entries.put(name + ".omitted.txt", "The log could not be read.\n"); }
    }

    private static void copy(Map<String, String> entries, String name, Path file, Snapshot snapshot) {
        if (!Files.isRegularFile(file)) return;
        try {
            if (Files.size(file) > 256L << 10) {
                entries.put(name + ".omitted.txt", "The settings file is larger than the report limit.\n");
                return;
            }
            // ReportText bounds the actual read too, in case the file grows after the size check.
            put(entries, name, ReportText.read(file, snapshot.player(), 256 << 10), snapshot);
        } catch (IOException e) { entries.put(name + ".omitted.txt", "The settings file could not be read.\n"); }
    }

    private static void put(Map<String, String> entries, String name, String text, Snapshot snapshot) {
        if (name.endsWith(".json")) {
            try { text = scrubJson(com.google.gson.JsonParser.parseString(text), snapshot.player(), snapshot.privateNames()).toString(); }
            catch (RuntimeException invalid) { text = "{\"omitted\":true,\"reason\":\"invalid_json\"}"; }
        } else text = scrubPrivate(text, snapshot.player(), snapshot.privateNames());
        entries.put(name, text);
    }

    /** Four-part versions resemble IP addresses. Only collector-owned version fields keep their exact value. */
    static JsonObject scrubDiagnostics(JsonObject source, String player, List<String> privateNames) {
        var safe = scrubJson(source, player, privateNames).getAsJsonObject();
        var environment = source.get("environment");
        if (environment == null || !environment.isJsonObject()) return safe;
        var original = environment.getAsJsonObject();
        var filtered = safe.getAsJsonObject("environment");
        var java = original.get("java");
        if (java != null && java.isJsonPrimitive() && java.getAsJsonPrimitive().isString()
                && versionField(java.getAsString())) filtered.addProperty("java", java.getAsString());
        var mods = original.get("mods");
        if (mods != null && mods.isJsonArray()) {
            var filteredMods = filtered.getAsJsonArray("mods");
            for (int i = 0; i < mods.getAsJsonArray().size(); i++) {
                var value = mods.getAsJsonArray().get(i);
                if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) continue;
                String item = value.getAsString();
                int split = item.indexOf('@');
                if (split > 0 && item.substring(0, split).matches("[a-z][a-z0-9_-]{1,63}")
                        && versionField(item.substring(split + 1)))
                    filteredMods.set(i, value.deepCopy());
            }
        }
        return safe;
    }

    private static boolean versionField(String value) {
        return value.matches("[0-9][0-9A-Za-z.+_-]{0,127}");
    }

    static String scrubPrivate(String text, String player, List<String> privateNames) {
        String safe = ReportText.scrub(text, player);
        for (String name : privateNames) {
            if (name == null || name.isBlank()) continue;
            safe = safe.replaceAll("(?<![\\p{L}\\p{N}_])" + java.util.regex.Pattern.quote(name)
                + "(?![\\p{L}\\p{N}_])", "<private>");
        }
        return safe;
    }

    /** Returns a copy. Report filtering must never alter the player's settings. */
    static JsonElement scrubJson(JsonElement source, String player) {
        return scrubJson(source, player, List.of());
    }

    private static JsonElement scrubJson(JsonElement source, String player, List<String> privateNames) {
        if (source.isJsonObject()) {
            var out = new JsonObject();
            for (var entry : source.getAsJsonObject().entrySet()) {
                String key = entry.getKey();
                String lower = key.toLowerCase(java.util.Locale.ROOT);
                if (lower.contains("serial") || lower.equals("vsync_off_displays")
                        || ReportText.privateKey(key)
                        || lower.matches(".*(token|password|secret|api[_-]?key|authorization).*"))
                    out.addProperty(key, "<redacted>");
                else out.add(key, scrubJson(entry.getValue(), player, privateNames));
            }
            return out;
        }
        if (source.isJsonArray()) {
            var out = new com.google.gson.JsonArray();
            for (var value : source.getAsJsonArray()) out.add(scrubJson(value, player, privateNames));
            return out;
        }
        if (source.isJsonPrimitive() && source.getAsJsonPrimitive().isString())
            return new com.google.gson.JsonPrimitive(scrubPrivate(source.getAsString(), player, privateNames).stripTrailing());
        return source.deepCopy();
    }

    /** For the in-game Status page: the summary as a component. */
    public static Component summaryComponent() { return Component.literal(summary()); }

}
