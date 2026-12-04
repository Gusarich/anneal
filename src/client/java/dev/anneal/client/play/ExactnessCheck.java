package dev.anneal.client.play;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.NativeImage;
import dev.anneal.client.AnnealClient;
import dev.anneal.client.fast.FastPaths;
import dev.anneal.client.metal.FaceSkip;
import dev.anneal.client.metal.MetalMetrics;
import dev.anneal.client.metal.OcclusionCulling;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.network.chat.Component;

/**
 * Developer-only repeated image comparison for rendering features.
 *
 * <p>Freezes a singleplayer world, hides the HUD and captures each feature in ABBA BAAB
 * order. A pixel differs only if every capture agrees within each setting and the two
 * settings disagree. Unstable pixels are reported separately. Excessive noise makes the
 * result inconclusive.
 *
 * <p>Saves images and masks under {@code anneal/verify/<time>/}. The player must remain
 * still. Waits allow chunk fade-in and section rebuilds to finish. Each feature returns to
 * its original state after the check. Capture coordination runs on the render thread.
 */
public final class ExactnessCheck {
    /** A switchable feature whose rendering must be pixel-identical on and off. {@code save} returns a restorer. */
    private record Feature(String name, BooleanSupplier available, Supplier<Runnable> save, Consumer<Boolean> set, Supplier<String> detail,
                           int settleTicks) {
        /** Features whose switch rebuilds every section (allChanged): their captures wait for the rebuild to finish. */
        boolean remeshes() { return settleTicks >= REMESH_SETTLE_TICKS; }
        Feature(String name, BooleanSupplier available, Supplier<Runnable> save, Consumer<Boolean> set) {
            this(name, available, save, set, () -> "", SETTLE_TICKS);
        }
        Feature(String name, BooleanSupplier available, Supplier<Runnable> save, Consumer<Boolean> set, Supplier<String> detail) {
            this(name, available, save, set, detail, SETTLE_TICKS);
        }
    }

