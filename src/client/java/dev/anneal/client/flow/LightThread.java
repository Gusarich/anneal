package dev.anneal.client.flow;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.anneal.client.support.Notices;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.lighting.LevelLightEngine;

/**
 * Runs the client light engine on one worker. Each binding owns its mirror, notices and failure state.
 * Mutations keep their order; an ownership fence completes only after the preceding propagation.
 * A timeout or partially failed engine is never handed back for inline use.
 */
public final class LightThread {
    private static volatile boolean enabled = true;
    private static final LightWorkQueue<LevelLightEngine, Notice> WORKER = new LightWorkQueue<>(
        LevelLightEngine::runLightUpdates, () -> {});
    private static long noticesApplied, noticesMerged;
    private static final it.unimi.dsi.fastutil.longs.LongOpenHashSet DRAINED = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();

    private record Notice(LightWorkQueue.Session<LevelLightEngine, Notice> session,
        ClientChunkCache cache, LightLayer layer, SectionPos pos) {}

    private LightThread() {}

    public static void configure(JsonObject json) {
        boolean on = !dev.anneal.BuildProfile.DEVELOPMENT || !json.has("light_thread") || json.get("light_thread").getAsBoolean();
        on = on && dev.anneal.client.config.FeatureCatalog.allowEnable("light_thread");
        if (WORKER.current() == null) enabled = on;
        else applyEnabled(on);
    }

    public static boolean enabled() { return enabled; }
    public static boolean isWorkerThread() { return WORKER.isWorker(); }

    /** World changes retire the old binding without waiting on the render thread. */
    public static void worldChanged(net.minecraft.client.multiplayer.ClientLevel next) {
        var session = WORKER.current();
        if (session == null || next != null && next.getChunkSource().getLightEngine() == session.engine) return;
        WORKER.retire();
        DRAINED.clear();
    }

    /** Development comparisons may change ownership after completing preceding work. */
    public static void setEnabled(boolean on) {
        if (dev.anneal.BuildProfile.DEVELOPMENT) applyEnabled(on);
    }

    /** A failed or timed-out transition keeps worker ownership and raises the original failure. */
    private static void applyEnabled(boolean on) {
        on = on && dev.anneal.client.config.FeatureCatalog.allowEnable("light_thread");
        if (on == enabled) return;
        if (on) { enabled = true; return; }
        try {
            var completed = WORKER.disable();
            applyNotices(completed, true);
            enabled = false;
        } catch (RuntimeException | Error error) {
            transitionFailure(error);
            throw error;
        }
    }

    /** Waits for preceding calls and propagation. A never-bound worker is a no-op. */
    public static void flush() {
        try { WORKER.flush(); }
        catch (RuntimeException | Error error) {
            transitionFailure(error);
            throw error;
        }
    }

    public static void flushIfActive() {
        if (WORKER.current() != null) flush();
    }

    private static boolean ownerThread() { return RenderSystem.isOnRenderThread(); }

    private static LightWorkQueue.Session<LevelLightEngine, Notice> serves(LevelLightEngine engine) {
        if (engine == null || engine == LevelLightEngine.EMPTY || engine.getClass() != LevelLightEngine.class || WORKER.isWorker()) return null;
        if (!enabled || !ownerThread()) {
            WORKER.assertInlineAllowed(engine);
            return null;
        }
        var session = WORKER.current();
        if (session != null && session.engine == engine && !session.retired) {
            healthy(session);
            return session;
        }
        var level = Minecraft.getInstance().level;
        if (level == null || level.getChunkSource().getLightEngine() != engine) {
            WORKER.assertInlineAllowed(engine);
            return null;
        }
        try { return WORKER.bind(engine, () -> LightEngineAccess.columnsWithLightOn(engine)); }
        catch (RuntimeException | Error error) {
            transitionFailure(error);
            throw error;
        }
    }

    public static boolean defer(LevelLightEngine engine, Consumer<LevelLightEngine> action) {
        var session = serves(engine);
        if (session == null) return false;
        WORKER.submit(session, action, 0, 0);
        return true;
    }

    static boolean deferSourceFill(LevelLightEngine engine, Object chunk, Runnable fill) {
        var session = serves(engine);
        if (session == null) return false;
        return WORKER.submitSource(session, chunk, e -> fill.run(), false);
    }

    static boolean deferSourceUpdate(LevelLightEngine engine, Object chunk, Runnable update) {
        var current = WORKER.current();
        if (current == null || current.engine != engine) {
            WORKER.assertInlineAllowed(engine);
            return false;
        }
        var session = serves(engine);
        if (session == null) return false;
        return WORKER.submitSource(session, chunk, e -> update.run(), true);
    }

