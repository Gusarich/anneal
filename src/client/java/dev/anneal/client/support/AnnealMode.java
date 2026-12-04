package dev.anneal.client.support;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * What Anneal does in this launch, decided once before any mixin applies (AnnealMixinPlugin.onLoad) and never silently:
 * every state other than ACTIVE comes with a reason the settings' Status page, the title-screen button and a notice show.
 *
 * <ul>
 *   <li>ACTIVE: the Metal renderer and every enabled feature.</li>
 *   <li>OFF_BY_USER: "Renderer: Vanilla" in Anneal's settings. No Anneal mixin applies; the game is vanilla.</li>
 *   <li>CONFLICT: a mod that replaces the same renderer is installed (ModCompat). No Anneal mixin applies.</li>
 *   <li>UNSUPPORTED: not a Mac with Apple silicon, Java under Rosetta, or macOS too old (Platform). No mixin applies.</li>
 *   <li>SAFE_MODE: the last launch with the Metal renderer did not finish starting (crashed or was killed before the
 *   title screen or a world). No mixin applies until the player chooses "Try Anneal Again" beside the Renderer setting.</li>
 *   <li>CHECK_FAILED: the platform or compatibility check failed. No mixin applies; the next launch tries again.</li>
 * </ul>
 *
 * Start tracking: {@code anneal/starting.json} is written when the Metal renderer starts loading and deleted when the
 * title screen first appears or the player first joins a world (quick play skips the title screen). If it is still
 * there at the next launch, that launch did not finish starting: the file
 * becomes {@code anneal/failed-start.json} (with the newest crash report's name) and the game starts in safe mode.
 */
public final class AnnealMode {
    public enum Kind { ACTIVE, OFF_BY_USER, CONFLICT, UNSUPPORTED, SAFE_MODE, CHECK_FAILED }

    private static Kind kind = Kind.ACTIVE;
    private static String reason = "";
    private static String failedStartDetail = "";
    private static Path gameDir = Path.of("");
    private static boolean decided;

    private AnnealMode() {}

    public static Kind kind() { return kind; }
    public static boolean active() { return kind == Kind.ACTIVE; }
    public static String reason() { return reason; }
    public static String failedStartDetail() { return failedStartDetail; }

    /** A failed capability or compatibility check cannot authorize renderer mixins for this launch. */
    public static synchronized void checkFailed(Path game, Throwable cause) {
        gameDir = game;
        decided = true;
        failedStartDetail = "";
        set(Kind.CHECK_FAILED, "Anneal could not check this computer and its mods. Restart Minecraft to try again.");
        Notices.early(Notices.Level.ERROR, "mode-decision", "Anneal could not check this computer and its mods",
                cause.toString());
    }

    /** Publishes the inactive state once. A failed check already recorded its cause before startup. */
    public static void notifyInactive() {
        if (kind == Kind.ACTIVE || kind == Kind.CHECK_FAILED) return;
        var level = kind == Kind.SAFE_MODE ? Notices.Level.ERROR
                : kind == Kind.OFF_BY_USER ? Notices.Level.INFO : Notices.Level.WARNING;
        String title = switch (kind) {
            case OFF_BY_USER -> "Anneal is off: Vanilla renderer chosen";
            case CONFLICT -> "Anneal is off: another renderer mod is installed";
            case UNSUPPORTED -> "Anneal is off: this computer is not supported";
            case SAFE_MODE -> "Anneal is off after a failed startup";
            default -> "Anneal is off";
        };
        Notices.add(level, "mode", title, reason);
    }

    /** Decides the launch mode. Runs from the mixin plugin, before Minecraft's classes load. */
    public static synchronized void decide(Path game) {
        if (decided) return;
        decided = true;
        gameDir = game;
        Platform.init(game);
        var info = Platform.info();
        String unsupported = Platform.unsupportedReason(info);
        if (unsupported != null) {
            set(Kind.UNSUPPORTED, unsupported);
            return;
        }
        var conflicts = ModCompat.conflicts();
        if (!conflicts.isEmpty()) {
            var names = new ArrayList<String>();
            for (var c : conflicts) names.add(c.name());
            set(Kind.CONFLICT, String.join(", ", names) + (names.size() == 1 ? " is" : " are") + " installed. "
                + conflicts.get(0).rule().reason() + " Choose Use Anneal beside the Renderer setting to switch.");
            return;
        }
        String renderer = settingsRenderer(game);
        if ("vanilla".equals(renderer)) {
            set(Kind.OFF_BY_USER, "Renderer is set to Vanilla in Anneal's settings.");
            return;
        }
        Path failed = failedStartFile();
        Path starting = startingFile();
        try {
            if (Files.exists(starting)) {
                String crash = newestCrashReport(game, Files.getLastModifiedTime(starting).toMillis());
                String text = "{\"detected\":\"" + Instant.now() + "\",\"crash_report\":\"" + (crash == null ? "" : crash) + "\",\"start\":"
                    + Files.readString(starting, StandardCharsets.UTF_8).trim() + "}";
                Files.createDirectories(failed.getParent());
                Files.writeString(failed, text, StandardCharsets.UTF_8);
                Files.deleteIfExists(starting);
            }
            if (Files.exists(failed)) {
                String text = Files.readString(failed, StandardCharsets.UTF_8);
                String crash = Platform.string(text, "crash_report", "");
                String phase = Platform.string(text, "phase", "");
                failedStartDetail = (phase.startsWith("failed") ? "It " + phase + ". " : "")
                    + (crash.isEmpty() ? (phase.startsWith("failed") ? "" : "No crash report was written (the game may have been closed or killed while loading).")
                    : "Crash report: " + crash);
                set(Kind.SAFE_MODE, "Choose Try Anneal Again beside the Renderer setting to retry. " + failedStartDetail);
                return;
            }
        } catch (IOException e) {
            // unreadable start records leave the normal mode; the problem is reported once the game is up
            Notices.early(Notices.Level.WARNING, "start-record", "Anneal could not read its startup record", e.toString());
        }
        set(Kind.ACTIVE, "");
    }

    private static void set(Kind k, String why) {
        kind = k;
        reason = why;
    }

    public static Path startingFile() { return gameDir.resolve("anneal").resolve("starting.json"); }
    public static Path failedStartFile() { return gameDir.resolve("anneal").resolve("failed-start.json"); }

    /** The Metal renderer starts loading: if this launch never reaches the title screen or a world, the next one is in
     * safe mode. */
    public static void startingMetal(String detail) {
        try {
            Files.createDirectories(startingFile().getParent());
            Files.writeString(startingFile(), "{\"time\":\"" + Instant.now() + "\",\"phase\":\"" + detail.replace("\"", "'") + "\"}",
                StandardCharsets.UTF_8);
        } catch (IOException e) {
            Notices.early(Notices.Level.WARNING, "start-record", "Anneal could not write its startup record", e.toString());
        }
    }

    /** The title screen appeared or the player joined a world: this launch started. */
    public static void started() {
        try {
            Files.deleteIfExists(startingFile());
        } catch (IOException ignored) {
            // a leftover file only means the next launch asks once more
        }
    }

    /** "Try Anneal again": forget the failed start; the next launch uses the Metal renderer. */
    public static void clearFailedStart() throws IOException {
        Files.deleteIfExists(failedStartFile());
        Files.deleteIfExists(startingFile());
    }

    /** {@code "renderer"} from config/anneal.json, read without a JSON library (this runs before the game's libraries). */
    private static String settingsRenderer(Path game) {
        Path file = game.resolve("config").resolve("anneal.json");
        try {
            if (Files.isRegularFile(file)) return Platform.string(Files.readString(file, StandardCharsets.UTF_8), "renderer", "metal");
        } catch (IOException | RuntimeException ignored) {
            // an unreadable file is reported by AnnealSettings when the game loads it
        }
        return "metal";
    }

    /**
     * The newest crash record written since {@code sinceMillis}: a game crash report (crash-reports/*.txt) or a JVM native
     * crash log (hs_err_pid*.log in the game directory, written when native code such as the Metal library crashes), as a
     * path relative to the game directory; null when there is none.
     */
    public static String newestCrashReport(Path game, long sinceMillis) {
        String best = null;
        long bestTime = sinceMillis - 1;
        for (Path dir : List.of(game.resolve("crash-reports"), game)) {
            if (!Files.isDirectory(dir)) continue;
            try (var files = Files.list(dir)) {
                for (Path p : (Iterable<Path>) files::iterator) {
                    String n = p.getFileName().toString();
                    boolean crash = dir.equals(game) ? n.startsWith("hs_err_pid") && n.endsWith(".log") : n.endsWith(".txt");
                    if (!crash) continue;
                    long t = Files.getLastModifiedTime(p).toMillis();
                    if (t > bestTime) {
                        bestTime = t;
                        best = game.relativize(p).toString();
                    }
                }
            } catch (IOException ignored) {
                // an unreadable directory has no usable report
            }
        }
        return best;
    }
}