    private static final Map<String, Feature> FEATURES = new LinkedHashMap<>();
    static {
        // The A/A control: nothing switched; its consistent count is the floor of the batch (runs first).
        FEATURES.put("control", new Feature("control", () -> true, () -> () -> { }, on -> { }, () -> "A/A: nothing switched"));
        FEATURES.put("drawcache", new Feature("drawcache", () -> true,
                () -> { boolean was = MetalMetrics.terrainDrawCache(); return () -> MetalMetrics.setTerrainDrawCache(was); },
                MetalMetrics::setTerrainDrawCache));
        FEATURES.put("fast", new Feature("fast", () -> FastPaths.SUPPORTED,
                () -> { boolean was = FastPaths.model; return () -> FastPaths.set("all", was); }, on -> FastPaths.set("all", on)));
        FEATURES.put("faceskip", new Feature("faceskip", FaceSkip::enabled,
                () -> { boolean was = FaceSkip.active(); return () -> FaceSkip.setActive(was); }, FaceSkip::setActive));
        FEATURES.put("occlusion", new Feature("occlusion", () -> OcclusionCulling.available(),
                () -> { var was = OcclusionCulling.mode(); return () -> OcclusionCulling.setMode(was); },
                on -> OcclusionCulling.setMode(on ? OcclusionCulling.Mode.CULL : OcclusionCulling.Mode.OFF),
                OcclusionCulling::lastFrameSummary));
        FEATURES.put("flatprep", new Feature("flatprep", () -> true,
                () -> { boolean was = dev.anneal.client.metal.SectionTable.enabled(); return () -> dev.anneal.client.metal.SectionTable.setEnabled(was); },
                dev.anneal.client.metal.SectionTable::setEnabled));
        // Group eviction vs the 512-frame reset of groups and flat records: bookkeeping only, so identical.
        FEATURES.put("prepare_evict_groups", new Feature("prepare_evict_groups", () -> true,
                () -> { boolean was = MetalMetrics.prepareEvictGroups(); return () -> MetalMetrics.setPrepareEvictGroups(was); }, MetalMetrics::setPrepareEvictGroups));
        FEATURES.put("lightthread", new Feature("lightthread", () -> true,
                () -> { boolean was = dev.anneal.client.flow.LightThread.enabled(); return () -> dev.anneal.client.flow.LightThread.setEnabled(was); },
                dev.anneal.client.flow.LightThread::setEnabled));
        FEATURES.put("fold_clears", new Feature("fold_clears", () -> true,
                () -> { boolean was = MetalMetrics.foldClears(); return () -> MetalMetrics.setFoldClears(was); }, MetalMetrics::setFoldClears));
        FEATURES.put("buffer_renaming", new Feature("buffer_renaming", () -> true,
                () -> { boolean was = MetalMetrics.bufferRenaming(); return () -> MetalMetrics.setBufferRenaming(was); }, MetalMetrics::setBufferRenaming));
        FEATURES.put("clear_views", new Feature("clear_views", () -> true,
                () -> { boolean was = MetalMetrics.cacheClearViews(); return () -> MetalMetrics.setCacheClearViews(was); }, MetalMetrics::setCacheClearViews));
        FEATURES.put("light_sources", new Feature("light_sources", dev.anneal.client.flow.LightThread::enabled,
                () -> { boolean was = dev.anneal.client.flow.LightSources.enabled(); return () -> dev.anneal.client.flow.LightSources.setEnabled(was); },
                dev.anneal.client.flow.LightSources::setEnabled));
        FEATURES.put("elide_empty_passes", new Feature("elide_empty_passes", () -> true,
                () -> { boolean was = MetalMetrics.elideEmptyPasses(); return () -> MetalMetrics.setElideEmptyPasses(was); }, MetalMetrics::setElideEmptyPasses));
        // Terrain uploads written by the CPU into quarantined heap ranges vs blits (exact; a static view uploads little).
        // Weather and world-border meshes renamed vs blitted (exact; vacuous in clear weather).
        // Face lists built on the helper thread vs the render thread (same pure function; exact).
        // Exact scheduling and refactor switches (identical pixels expected; the check is the evidence).
        FEATURES.put("compile_queue_nolock", new Feature("compile_queue_nolock", () -> true,
                () -> { boolean was = dev.anneal.client.flow.CompileQueueInbox.enabled(); return () -> dev.anneal.client.flow.CompileQueueInbox.setEnabled(was); },
                dev.anneal.client.flow.CompileQueueInbox::setEnabled));
        // Empty sign lines skipped vs measured and submitted; the detail counts skipped lines (a pass without any is vacuous).
        FEATURES.put("sign_lines", new Feature("sign_lines", () -> true,
                () -> { boolean was = dev.anneal.client.blockentity.SignLines.enabled(); return () -> dev.anneal.client.blockentity.SignLines.setEnabled(was); },
                dev.anneal.client.blockentity.SignLines::setEnabled, dev.anneal.client.blockentity.SignLines::summary));
        // Glowing sign lines' outline layouts kept vs laid out per frame; the detail counts outline hits.
        FEATURES.put("outline_memo", new Feature("outline_memo", () -> true,
                () -> { boolean was = dev.anneal.client.text.OutlineMemo.enabled(); return () -> dev.anneal.client.text.OutlineMemo.setEnabled(was); },
                dev.anneal.client.text.OutlineMemo::setEnabled, dev.anneal.client.text.OutlineMemo::summary));
        // Name tags: the memoized display-name instance, its width and the upside-down string vs fresh ones.
        FEATURES.put("nametag_memo", new Feature("nametag_memo", () -> true,
                () -> { boolean was = dev.anneal.client.text.NameTagMemo.enabled(); return () -> dev.anneal.client.text.NameTagMemo.setEnabled(was); },
                dev.anneal.client.text.NameTagMemo::setEnabled, dev.anneal.client.text.NameTagMemo::summary));
        // Repeated draw state skipped below PassRecorder and in RenderPearl's same-pipeline re-apply (exact: identical state at every draw).
        FEATURES.put("encode_filter", new Feature("encode_filter", () -> true,
                () -> { boolean was = dev.anneal.client.metal.EncodeFilter.enabled(); return () -> dev.anneal.client.metal.EncodeFilter.setEnabled(was); },
                dev.anneal.client.metal.EncodeFilter::setEnabled, dev.anneal.client.metal.EncodeFilter::summary));
        FEATURES.put("face_decisions", new Feature("face_decisions", dev.anneal.client.metal.FaceSkip::enabled,
                () -> { boolean was = dev.anneal.client.metal.FaceDecisions.enabled(); return () -> dev.anneal.client.metal.FaceDecisions.setEnabled(was); }, dev.anneal.client.metal.FaceDecisions::setEnabled));
        FEATURES.put("face_skip_worker", new Feature("face_skip_worker", dev.anneal.client.metal.FaceSkip::enabled,
                () -> { boolean was = dev.anneal.client.metal.FaceListWorker.enabled(); return () -> dev.anneal.client.metal.FaceListWorker.setEnabled(was); }, dev.anneal.client.metal.FaceListWorker::setEnabled));
        // Face-skip arena lists written by the CPU into quarantined ranges vs blits (exact).
        FEATURES.put("direct_arena_uploads", new Feature("direct_arena_uploads", dev.anneal.client.metal.FaceSkip::enabled,
                () -> { boolean was = dev.anneal.client.metal.DirectUploads.arenaEnabled(); return () -> dev.anneal.client.metal.DirectUploads.setArenaEnabled(was); }, dev.anneal.client.metal.DirectUploads::setArenaEnabled));
        FEATURES.put("flat_translucent", new Feature("flat_translucent", () -> MetalMetrics.isNativeBackend(),
                () -> { boolean was = dev.anneal.client.metal.SectionTable.flatTranslucent(); return () -> dev.anneal.client.metal.SectionTable.setFlatTranslucent(was); }, dev.anneal.client.metal.SectionTable::setFlatTranslucent));
        FEATURES.put("be_filter", new Feature("be_filter", () -> true,
                () -> { boolean was = dev.anneal.client.metal.VisibleSections.beFilter(); return () -> dev.anneal.client.metal.VisibleSections.setBeFilter(was); }, dev.anneal.client.metal.VisibleSections::setBeFilter));
        FEATURES.put("dense_walk", new Feature("dense_walk", () -> MetalMetrics.isNativeBackend(),
                () -> { boolean was = dev.anneal.client.metal.VisibleSections.denseWalk(); return () -> dev.anneal.client.metal.VisibleSections.setDenseWalk(was); }, dev.anneal.client.metal.VisibleSections::setDenseWalk));
        FEATURES.put("vertex_renaming", new Feature("vertex_renaming", () -> MetalMetrics.isNativeBackend(),
                () -> { boolean was = MetalMetrics.vertexRenaming(); return () -> MetalMetrics.setVertexRenaming(was); }, MetalMetrics::setVertexRenaming));
        FEATURES.put("direct_uploads", new Feature("direct_uploads", () -> MetalMetrics.isNativeBackend(),
                () -> { boolean was = dev.anneal.client.metal.DirectUploads.enabled(); return () -> dev.anneal.client.metal.DirectUploads.setEnabled(was); }, dev.anneal.client.metal.DirectUploads::setEnabled));
        // GPU-encoded ICBs vs the per-draw loop: the same commands in the same order, so identical.
        FEATURES.put("icb", new Feature("icb", MetalMetrics::gpuIndexedIcbPath,
                () -> { var was = dev.anneal.client.metal.IcbMode.mode(); return () -> dev.anneal.client.metal.IcbMode.setMode(was); },
                on -> dev.anneal.client.metal.IcbMode.setMode(on ? dev.anneal.client.metal.IcbMode.Mode.ON : dev.anneal.client.metal.IcbMode.Mode.OFF)));
        // Single-quad particles through the light table, layer memo, reused rotation and direct quad writer vs vanilla's path.
        // /tick freeze stops particle ticks, so both settings draw the same particles; the detail shows how many were drawn
        // fast (zero particles = a vacuous pass: verify where particles are on screen, e.g. the particle scene).
        FEATURES.put("particle_fast", new Feature("particle_fast", () -> true,
                () -> { boolean was = dev.anneal.client.particle.ParticleFast.enabled(); return () -> dev.anneal.client.particle.ParticleFast.setEnabled(was); },
                dev.anneal.client.particle.ParticleFast::setEnabled, dev.anneal.client.particle.ParticleFast::summary));
        // leak_watch has no rendering path (it reads size counters once a second): the check shows the switch leaves frames
        // alone; the detail line carries its gauges, minutes and alarms.
        FEATURES.put("leak_watch", new Feature("leak_watch", () -> true,
                () -> { boolean was = LeakWatch.enabled(); return () -> LeakWatch.setEnabled(was); },
                LeakWatch::setEnabled, LeakWatch::summary));
        // visgraph_fast: the same visibility sets from the fast flood as from vanilla's, so the occlusion graph draws the same
        // sections (PASS). The switch acts at the next compiles, so each capture remeshes every section first; the detail
        // line shows floods really ran fast (resolves, rows/cells/cache hits) and the self-check's counts.
        FEATURES.put("visgraph_fast", new Feature("visgraph_fast", () -> true,
                () -> { boolean was = dev.anneal.client.flow.VisGraphFast.enabled();
                        return () -> { dev.anneal.client.flow.VisGraphFast.setEnabled(was); Minecraft.getInstance().levelExtractor.allChanged(); }; },
                on -> { dev.anneal.client.flow.VisGraphFast.setEnabled(on); Minecraft.getInstance().levelExtractor.allChanged(); },
                dev.anneal.client.flow.VisGraphFast::summary, 200));
    }



