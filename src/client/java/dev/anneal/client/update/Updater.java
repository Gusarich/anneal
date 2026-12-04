package dev.anneal.client.update;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.anneal.client.config.AnnealSettings;
import dev.anneal.client.support.AnnealVersion;
import dev.anneal.client.support.Notices;
import dev.anneal.client.support.Texts;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.metadata.ModOrigin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Anneal's updater in the game: the daily check, the notice, the Update action and what the settings screen shows.
 *
 * <p>Once per UTC day, and at most once per launch, a background thread reads
 * {@code https://annealmc.com/updates/v1/<minecraft version>.json} (UpdatePolicy decides what to offer, UpdateHttp
 * what the request carries). The list is kept in {@code anneal/update-check.json}, so the rest of the day, and a
 * change of Update Channel, need no request. A failed request leaves
 * the last successful list intact and reports CHECK_FAILED in settings. It does
 * not mark the check date successful. The file also remembers the last version
 * announced with a toast: each version is toasted once, then only listed.
 *
 * <p>Nothing installs without the player: an offer is a notice whose action, Update, downloads and installs the
 * release (UpdateInstaller), and a second notice says to restart Minecraft. CI and local builds, scripted sessions and
 * builds without the release key never check.
 */
public final class Updater {
    static final Logger LOG = LoggerFactory.getLogger("anneal");
    public static final String LIST_BASE = "https://annealmc.com/updates/v1/";

    public enum State {
        /** No checks: switched off, a development build, a scripted session or no release key. */
        OFF,
        CHECKING,
        UP_TO_DATE,
        /** The latest check failed. A cached signed offer can still be installed. */
        CHECK_FAILED,
        AVAILABLE,
        DOWNLOADING,
        /** Installed; the next launch runs it. */
        INSTALLED,
        RESTORING,
        /** Restored; the next launch runs the previous version. */
        RESTORED,
        /** The last install failed; Update tries again. */
        FAILED
    }

    /** What the settings screen and Mod Menu show. */
    public record Status(State state, ReleaseList.Entry offer) {
        public boolean installable() {
            return offer != null && (state == State.AVAILABLE || state == State.FAILED || state == State.CHECK_FAILED);
        }
    }

    private static volatile Status status = new Status(State.OFF, null);
    private static final CountDownLatch SETTLED = new CountDownLatch(1);
    private static boolean started, requested, lastCheckFailed;
    private static ReleaseList list;
    private static String announced;
    /** anneal/update-check.json as last read or written. */
    private static Kept kept = new Kept(null, null, null, null);
    private static Context context;
    private static volatile UpdateRollback.Saved restoreCopy;

    private Updater() {}

    /** Everything the updater reads once at launch. */
    private record Context(ReleaseVersion installed, String minecraft, Path gameDir, String off) {}

    public static Status status() {
        return status;
    }

    /** A CI or local build (or an unparsable version): never updates. */
    public static boolean development() {
        var v = ReleaseVersion.parse(AnnealVersion.full());
        return v == null || v.kind() == ReleaseVersion.Kind.DEVELOPMENT;
    }

    /** At client start, in every Anneal mode: an update can also fix a failed start. Never throws. */
    public static synchronized void start() {
        if (started) return;
        started = true;
        try {
            context = context();
            begin();
            if (context.off() == null) checkRestoreCopy();
        } catch (RuntimeException | LinkageError e) {
            LOG.warn("Anneal update check could not start", e);
            settle(new Status(State.OFF, null));
        }
    }

    /** After the player changes Update Check or Update Channel: offers again from the kept list, or starts a check. */
    public static synchronized void settingsChanged() {
        if (context == null || context.off() != null) return;
        var s = status;
        if (s.state() == State.DOWNLOADING || s.state() == State.INSTALLED
                || s.state() == State.RESTORING || s.state() == State.RESTORED) return;
        if (!AnnealSettings.get().updateCheck) {
            Notices.dismiss("update");
            announced = null;
            status = new Status(State.OFF, null);
            return;
        }
        if (s.state() == State.OFF) begin();
        else if (s.state() != State.CHECKING) offer(list);
    }

    private static void checkRestoreCopy() {
        var thread = new Thread(() -> {
            try {
                restoreCopy = UpdateRollback.available(currentJar(), context.gameDir().resolve("anneal/updates"));
            } catch (java.io.IOException | RuntimeException failure) {
                LOG.warn("The previous version could not be checked", failure);
                Notices.warn("update-restore-unavailable", text("anneal.update.restore.unavailable"),
                    text("anneal.update.restore.failure.detail", failure.getMessage()));
            }
        }, "Anneal restore check");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        thread.start();
    }

