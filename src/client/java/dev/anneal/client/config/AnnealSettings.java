package dev.anneal.client.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.anneal.client.support.Notices;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import net.fabricmc.loader.api.FabricLoader;

/**
 * The player's choices, in {@code config/anneal.json}: written only by Anneal's settings screen and read at launch.
 * Unreadable files use defaults. A failed backup prevents later saves from replacing the unreadable file.
 */
public final class AnnealSettings {
    public String renderer = "metal";          // metal | vanilla
    public String hud = "off";                 // off | fps | full
    public String hudCorner = "top_left";      // top_left | top_right | bottom_left | bottom_right
    public boolean recordSessions = false;     // the play recorder (per-frame timing files in anneal/play-sessions)
    /** Development builds only: enable Anneal's commands under /anneal (DevTools). */
    public boolean devCommands = false;
    /** The daily update check (Updater). Nothing installs without the player. */
    public boolean updateCheck = true;
    /** Offer previews as well as stable releases. The choice survives every update. */
    public boolean updatePreviews = false;
    /** Whether the nonblocking external-display VSync warning has been shown. */
    public boolean vsyncOffWarningShown = false;
    /** Conflicting mods the player chose to keep (ConflictScreen): Anneal does not ask about these again. */
    public final java.util.Set<String> keepMods = new java.util.TreeSet<>();

    private static volatile AnnealSettings current;
    /** The settings as this launch read them: what is running now (Restart compares against it). */
    private static volatile AnnealSettings atLaunch;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private transient UnreadableFile unreadable;
    private transient boolean updateChannelInitialized;
    private transient boolean firstLaunch;

    private record UnreadableFile(Path path, Throwable cause, Throwable backupFailure) {}
    @FunctionalInterface interface SettingsReader { String read(Path path) throws IOException; }
    @FunctionalInterface interface SettingsBackup { void move(Path source, Path target) throws IOException; }

    public static Path file() { return FabricLoader.getInstance().getConfigDir().resolve("anneal.json"); }

    public boolean firstLaunch() { return firstLaunch; }

    public static AnnealSettings get() {
        AnnealSettings s = current;
        if (s == null) {
            synchronized (AnnealSettings.class) {
                if (current == null) {
                    current = load();
                    atLaunch = copy(current);
                }
                s = current;
            }
        }
        return s;
    }

    /** The settings this launch started with (a copy; later saves do not change it). */
    public static AnnealSettings launch() {
        get();
        return atLaunch;
    }

    static AnnealSettings copy(AnnealSettings s) {
        var c = new AnnealSettings();
        c.renderer = s.renderer;
        c.hud = s.hud;
        c.hudCorner = s.hudCorner;
        c.recordSessions = s.recordSessions;
        c.devCommands = s.devCommands;
        c.updateCheck = s.updateCheck;
        c.updatePreviews = s.updatePreviews;
        c.updateChannelInitialized = s.updateChannelInitialized;
        c.vsyncOffWarningShown = s.vsyncOffWarningShown;
        c.keepMods.addAll(s.keepMods);
        return c;
    }

    private static AnnealSettings load() {
        var settings = load(file());
        var version = dev.anneal.client.update.ReleaseVersion.parse(dev.anneal.client.support.AnnealVersion.full());
        boolean preview = version != null && version.kind() == dev.anneal.client.update.ReleaseVersion.Kind.PREVIEW;
        if (settings.initializeUpdateChannel(preview)) settings.save();
        return settings;
    }

    /** Only the first launch without a saved choice takes its channel from the installed build. */
    boolean initializeUpdateChannel(boolean previewBuild) {
        if (updateChannelInitialized) return false;
        updatePreviews = previewBuild;
        updateChannelInitialized = true;
        return true;
    }

    static AnnealSettings load(Path f) {
        return load(f, path -> Files.readString(path, StandardCharsets.UTF_8), (source, target) -> Files.move(source, target));
    }