    private enum Phase { IDLE, FREEZE, SETTLE, CAPTURE, COMPARE }

    private static final int SETTLE_TICKS = 30; // 1.5 s: chunk fade-in runs on real time; face lists build over frames
    /** Remeshing switches wait for a quiet compile queue and completed fade-in, bounded by the rebuild timeout. */
    static final int REMESH_SETTLE_TICKS = 200, REBUILD_QUIET_TICKS = 20, REBUILD_MAX_TICKS = 1200;
    /** The current capture's rebuild wait: consecutive empty-queue ticks, ticks waited, and over the check the most. */
    private static int quietTicks, rebuildTicks, rebuildMaxTicks, rebuildTimeouts;
    /** The current capture follows a switch (the rebuild wait applies only then). */
    private static boolean switched;
    /** ABBA BAAB: equal mean capture index per setting, no setting tied to a capture parity. */
    static final boolean[] SEQUENCE = {false, true, true, false, true, false, false, true};
    /** Ticks between two captures of the same setting. */
    static final int SAME_GAP_TICKS = 6;
    /** The A/A control's consistent count in this batch (-1: no control ran). */
    private static long floor = -1;
    /** Light flicker and atlas animation pinned for the check. */
    private static VerifyPins.Pin pin;
    /** One JSON verdict per result line (the verify event's results). */
    private static final List<JsonObject> verdicts = new ArrayList<>();
    /** More flickering pixels than this fraction of the image makes a check inconclusive. */
    private static final double MAX_FLICKER = 0.001;