    public static boolean restoreAvailable() {
        var state = status.state();
        return restoreCopy != null && state != State.CHECKING && state != State.DOWNLOADING
            && state != State.INSTALLED && state != State.RESTORING && state != State.RESTORED;
    }

    /** Explicit recovery only. Recheck both jar hashes on the worker before replacing a file. */
    public static synchronized void restore() {
        if (!restoreAvailable() || net.minecraft.client.Minecraft.getInstance().level != null) return;
        var before = status;
        status = new Status(State.RESTORING, null);
        Notices.dismiss("update-restore-failed");
        var thread = new Thread(() -> {
            try {
                Path jar = UpdateRollback.restore(currentJar(), context.gameDir().resolve("anneal/updates"));
                LOG.info("Previous Anneal version restored as {}; restart required", jar);
                synchronized (Updater.class) {
                    restoreCopy = null;
                    Notices.dismiss("update");
                    Notices.info("update-restored", text("anneal.update.restore.done"), text("anneal.update.installed.detail"));
                    status = new Status(State.RESTORED, null);
                }
            } catch (java.io.IOException | RuntimeException failure) {
                LOG.warn("The previous version could not be restored", failure);
                synchronized (Updater.class) {
                    Notices.error("update-restore-failed", text("anneal.update.restore.failed"),
                        text("anneal.update.restore.failure.detail", failure.getMessage()));
                    status = before;
                }
            } finally {
                synchronized (Updater.class) {
                    if (status.state() == State.RESTORING) status = before;
                }
            }
        }, "Anneal version restore");
        thread.setDaemon(true);
        thread.start();
    }