    static boolean sourceCheckCurrent(Object chunk, java.util.function.BooleanSupplier unchanged) {
        return WORKER.sourceCheck(WORKER.executing(), chunk, unchanged);
    }

    static int sourcePendingChunks() { return WORKER.sourceChunks(); }

    public static boolean deferEnable(LevelLightEngine engine, long column, boolean enable, Consumer<LevelLightEngine> action) {
        var session = serves(engine);
        if (session == null) return false;
        WORKER.submit(session, action, column, enable ? 1 : -1);
        return true;
    }

    public static boolean requestRun(LevelLightEngine engine) {
        var session = serves(engine);
        if (session == null) return false;
        WORKER.requestRun(session);
        return true;
    }

    public static Boolean lightOnInColumn(LevelLightEngine engine, long column) {
        if (WORKER.isWorker()) return null;
        var session = WORKER.current();
        if (!enabled || session == null || session.engine != engine) {
            WORKER.assertInlineAllowed(engine);
            return null;
        }
        healthy(session);
        return session.lightOn.contains(column);
    }

    public static boolean deferNotice(ClientChunkCache cache, LightLayer layer, SectionPos pos) {
        if (!WORKER.isWorker()) return false;
        return WORKER.deferNotice(new Notice(WORKER.executing(), cache, layer, pos));
    }

    /** The current world's failure is raised before any further section is compiled from that session. */
    public static void drainNotices() { applyNotices(WORKER.current(), false); }

    private static boolean currentWorld(LightWorkQueue.Session<LevelLightEngine, Notice> session) {
        if (session == null) return false;
        var level = Minecraft.getInstance().level;
        return level != null && level.getChunkSource().getLightEngine() == session.engine;
    }

    private static void applyNotices(LightWorkQueue.Session<LevelLightEngine, Notice> session, boolean detached) {
        if (session == null || !currentWorld(session) || session.retired && !detached) return;
        healthy(session);
        var cache = Minecraft.getInstance().level.getChunkSource();
        DRAINED.clear();
        Notice notice;
        while ((notice = session.notices.poll()) != null) {
            if (notice.session() != session || notice.cache() != cache) continue;
            if (!DRAINED.add(notice.pos().asLong())) { noticesMerged++; continue; }
            notice.cache().onLightUpdate(notice.layer(), notice.pos());
            noticesApplied++;
        }
    }

    private static void healthy(LightWorkQueue.Session<LevelLightEngine, Notice> session) {
        reportFailure(session);
        LightWorkQueue.healthy(session);
    }

    private static void reportFailure(LightWorkQueue.Session<LevelLightEngine, Notice> session) {
        if (!ownerThread() || session == null || session.failure == null || session.failureReported || !currentWorld(session)) return;
        session.failureReported = true;
        try { Notices.error("light-thread", "The light engine stopped", session.failure.toString()); }
        catch (RuntimeException | Error noticeError) { session.failure.addSuppressed(noticeError); }
    }

    private static void transitionFailure(Throwable error) {
        if (!ownerThread()) return;
        var session = WORKER.current();
        if (session != null && session.failure != null) { reportFailure(session); return; }
        if (!currentWorld(session)) return;
        try { Notices.error("light-thread-transition", "The light thread did not finish", error.toString()); }
        catch (RuntimeException | Error noticeError) { error.addSuppressed(noticeError); }
    }

    public static JsonObject diagnostics() {
        var o = new JsonObject();
        var session = WORKER.current();
        o.addProperty("enabled", enabled);
        o.addProperty("batches", WORKER.batches.get());
        o.addProperty("calls", WORKER.calls.get());
        o.addProperty("cancelled_calls", WORKER.cancelled.get());
        o.addProperty("failed_calls", WORKER.failedCalls.get());
        o.addProperty("busy_ms", WORKER.busyNanos.get() / 1_000_000);
        o.addProperty("max_batch_ms", WORKER.maxBatchNanos / 1e6);
        o.addProperty("pending", WORKER.pending.get());
        o.addProperty("notices_applied", noticesApplied);
        o.addProperty("notices_merged", noticesMerged);
        o.addProperty("failures", WORKER.failures.get());
        o.addProperty("light_on_columns", session == null ? 0 : session.lightOn.size());
        o.addProperty("generation", session == null ? 0 : session.generation);
        o.addProperty("failed", session != null && session.failure != null);
        o.addProperty("palette_read_retries",LightSourceRevision.readRetries());
        o.addProperty("palette_writer_waits",LightSourceRevision.writerWaits());
        LightSources.diagnostics(o);
        return o;
    }
}