    private static Phase phase = Phase.IDLE;
    private static final ArrayDeque<Feature> queue = new ArrayDeque<>();
    private static final List<String> results = new ArrayList<>();
    private static Feature current;
    private static Runnable restoreCurrent;
    private static String detail = "";
    /** Pixel classification and image saving run off the game tick (they took 20+ ms per check). */
    private static java.util.concurrent.CompletableFuture<String> comparison;
    private static boolean hudWasHidden;
    /** The check sent {@code tick freeze} itself (a guided-test step may already have frozen the world). */
    private static boolean frozeWorld;
    private static volatile boolean captureDone;
    private static int waitTicks, step;
    private static final NativeImage[] images = new NativeImage[SEQUENCE.length];
    private static Path outDir;
    /** Non-null during {@code /anneal verify capture <tag>}: {@value #CAPTURE_SHOTS} captures into {@code anneal/captures/<tag>/}. */
    private static String captureTag;
    private static final int CAPTURE_SHOTS = 2, CAPTURE_SETTLE_TICKS = 40, CAPTURE_GAP_TICKS = 10;

    private ExactnessCheck() {}

    public static boolean active() {
        return phase != Phase.IDLE;
    }

    public static String featureNames() {
        return String.join(", ", FEATURES.keySet());
    }

    /** Starts a check; returns a message for the player. */
    public static String start(List<String> names) {
        var mc = Minecraft.getInstance();
        if (phase != Phase.IDLE) return "An Anneal verification is already running.";
        if (mc.level == null || mc.player == null || !mc.hasSingleplayerServer())
            return "Anneal verify needs a singleplayer world with cheats (it freezes the world).";
        queue.clear();
        results.clear();
        verdicts.clear();
        floor = -1;
        current = null;
        restoreCurrent = null;
        var selected = new ArrayList<>(names.isEmpty() ? new ArrayList<>(FEATURES.keySet()) : names);
        // The A/A control measures this pose's floor first, unless the selection is the control alone or names it.
        boolean other = selected.stream().anyMatch(n -> !n.equalsIgnoreCase("control"));
        if (other && selected.stream().noneMatch(n -> n.equalsIgnoreCase("control"))) selected.add(0, "control");
        for (String name : selected) {
            Feature f = FEATURES.get(name.toLowerCase(Locale.ROOT));
            if (f == null) return "Unknown feature '" + name + "'. Features: " + featureNames();
            if (f.available().getAsBoolean()) queue.add(f);
            else {
                results.add(f.name() + ": not available in this launch");
                var v = new JsonObject();
                v.addProperty("feature", f.name());
                v.addProperty("status", "N/A");
                v.addProperty("raw", f.name() + ": not available in this launch");
                verdicts.add(v);
            }
        }
        if (queue.isEmpty()) return "Nothing to verify: " + String.join("; ", results);
        captureTag = null;
        outDir = mc.gameDirectory.toPath().resolve("anneal/verify").resolve(Instant.now().toString().replace(':', '-'));
        freezeAndHold(mc, "Anneal is checking pixels: don't move or touch the mouse");
        return "Anneal verify started (" + queue.size() + " check" + (queue.size() == 1 ? "" : "s") + ", about "
                + Math.round(queue.size() * checkTicks(SETTLE_TICKS) / 20.0 + 2) + " s). Don't move until it reports.";
    }