    /** For Mod Menu's update checker (its own thread): waits for this launch's check, at most {@code wait}. */
    public static Status awaitSettled(Duration wait) {
        try {
            SETTLED.await(wait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return status;
    }

    /** The reason this launch never checks, or null. */
    private static String offReason(ReleaseVersion installed) {
        if (installed == null || installed.kind() == ReleaseVersion.Kind.DEVELOPMENT) return "a development build (" + AnnealVersion.full() + ")";
        if (dev.anneal.BuildProfile.DEVELOPMENT && Boolean.getBoolean("anneal.noUpdateCheck")) return "-Danneal.noUpdateCheck=true";
        // Scripted measurements (CI, benchmarks, smoke and guided tests): no requests and no toasts during a run.
        if (dev.anneal.BuildProfile.DEVELOPMENT && Boolean.getBoolean("anneal.noPlayRecorder")) return "a scripted session (-Danneal.noPlayRecorder=true)";
        Path game = FabricLoader.getInstance().getGameDir();
        if (dev.anneal.BuildProfile.DEVELOPMENT) for (String request : new String[] {"anneal-smoke-request.json", "anneal-benchmark-request.json", "anneal-test-once.json"})
            if (Files.exists(game.resolve(request))) return "a scripted session (" + request + ")";
        if (ReleaseKey.current() == null) return "no release key in this build";
        return null;
    }

    private static Context context() {
        ReleaseVersion installed = ReleaseVersion.parse(AnnealVersion.full());
        String minecraft = net.minecraft.SharedConstants.getCurrentVersion().name();
        Path game = FabricLoader.getInstance().getGameDir();
        String off = offReason(installed);
        if (off == null && !ReleaseSignature.MINECRAFT.matcher(minecraft).matches()) off = "an unexpected Minecraft version name \"" + minecraft + "\"";
        if (off != null) LOG.info("Anneal update check off: {}", off);
        return new Context(installed, minecraft, game, off);
    }

    /** Offers from the kept list if today's check is done, else checks in the background. */
    private static void begin() {
        if (context.off() != null || !AnnealSettings.get().updateCheck) {
            settle(new Status(State.OFF, null));
            return;
        }
        kept = readKept();
        list = parse(kept.list());
        if (requested || !UpdatePolicy.due(kept.checked(), Instant.now()) && context.minecraft().equals(kept.minecraft())) {
            offer(list);
            SETTLED.countDown();
            return;
        }
        requested = true;
        status = new Status(State.CHECKING, null);
        var thread = new Thread(Updater::check, "Anneal update check");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        thread.start();
    }

    /** The background request. A failure keeps the list from the last successful check. */
    private static void check() {
        ReleaseList fresh = list;
        JsonObject freshJson = null;
        boolean answered = false;
        try {
            String text = UpdateHttp.text(listUri(context.minecraft()), UpdateHttp.userAgent(AnnealVersion.full()), ReleaseList.MAX_BYTES);
            fresh = text == null ? null : ReleaseList.parse(text);   // 404: no releases for this Minecraft version
            if (fresh != null && !fresh.skipped().isEmpty()) LOG.info("Anneal update list: skipped {}", fresh.skipped());
            freshJson = text == null ? null : JsonParser.parseString(text).getAsJsonObject();
            answered = true;
        } catch (ReleaseList.Unreadable e) {
            LOG.info("Anneal update list not readable ({}); trying again tomorrow", e.getMessage());
        } catch (Exception e) {
            LOG.info("Anneal update check failed ({}); trying again tomorrow", e.toString());
        } finally {
            synchronized (Updater.class) {
                if (answered) kept = new Kept(Instant.now(), context.minecraft(), freshJson, kept.toasted());
                saveKept();
            }
            settleCheck(fresh, answered);
        }
    }

    /** Offers from the new list, unless the player switched off or started an install meanwhile. */
    private static void settleCheck(ReleaseList fresh, boolean answered) {
        try {
            synchronized (Updater.class) {
                list = fresh;
                lastCheckFailed = !answered;
                var now = status.state();
                if (now == State.CHECKING || now == State.UP_TO_DATE || now == State.AVAILABLE || now == State.CHECK_FAILED) offer(fresh);
            }
        } catch (RuntimeException e) {
            LOG.warn("Anneal update check could not offer", e);
            synchronized (Updater.class) {
                lastCheckFailed = true;
                var now = status.state();
                if (now == State.CHECKING || now == State.UP_TO_DATE || now == State.AVAILABLE || now == State.CHECK_FAILED)
                    status = checkStatus(false, status.offer());
            }
        } finally {
            SETTLED.countDown();
        }
    }

    static Status checkStatus(boolean answered, ReleaseList.Entry offer) {
        return new Status(answered ? (offer == null ? State.UP_TO_DATE : State.AVAILABLE) : State.CHECK_FAILED, offer);
    }

    static URI listUri(String minecraft) {
        String base = dev.anneal.BuildProfile.DEVELOPMENT ? System.getProperty("anneal.updateList", LIST_BASE) : LIST_BASE;
        return URI.create(base + minecraft + ".json");
    }

    /** Chooses from the retained list. Automatic announcements wait for the main menu. */
    private static synchronized void offer(ReleaseList from) {
        if (!AnnealSettings.get().updateCheck) {
            status = new Status(State.OFF, null);
            return;
        }
        var choice = UpdatePolicy.choose(context.installed(), context.minecraft(), AnnealSettings.get().updatePreviews, from, ReleaseKey.current());
        if (!choice.passed().isEmpty()) LOG.info("Anneal update check passed over {}", choice.passed());
        var e = choice.offer();
        if (e == null) {
            if (announced != null) Notices.dismiss("update");
            announced = null;
            status = checkStatus(!lastCheckFailed, null);
            return;
        }
        status = checkStatus(!lastCheckFailed, e);
        if (announced != null && !e.version().text().equals(announced)) {
            Notices.dismiss("update");
            announced = null;
        }
        LOG.info("Anneal {} is available (running {})", e.version(), context.installed());
    }

    /** Called by the main-menu UI after loading finishes, never from the check's background thread. */
    public static synchronized void onMainMenu() {
        var s = status;
        if (!s.installable() || !AnnealSettings.get().updateCheck) return;
        var e = s.offer();
        if (e.version().text().equals(announced)) return;
        announced = e.version().text();
        // Each version gets one toast; later visits only list it in settings.
        boolean toast = !announced.equals(kept.toasted());
        String title = text("anneal.update.available", e.version().label());
        Notices.add(Notices.Level.INFO, "update", title, text("anneal.update.available.detail"),
            new Notices.Action(text("anneal.update.action"), Updater::install), toast);
        if (toast) {
            kept = new Kept(kept.checked(), kept.minecraft(), kept.list(), announced);
            saveKept();
        }
    }

    /** The Update action: downloads and installs the offer on a background thread. Does nothing while one runs. */
    public static synchronized void install() {
        var s = status;
        if (!s.installable() || net.minecraft.client.Minecraft.getInstance().level != null) return;
        var e = s.offer();
        status = new Status(State.DOWNLOADING, e);
        Notices.dismiss("update-failed");
        Notices.info("update-download", text("anneal.update.downloading", e.version().label()), "");
        var thread = new Thread(() -> download(e), "Anneal update download");
        thread.setDaemon(true);
        thread.start();
    }

    private static void download(ReleaseList.Entry e) {
        Path game = context.gameDir();
        try {
            var installed = UpdateInstaller.install(e, context.minecraft(), ReleaseKey.current(), currentJar(), game.resolve("anneal").resolve("updates"),
                UpdateHttp.userAgent(AnnealVersion.full()), null);
            LOG.info("Anneal {} installed as {}; it runs after a restart", e.version(), installed.jar());
            synchronized (Updater.class) {
                Notices.dismiss("update-download");
                Notices.dismiss("update");
                Notices.info("update-installed", text("anneal.update.installed", e.version().label()), text("anneal.update.installed.detail"));
                if (installed.restoreCleanupWarning() != null)
                    Notices.warn("update-restore-cleanup", text("anneal.update.restore.cleanup.title"),
                        text("anneal.update.restore.cleanup.body", installed.restoreCleanupWarning()));
                status = new Status(State.INSTALLED, e);
            }
        } catch (UpdateFailure f) {
            failed(e, f);
        } catch (InterruptedException x) {
            Thread.currentThread().interrupt();
            failed(e, new UpdateFailure(UpdateFailure.Problem.NETWORK, "interrupted"));
        } catch (RuntimeException | LinkageError x) {
            LOG.warn("Anneal update failed", x);
            failed(e, new UpdateFailure(UpdateFailure.Problem.WRITE_FAILED, x.toString()));
        } finally {
            synchronized (Updater.class) {
                // Whatever escaped above: never leave Update disabled for the rest of the session.
                if (status.state() == State.DOWNLOADING) status = new Status(State.FAILED, e);
            }
        }
    }

    /** The failure notice first, then the state: a new Update press only starts once both are in. */
    private static void failed(ReleaseList.Entry e, UpdateFailure f) {
        LOG.warn("Anneal update to {} failed: {}", e.version(), f.getMessage());
        String why = text(f.key(), f.detail());
        String detail = f.problem() == UpdateFailure.Problem.TWO_JARS ? why
            : why + " " + text("anneal.update.failed.kept", context.installed().label());
        synchronized (Updater.class) {
            Notices.dismiss("update-download");
            Notices.warn("update-failed", text("anneal.update.failed"), detail);
            status = new Status(State.FAILED, e);
        }
    }

    /** The jar Anneal was loaded from, or null when it was not loaded from a jar file (a development run). */
    static Path currentJar() {
        try {
            ModOrigin origin = FabricLoader.getInstance().getModContainer("anneal").orElseThrow().getOrigin();
            if (origin.getKind() != ModOrigin.Kind.PATH) return null;
            for (Path p : origin.getPaths())
                if (p.getFileName() != null && p.getFileName().toString().endsWith(".jar") && Files.isRegularFile(p)) return p;
        } catch (RuntimeException e) {
            // no file to replace
        }
        return null;
    }

    private static String text(String key, Object... args) {
        String t = Texts.get(key);
        return args.length == 0 ? t : String.format(java.util.Locale.ROOT, t, args);
    }

    private static void settle(Status s) {
        status = s;
        SETTLED.countDown();
    }

    // ------------------------------------------------------------------ anneal/update-check.json

    /**
     * When the list was last requested, for which Minecraft version, the list it returned (null: none), and the last
     * version announced with a toast.
     */
    private record Kept(Instant checked, String minecraft, JsonObject list, String toasted) {}

    private static Path keptFile() {
        return context.gameDir().resolve("anneal").resolve("update-check.json");
    }

    private static Kept readKept() {
        try {
            Path f = keptFile();
            if (!Files.isRegularFile(f)) return new Kept(null, null, null, null);
            JsonObject j = JsonParser.parseString(Files.readString(f, StandardCharsets.UTF_8)).getAsJsonObject();
            Instant checked = j.has("checked") ? Instant.parse(j.get("checked").getAsString()) : null;
            String minecraft = j.has("minecraft") ? j.get("minecraft").getAsString() : null;
            JsonObject list = j.has("list") && j.get("list").isJsonObject() ? j.getAsJsonObject("list") : null;
            String toasted = j.has("toasted") ? j.get("toasted").getAsString() : null;
            return new Kept(checked, minecraft, list, toasted);
        } catch (Exception e) {
            return new Kept(null, null, null, null);   // unreadable: check again
        }
    }

    private static synchronized void saveKept() {
        var j = new JsonObject();
        if (kept.checked() != null) j.addProperty("checked", kept.checked().toString());
        if (kept.minecraft() != null) j.addProperty("minecraft", kept.minecraft());
        if (kept.list() != null) j.add("list", kept.list());
        if (kept.toasted() != null) j.addProperty("toasted", kept.toasted());
        try {
            Path f = keptFile();
            Files.createDirectories(f.getParent());
            Path tmp = f.resolveSibling("update-check.json.tmp");
            Files.writeString(tmp, j.toString(), StandardCharsets.UTF_8);
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            LOG.info("Anneal could not save {}: {}", "anneal/update-check.json", e.toString());
        }
    }

    /** A kept list, or null when there is none or it no longer reads. */
    private static ReleaseList parse(JsonObject json) {
        try {
            return json == null ? null : ReleaseList.parse(json);
        } catch (ReleaseList.Unreadable e) {
            return null;
        }
    }
}