    static AnnealSettings load(Path f, SettingsReader reader, SettingsBackup backup) {
        if (Files.notExists(f, LinkOption.NOFOLLOW_LINKS)) {
            var settings = new AnnealSettings();
            settings.firstLaunch = true;
            return settings;
        }
        try {
            return parse(JsonParser.parseString(reader.read(f)).getAsJsonObject());
        } catch (IOException | RuntimeException e) {
            Path renamed = null;
            Throwable backupFailure = null;
            try {
                for (int suffix = 0; ; suffix++) {
                    Path target = f.resolveSibling(f.getFileName() + ".broken" + (suffix == 0 ? "" : "." + suffix));
                    try {
                        backup.move(f, target);
                        renamed = target;
                        break;
                    } catch (FileAlreadyExistsException collision) {
                        // Keep existing backups and try the next name.
                    }
                }
            } catch (IOException | RuntimeException failure) {
                backupFailure = failure;
                if (failure != e) e.addSuppressed(failure);
            }
            var defaults = new AnnealSettings();
            defaults.unreadable = new UnreadableFile(f.toAbsolutePath().normalize(), e, backupFailure);
            String outcome = renamed != null
                ? "The file was renamed to " + renamed.getFileName() + ". Defaults are used."
                : "The file could not be renamed. Backup failure: " + backupFailure
                    + ". Defaults are used. Changes to this file will not be saved. Move it aside and restart Minecraft to save settings.";
            Notices.early(Notices.Level.WARNING, "settings-unreadable", "Anneal settings could not be read",
                f.getFileName() + " could not be read. Cause: " + e + ". " + outcome);
            return defaults;
        }
    }

    static AnnealSettings parse(JsonObject j) {
        var s = new AnnealSettings();
        s.renderer = choice(j, "renderer", s.renderer, "metal", "vanilla");
        s.hud = choice(j, "hud", s.hud, "off", "fps", "full");
        s.hudCorner = choice(j, "hud_corner", s.hudCorner, "top_left", "top_right", "bottom_left", "bottom_right");
        if (dev.anneal.BuildProfile.DEVELOPMENT && j.has("record_sessions")) s.recordSessions = j.get("record_sessions").getAsBoolean();
        if (dev.anneal.BuildProfile.DEVELOPMENT && j.has("dev_commands")) s.devCommands = j.get("dev_commands").getAsBoolean();
        if (j.has("update_check")) s.updateCheck = j.get("update_check").getAsBoolean();
        if (j.has("update_previews")) {
            s.updatePreviews = j.get("update_previews").getAsBoolean();
            s.updateChannelInitialized = true;
        }
        if (j.has("vsync_off_warning_shown")) s.vsyncOffWarningShown = j.get("vsync_off_warning_shown").getAsBoolean();
        if (j.has("keep_mods") && j.get("keep_mods").isJsonArray())
            for (var e : j.getAsJsonArray("keep_mods")) s.keepMods.add(e.getAsString());
        return s;
    }

    private static String choice(JsonObject j, String key, String fallback, String... allowed) {
        if (!j.has(key)) return fallback;
        String v = j.get(key).getAsString();
        for (String a : allowed) if (a.equals(v)) return v;
        Notices.early(Notices.Level.WARNING, "settings-value-" + key, "Anneal setting \"" + key + "\" has an unknown value",
            "\"" + v + "\" is not one of " + String.join(", ", allowed) + "; using \"" + fallback + "\".");
        return fallback;
    }

    public synchronized boolean save() { return save(file()); }

    synchronized boolean save(Path f) {
        if (unreadable != null && unreadable.backupFailure() != null
                && unreadable.path().equals(f.toAbsolutePath().normalize())) {
            Notices.warn("settings-save", "Anneal settings could not be saved",
                "Changes were not saved because the unreadable file could not be preserved. Read failure: " + unreadable.cause()
                    + ". Backup failure: " + unreadable.backupFailure() + ". Move " + f.getFileName()
                    + " aside and restart Minecraft to save settings.");
            return false;
        }
        var j = json();
        try {
            Files.createDirectories(f.getParent());
            Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
            Files.writeString(tmp, GSON.toJson(j), StandardCharsets.UTF_8);
            Files.move(tmp, f, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            return true;
        } catch (IOException | RuntimeException e) {
            Notices.warn("settings-save", "Anneal settings could not be saved", e.toString());
            return false;
        }
    }

    JsonObject json() {
        var j = new JsonObject();
        j.addProperty("renderer", renderer);
        j.addProperty("hud", hud);
        j.addProperty("hud_corner", hudCorner);
        if(dev.anneal.BuildProfile.DEVELOPMENT){
            j.addProperty("record_sessions", recordSessions);
            j.addProperty("dev_commands", devCommands);
        }
        j.addProperty("update_check", updateCheck);
        j.addProperty("update_previews", updatePreviews);
        j.addProperty("vsync_off_warning_shown", vsyncOffWarningShown);
        var keep = new com.google.gson.JsonArray();
        keepMods.forEach(keep::add);
        j.add("keep_mods", keep);
        return j;
    }

}