    /**
     * {@code /anneal verify capture <tag>} and the guided-test step key {@code capture}: freezes the world, hides the
     * HUD, takes {@value #CAPTURE_SHOTS} captures a few ticks apart and writes them with the pose and effective options
     * to {@code anneal/captures/<tag>/} (numbered after any captures already there). Repeating the same pose in another
     * launch under another tag gives the cross-launch pair for {@code scripts/image_diff.py stable --a <tagA> --b <tagB>}:
     * launch-only options cannot be switched inside one launch, so this is their exactness check.
     */
    public static String capture(String tag) {
        var mc = Minecraft.getInstance();
        if (phase != Phase.IDLE) return "An Anneal verification is already running.";
        if (tag == null || !tag.matches("[A-Za-z0-9_.-]{1,64}") || tag.contains(".."))
            return "Capture tags use 1-64 letters, digits, '.', '-' or '_'.";
        if (mc.level == null || mc.player == null || !mc.hasSingleplayerServer())
            return "Anneal verify capture needs a singleplayer world with cheats (it freezes the world).";
        queue.clear();
        results.clear();
        current = null;
        restoreCurrent = null;
        captureTag = tag;
        outDir = mc.gameDirectory.toPath().resolve("anneal/captures").resolve(tag);
        freezeAndHold(mc, "Anneal is capturing the view: don't move or touch the mouse");
        return "Anneal capture '" + tag + "' started (about " + Math.round((40 + CAPTURE_SETTLE_TICKS + CAPTURE_SHOTS * (CAPTURE_GAP_TICKS + 4)) / 20.0)
                + " s). Don't move until it reports.";
    }

    /** Ticks of one check: a settle after each change of setting, the short gap otherwise, ~4 ticks per capture. */
    static int checkTicks(int settle) {
        int t = 0;
        for (int k = 0; k < SEQUENCE.length; k++) t += (k == 0 || SEQUENCE[k] != SEQUENCE[k - 1] ? settle : SAME_GAP_TICKS) + 4;
        return t;
    }

    private static void freezeAndHold(Minecraft mc, String subtitle) {
        if (pin == null) pin = VerifyPins.pin(mc);
        hudWasHidden = mc.gui.hud.isHidden();
        frozeWorld = !mc.level.tickRateManager().isFrozen() && !TestState.worldFrozenByPlan();
        if (frozeWorld) mc.player.connection.sendCommand("tick freeze");
        // The title is part of the HUD: show it first, hide the HUD once it has been read.
        title(mc, "Hold still", subtitle);
        phase = Phase.FREEZE;
        waitTicks = 40;
    }

    /** End of every client tick. */
    public static void tick(Minecraft mc) {
        if (phase == Phase.IDLE) return;
        if (mc.level == null || mc.player == null) {
            abort("left the world");
            return;
        }
        mc.getFramerateLimitTracker().onInputReceived(); // holding still must not trigger vanilla's 30 FPS inactivity cap
        if (waitTicks > 0) {
            waitTicks--;
            return;
        }
        switch (phase) {
            case FREEZE -> {
                if (!mc.gui.hud.isHidden()) mc.gui.hud.toggle();
                if (captureTag != null) {
                    step = 0;
                    phase = Phase.SETTLE;
                    waitTicks = CAPTURE_SETTLE_TICKS;
                } else next(mc);
            }
            case SETTLE -> {
                if (captureTag == null && switched && current != null && current.remeshes() && rebuilding(mc)) return;
                switched = false;
                phase = Phase.CAPTURE;
                captureDone = false;
                int slot = step;
                Screenshot.takeScreenshot(mc.gameRenderer.mainRenderTarget(), image -> {
                    images[slot] = image;
                    captureDone = true;
                });
            }
            case CAPTURE -> {
                if (!captureDone) return;
                step++;
                if (captureTag != null) {
                    if (step < CAPTURE_SHOTS) {
                        phase = Phase.SETTLE;
                        waitTicks = CAPTURE_GAP_TICKS;
                    } else {
                        String tag = captureTag;
                        JsonObject meta = captureMeta(mc, tag);
                        comparison = java.util.concurrent.CompletableFuture.supplyAsync(() -> writeCapture(tag, meta));
                        phase = Phase.COMPARE;
                    }
                    return;
                }
                if (step < SEQUENCE.length) {
                    phase = Phase.SETTLE;
                    if (SEQUENCE[step] == SEQUENCE[step - 1]) waitTicks = SAME_GAP_TICKS;
                    else {
                        current.set().accept(SEQUENCE[step]);
                        waitTicks = current.settleTicks();
                        startRebuildWait();
                    }
                } else {
                    detail = current.detail().get();
                    if (current.remeshes()) {
                        detail = (detail.isEmpty() ? "" : detail + "; ") + "rebuild wait up to " + rebuildMaxTicks + " ticks"
                                + (rebuildTimeouts > 0 ? ", " + rebuildTimeouts + " capture(s) taken before the rebuild finished" : "");
                    }
                    restoreCurrent.run();
                    restoreCurrent = null;
                    String name = current.name(), extra = detail;
                    comparison = java.util.concurrent.CompletableFuture.supplyAsync(() -> compare(name, extra));
                    phase = Phase.COMPARE;
                }
            }
            case COMPARE -> {
                if (!comparison.isDone()) return;
                results.add(comparison.join());
                if (lastVerdict != null) {
                    verdicts.add(lastVerdict);
                    if ("control".equals(lastVerdict.get("feature").getAsString()) && lastVerdict.has("differ")) floor = lastVerdict.get("differ").getAsLong();
                    lastVerdict = null;
                }
                comparison = null;
                for (int k = 0; k < images.length; k++) {
                    if (images[k] != null) images[k].close();
                    images[k] = null;
                }
                if (captureTag != null) finishCapture(mc);
                else next(mc);
            }
            default -> {}
        }
    }

