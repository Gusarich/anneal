package dev.anneal.client.support;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Everything the player should know about: a fallback, a feature that turned itself off, a feature this Mac or another mod
 * rules out, a failed start. Nothing in Anneal falls back silently: each case adds a notice here, the notice is logged,
 * shown once as a toast, listed on the settings' Status page, marked on the title-screen button and written into the
 * diagnostics report.
 *
 * <p>Thread-safe; {@link #early} works before Minecraft's classes load (the mixin plugin), later notices are shown by
 * {@link dev.anneal.client.ui.AnnealUi} on the render thread.
 */
public final class Notices {
    public enum Level { INFO, WARNING, ERROR }

    /** A button the Status page shows for a notice: its label, and what it does (on the render thread). */
    public record Action(String label, Runnable run) {}

    /**
     * {@code id} groups repeats of the same problem: a repeat updates the count and the detail, it is not shown again.
     * {@code action} is null for a notice the player only reads.
     */
    public record Notice(Level level, String id, String title, String detail, Instant first, Instant last, int count, boolean toastShown,
                         Action action) {
        Notice repeat(String newDetail, Action newAction) {
            return new Notice(level, id, title, newDetail, first, Instant.now(), count + 1, toastShown, newAction);
        }
        Notice shown() { return new Notice(level, id, title, detail, first, last, count, true, action); }
    }

    private static final Map<String, Notice> NOTICES = new LinkedHashMap<>();
    private static volatile Runnable listener;
    private static final int MAX = 200;

    private Notices() {}

    /** Adds or repeats a notice before the game is up (no logging framework, no toast yet). */
    public static void early(Level level, String id, String title, String detail) {
        put(level, id, title, detail, null, true);
    }

    /** Adds or repeats a notice: logged at WARN (INFO for info), toasted once, listed on the Status page. */
    public static void add(Level level, String id, String title, String detail) {
        add(level, id, title, detail, null);
    }

    /** As {@link #add(Level, String, String, String)}, with a button on the Status page. */
    public static void add(Level level, String id, String title, String detail, Action action) {
        add(level, id, title, detail, action, true);
    }

    /** As above; {@code toast} false lists the notice on the Status page without a toast (one the player already saw). */
    public static void add(Level level, String id, String title, String detail, Action action, boolean toast) {
        boolean fresh = put(level, id, title, detail, action, toast);
        var log = org.slf4j.LoggerFactory.getLogger("anneal");
        String line = "Anneal notice [" + id + "] " + title + (detail == null || detail.isEmpty() ? "" : ": " + detail);
        if (level == Level.INFO) log.info(line);
        else if (level == Level.WARNING) log.warn(line);
        else log.error(line);
        Runnable l = listener;
        if (fresh && toast && l != null) l.run();
    }

    public static void warn(String id, String title, String detail) { add(Level.WARNING, id, title, detail); }
    public static void error(String id, String title, String detail) { add(Level.ERROR, id, title, detail); }
    public static void info(String id, String title, String detail) { add(Level.INFO, id, title, detail); }

    private static synchronized boolean put(Level level, String id, String title, String detail, Action action, boolean toast) {
        Notice old = NOTICES.get(id);
        if (old != null) {
            NOTICES.put(id, old.repeat(detail, action));
            return false;
        }
        if (NOTICES.size() >= MAX) return false;
        Instant now = Instant.now();
        NOTICES.put(id, new Notice(level, id, title, detail == null ? "" : detail, now, now, 1, !toast, action));
        return true;
    }

    public static synchronized List<Notice> all() { return List.copyOf(NOTICES.values()); }

    /** Warnings and errors (what the title-screen button marks). */
    public static synchronized int problems() {
        int n = 0;
        for (Notice x : NOTICES.values()) if (x.level() != Level.INFO) n++;
        return n;
    }

    public static synchronized boolean hasUnshown() {
        for (Notice n : NOTICES.values()) if (!n.toastShown()) return true;
        return false;
    }

    /** Notices not yet toasted; marks them toasted. */
    public static synchronized List<Notice> takeUnshown() {
        return takeUnshown(n -> true);
    }

    /** Leave deferred notices unshown so they can be presented at the right time. */
    public static synchronized List<Notice> takeUnshown(java.util.function.Predicate<Notice> allowed) {
        var out = new ArrayList<Notice>();
        for (var e : NOTICES.entrySet()) {
            if (e.getValue().toastShown() || !allowed.test(e.getValue())) continue;
            out.add(e.getValue());
            e.setValue(e.getValue().shown());
        }
        return out;
    }

    public static synchronized void dismiss(String id) { NOTICES.remove(id); }

    /** Called (on any thread) when a new notice arrives. */
    public static void onNew(Runnable r) { listener = r; }
}