    /** Pose, view and options of a capture (render thread). */
    private static JsonObject captureMeta(Minecraft mc, String tag) {
        var o = new JsonObject();
        o.addProperty("tag", tag);
        o.addProperty("time", Instant.now().toString());
        o.addProperty("session", PlayRecorder.sessionName());
        var p = mc.player;
        var pose = new JsonObject();
        pose.addProperty("x", p.getX());
        pose.addProperty("y", p.getY());
        pose.addProperty("z", p.getZ());
        pose.addProperty("yaw", p.getYRot());
        pose.addProperty("pitch", p.getXRot());
        pose.addProperty("dimension", mc.level.dimension().identifier().toString());
        o.add("pose", pose);
        var view = new JsonObject();
        view.addProperty("width", mc.getWindow().getWidth());
        view.addProperty("height", mc.getWindow().getHeight());
        view.addProperty("render_distance", mc.options.renderDistance().get());
        view.addProperty("fov", mc.options.fov().get());
        view.addProperty("gui_scale", mc.options.guiScale().get());
        view.addProperty("day_time", mc.level.getOverworldClockTime());
        view.addProperty("backend", dev.anneal.client.metal.MetalPresent.active() ? "anneal" : "other");
        o.add("view", view);
        try {
            o.add("options", dev.anneal.client.metal.MetalBackend.effectiveOptions.deepCopy());
        } catch (RuntimeException | LinkageError e) {
            o.addProperty("options_error", e.toString());
        }
        return o;
    }

    /** Writes the captures and their metadata (worker thread); returns the chat line. */
    private static String writeCapture(String tag, JsonObject meta) {
        try {
            Files.createDirectories(outDir);
            int first = 1;
            try (var listing = Files.list(outDir)) {
                first += (int) listing.filter(f -> f.getFileName().toString().matches("\\d{3}\\.png")).count();
            }
            var shots = new com.google.gson.JsonArray();
            for (int k = 0; k < CAPTURE_SHOTS; k++) {
                String file = String.format(Locale.ROOT, "%03d.png", first + k);
                images[k].writeToFile(outDir.resolve(file));
                shots.add(file);
            }
            meta.add("shots", shots);
            meta.addProperty("dir", outDir.toString());
            Files.writeString(outDir.resolve(String.format(Locale.ROOT, "%03d.json", first)), meta.toString());
            return "capture " + tag + ": " + CAPTURE_SHOTS + " images saved to " + outDir;
        } catch (Exception e) {
            AnnealClient.LOGGER.warn("Anneal capture could not save images", e);
            return "capture " + tag + ": saving failed (" + e + ")";
        }
    }

    private static void finishCapture(Minecraft mc) {
        phase = Phase.IDLE;
        String tag = captureTag;
        captureTag = null;
        restore(mc);
        String line = results.isEmpty() ? "capture " + tag + ": nothing saved" : results.get(0);
        boolean ok = !line.contains("failed");
        mc.gui.hud.getChat().addClientSystemMessage(Component.literal("Anneal " + line).withStyle(ok ? ChatFormatting.GREEN : ChatFormatting.RED));
        AnnealClient.LOGGER.info("Anneal {}", line);
        title(mc, "Done", "Anneal capture finished");
        var event = new JsonObject();
        event.addProperty("tag", tag);
        event.addProperty("dir", outDir.toString());
        event.addProperty("ok", ok);
        event.addProperty("result", line);
        PlayRecorder.setting("capture", event.toString());
    }

    private static void next(Minecraft mc) {
        current = queue.poll();
        if (current == null) {
            finish(mc);
            return;
        }
        restoreCurrent = current.save().get();
        step = 0;
        current.set().accept(SEQUENCE[0]);
        phase = Phase.SETTLE;
        waitTicks = current.settleTicks();
        rebuildMaxTicks = 0;
        rebuildTimeouts = 0;
        startRebuildWait();
    }

    private static void startRebuildWait() {
        switched = true;
        quietTicks = 0;
        rebuildTicks = 0;
    }

    /**
     * After a remeshing switch's settle: true while the rebuild is still running (the compile queue has not stayed empty
     * for {@link #REBUILD_QUIET_TICKS}, or the fade-in after it has not passed). Gives up after {@link #REBUILD_MAX_TICKS}.
     */
    private static boolean rebuilding(Minecraft mc) {
        if (rebuildTicks >= REBUILD_MAX_TICKS) {
            rebuildTimeouts++;
            return false;
        }
        var dispatcher = mc.levelRenderer.sectionRenderDispatcher();
        int queued = dispatcher == null ? 0 : dispatcher.getCompileQueueSize();
        if (queued > 0) quietTicks = 0;
        else if (quietTicks < REBUILD_QUIET_TICKS && ++quietTicks == REBUILD_QUIET_TICKS) {
            waitTicks = SETTLE_TICKS;   // fade-in after the last section arrived
            rebuildTicks += SETTLE_TICKS + 1;
            rebuildMaxTicks = Math.max(rebuildMaxTicks, rebuildTicks);
            return true;
        }
        if (quietTicks >= REBUILD_QUIET_TICKS) return false;
        rebuildTicks++;
        rebuildMaxTicks = Math.max(rebuildMaxTicks, rebuildTicks);
        return true;
    }

    /** The verdict of the comparison that just ran (worker thread writes, render thread reads after join). */
    private static volatile JsonObject lastVerdict;

    /** Classifies the eight captures against the batch floor and saves images unless identical (worker thread). */
    private static String compare(String name, String detail) {
        long batchFloor = name.equals("control") ? -1 : floor;
        try {
            int w = images[0].getWidth(), h = images[0].getHeight();
            for (NativeImage image : images)
                if (image.getWidth() != w || image.getHeight() != h) return name + ": captures of different sizes; inconclusive";
            VerifyClassifier.Pixels px = (k, x, y) -> images[k].getPixel(x, y);
            var r = VerifyClassifier.classify(px, w, h, SEQUENCE, batchFloor, MAX_FLICKER, null);
            String pixels = String.format(Locale.ROOT, "%,d", r.pixels());
            String extra = (r.flicker() == 0 ? "" : String.format(Locale.ROOT, "; %,d flickering pixels ignored", r.flicker()))
                    + (detail.isEmpty() ? "" : "; " + detail);
            String numbers = String.format(Locale.ROOT, "max Δ %d, largest %d px, floor %d", r.maxDelta(), r.largestComponent(), r.floor());
            String line = switch (r.status()) {
                case VerifyClassifier.INCONCLUSIVE -> name + ": scene not static (" + String.format(Locale.ROOT, "%,d", r.flicker())
                        + " pixels changed between captures of the same setting); inconclusive";
                case VerifyClassifier.PASS -> name + ": identical (" + pixels + " pixels" + extra + ")";
                case VerifyClassifier.NOISE -> name + ": " + r.consistent() + " of " + pixels + " pixels differ within the A/A floor (" + numbers + ")" + extra;
                case VerifyClassifier.SMALL -> name + ": " + r.consistent() + " of " + pixels + " pixels differ, tiny (" + numbers + ")" + extra;
                default -> name + ": " + String.format(Locale.ROOT, "%,d", r.consistent()) + " of " + pixels + " pixels differ consistently (" + numbers + ")" + extra;
            };
            if (!r.status().equals(VerifyClassifier.PASS) && save(name, r) != null) line += " (saved)";
            lastVerdict = verdict(name, r, detail, line);
            return line;
        } catch (RuntimeException error) {
            AnnealClient.LOGGER.warn("Anneal verify comparison failed", error);
            return name + ": comparison failed (" + error + ")";
        }
    }

    private static JsonObject verdict(String name, VerifyClassifier.Result r, String detail, String line) {
        var o = new JsonObject();
        o.addProperty("feature", name);
        o.addProperty("status", r.status());
        o.addProperty("differ", r.consistent());
        o.addProperty("pixels", r.pixels());
        o.addProperty("flicker", r.flicker());
        o.addProperty("max_delta", r.maxDelta());
        var hist = new com.google.gson.JsonArray();
        for (long v : r.deltaHist()) hist.add(v);
        o.add("delta_hist", hist);
        o.addProperty("components", r.components());
        o.addProperty("largest_component", r.largestComponent());
        if (r.bbox() != null) {
            var b = new com.google.gson.JsonArray();
            for (int v : r.bbox()) b.add(v);
            o.add("bbox", b);
        }
        o.addProperty("floor", r.floor());
        o.addProperty("captures", SEQUENCE.length);
        var pinned = new JsonObject();
        pinned.addProperty("light", pin != null && pin.light());
        pinned.addProperty("atlas", pin != null && pin.atlas());
        pinned.addProperty("glint", pin != null && pin.glint());
        o.add("pinned", pinned);
        o.addProperty("detail", detail);
        o.addProperty("raw", line);
        return o;
    }

    private static Path save(String name, VerifyClassifier.Result r) {
        try {
            Files.createDirectories(outDir);
            images[0].writeToFile(outDir.resolve(name + "-off.png"));
            images[1].writeToFile(outDir.resolve(name + "-on.png"));
            int w = images[0].getWidth(), h = images[0].getHeight();
            try (NativeImage mask = new NativeImage(w, h, false)) {
                VerifyClassifier.classify((k, x, y) -> images[k].getPixel(x, y), w, h, SEQUENCE, r.floor(), MAX_FLICKER,
                    (x, y, cls) -> mask.setPixel(x, y, cls == 1 ? 0xFFFFFFFF : cls == 2 ? 0xFF808080 : 0xFF000000));
                mask.writeToFile(outDir.resolve(name + "-diff.png"));
            }
            Files.writeString(outDir.resolve(name + "-verdict.json"), verdict(name, r, "", "").toString());
            return outDir;
        } catch (Exception e) {
            AnnealClient.LOGGER.warn("Anneal verify could not save images", e);
            return null;
        }
    }

    private static void finish(Minecraft mc) {
        phase = Phase.IDLE;
        restoreCurrent = null;
        restore(mc);
        for (String line : results) {
            String status = statusOf(line);
            ChatFormatting colour = switch (status) {
                case "PASS", "NOISE" -> ChatFormatting.GREEN;
                case "DIFF" -> ChatFormatting.RED;
                default -> ChatFormatting.YELLOW;
            };
            mc.gui.hud.getChat().addClientSystemMessage(Component.literal("Anneal verify " + line).withStyle(colour));
            AnnealClient.LOGGER.info("Anneal verify {}", line);
        }
        boolean saved = results.stream().anyMatch(r -> r.contains("(saved)"));
        if (saved) mc.gui.hud.getChat().addClientSystemMessage(Component.literal("Images: " + outDir).withStyle(ChatFormatting.GRAY));
        title(mc, "Done", "Anneal pixel check finished; see chat");
        // JSON {"dir", "results"}: scripts/session_metrics.verify_results also reads the older " | "-joined form.
        var event = new JsonObject();
        event.addProperty("dir", saved ? outDir.toString() : null);
        var list = new com.google.gson.JsonArray();
        var byLine = new java.util.HashMap<String, JsonObject>();
        for (JsonObject v : verdicts) byLine.put(v.get("raw").getAsString(), v);
        for (String line : results) {
            JsonObject v = byLine.get(line);
            if (v != null) list.add(v); else list.add(line);
        }
        event.add("results", list);
        PlayRecorder.setting("verify", event.toString());
    }

    /** The status a chat line reports (also for lines without a verdict object). */
    static String statusOf(String line) {
        if (line.contains("not available")) return "N/A";
        if (line.contains("comparison failed")) return "ERROR";
        if (line.contains("inconclusive")) return "INCONCLUSIVE";
        if (line.contains("identical")) return "PASS";
        if (line.contains("within the A/A floor")) return "NOISE";
        if (line.contains(", tiny (")) return "SMALL";
        if (line.contains("differ")) return "DIFF";
        return "UNKNOWN";
    }

    private static void abort(String why) {
        if (comparison != null) { comparison.join(); comparison = null; }
        if (restoreCurrent != null && phase != Phase.IDLE) restoreCurrent.run();
        restoreCurrent = null;
        for (int k = 0; k < images.length; k++) {
            if (images[k] != null) images[k].close();
            images[k] = null;
        }
        phase = Phase.IDLE;
        queue.clear();
        if (captureTag != null) {
            var event = new JsonObject();
            event.addProperty("tag", captureTag);
            event.addProperty("ok", false);
            event.addProperty("result", "aborted: " + why);
            PlayRecorder.setting("capture", event.toString());
            captureTag = null;
        }
        var mc = Minecraft.getInstance();
        if (mc.player != null) restore(mc);
        else {
            frozeWorld = false;
            if (pin != null) { pin.restore().run(); pin = null; }
        }
        AnnealClient.LOGGER.warn("Anneal verify aborted: {}", why);
    }

    private static void restore(Minecraft mc) {
        if (pin != null) { pin.restore().run(); pin = null; }
        if (mc.gui.hud.isHidden() != hudWasHidden) mc.gui.hud.toggle();
        if (frozeWorld && mc.player != null) mc.player.connection.sendCommand("tick unfreeze");
        frozeWorld = false;
    }

    private static void title(Minecraft mc, String title, String subtitle) {
        var hud = mc.gui.hud;
        hud.setTimes(5, 40, 10);
        hud.setSubtitle(Component.literal(subtitle).withStyle(ChatFormatting.YELLOW));
        hud.setTitle(Component.literal(title));
    }
}
