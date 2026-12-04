package dev.anneal.client.config;

import dev.anneal.client.metal.MetalPresent;
import dev.anneal.client.metal.OcclusionCulling;
import dev.anneal.client.play.LeakWatch;
import dev.anneal.client.play.PlayRecorder;
import dev.anneal.client.play.ScreenOpen;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The settings that switch while the game runs, by name: toggles (on or off), numbers and choices (one of a few
 * strings). {@code /anneal set} and guided test plans switch them here.
 * Render thread.
 *
 * <p>{@code tools/test_wiring.py} reads this file as text: it finds the
 * switches by the literal {@code TOGGLES.put("name"}, {@code NUMBERS.put("name"} and {@code CHOICES.put("name"} calls.
 * Keep that form so the wiring checks see each switch.
 */
public final class LiveSwitches {
    /** A switch that is on or off. */
    public record Toggle(java.util.function.BooleanSupplier get, java.util.function.Consumer<Boolean> set) {}

    /** A numeric setting. */
    public record Number(java.util.function.DoubleSupplier get, java.util.function.DoubleConsumer set) {}

    /** A setting with a few string values. */
    public record Choice(java.util.function.Supplier<String> get, java.util.function.Consumer<String> set, java.util.Set<String> values) {}

    private static final Map<String, Toggle> TOGGLES = new LinkedHashMap<>();
    private static final Map<String, Number> NUMBERS = new LinkedHashMap<>();
    private static final Map<String, Choice> CHOICES = new LinkedHashMap<>();

    static {
        TOGGLES.put("face_lists", new Toggle(dev.anneal.client.metal.FaceSkip::active, dev.anneal.client.metal.FaceSkip::setActive));
        TOGGLES.put("flat_prepare", new Toggle(dev.anneal.client.metal.SectionTable::enabled, dev.anneal.client.metal.SectionTable::setEnabled));
        // Uncapped preview instead of ordinary VSync presentation (applies at the next frame).
        TOGGLES.put("uncapped", new Toggle(MetalPresent::uncapped, MetalPresent::requestUncapped));
        TOGGLES.put("fold_clears", new Toggle(dev.anneal.client.metal.MetalMetrics::foldClears, dev.anneal.client.metal.MetalMetrics::setFoldClears));
        TOGGLES.put("buffer_renaming", new Toggle(dev.anneal.client.metal.MetalMetrics::bufferRenaming, dev.anneal.client.metal.MetalMetrics::setBufferRenaming));
        TOGGLES.put("clear_views", new Toggle(dev.anneal.client.metal.MetalMetrics::cacheClearViews, dev.anneal.client.metal.MetalMetrics::setCacheClearViews));
        TOGGLES.put("drawcache", new Toggle(dev.anneal.client.metal.MetalMetrics::terrainDrawCache, dev.anneal.client.metal.MetalMetrics::setTerrainDrawCache));
        TOGGLES.put("light_sources_thread", new Toggle(dev.anneal.client.flow.LightSources::enabled, dev.anneal.client.flow.LightSources::setEnabled));
        TOGGLES.put("elide_empty_passes", new Toggle(dev.anneal.client.metal.MetalMetrics::elideEmptyPasses, dev.anneal.client.metal.MetalMetrics::setElideEmptyPasses));
        // Screen opens: no narration build while the narrator is off, no call that sets an unchanged window title.
        TOGGLES.put("screen_open_fixes", new Toggle(ScreenOpen::fixes, ScreenOpen::setFixes));
        TOGGLES.put("incremental_verify", new Toggle(dev.anneal.client.metal.MetalMetrics::incrementalVerify, dev.anneal.client.metal.MetalMetrics::setIncrementalVerify));
        // Group eviction instead of resetting the preparer's groups and flat records every 512 frames (bookkeeping only).
        TOGGLES.put("prepare_evict_groups", new Toggle(dev.anneal.client.metal.MetalMetrics::prepareEvictGroups, dev.anneal.client.metal.MetalMetrics::setPrepareEvictGroups));
        // Compile tasks enter a lock-free inbox, so the render thread never takes the queue's monitor (scheduling only).
        TOGGLES.put("compile_queue_nolock", new Toggle(dev.anneal.client.flow.CompileQueueInbox::enabled, dev.anneal.client.flow.CompileQueueInbox::setEnabled));
        TOGGLES.put("nametag_memo", new Toggle(dev.anneal.client.text.NameTagMemo::enabled, dev.anneal.client.text.NameTagMemo::setEnabled));
        TOGGLES.put("encode_filter", new Toggle(dev.anneal.client.metal.EncodeFilter::enabled, dev.anneal.client.metal.EncodeFilter::setEnabled));
        // Face-skip decisions answered from one cached row per section layer.
        TOGGLES.put("face_decisions", new Toggle(dev.anneal.client.metal.FaceDecisions::enabled, dev.anneal.client.metal.FaceDecisions::setEnabled));
        // Face-skip lists computed on a helper thread; the render thread only hands them over and stages them.
        TOGGLES.put("face_skip_worker", new Toggle(dev.anneal.client.metal.FaceListWorker::enabled, dev.anneal.client.metal.FaceListWorker::setEnabled));
        // Flat records also for sections with water, glass or ice and for empty sections.
        TOGGLES.put("flat_translucent", new Toggle(dev.anneal.client.metal.SectionTable::flatTranslucent, dev.anneal.client.metal.SectionTable::setFlatTranslucent));
        // Pooled ordered-translucent groups and cached overlay text sequences.
        // Empty sign lines (back sides, blank front lines) are neither measured nor submitted.
        TOGGLES.put("sign_lines", new Toggle(dev.anneal.client.blockentity.SignLines::enabled, dev.anneal.client.blockentity.SignLines::setEnabled));
        // Glowing sign lines: the 8x outline layout kept on the line's sequence.
        TOGGLES.put("outline_memo", new Toggle(dev.anneal.client.text.OutlineMemo::enabled, dev.anneal.client.text.OutlineMemo::setEnabled));
        // The block-entity walk visits flagged sections only; the terrain walk runs over a dense copy of the visible list.
        TOGGLES.put("be_filter", new Toggle(dev.anneal.client.metal.VisibleSections::beFilter, dev.anneal.client.metal.VisibleSections::setBeFilter));
        TOGGLES.put("dense_walk", new Toggle(dev.anneal.client.metal.VisibleSections::denseWalk, dev.anneal.client.metal.VisibleSections::setDenseWalk));
        // Small CPU-written vertex buffers (weather, world border) get a fresh backing per write instead of a blit.
        TOGGLES.put("vertex_renaming", new Toggle(dev.anneal.client.metal.MetalMetrics::vertexRenaming, dev.anneal.client.metal.MetalMetrics::setVertexRenaming));
        // Terrain uploads written by the CPU into quarantined heap ranges instead of a blit.
        TOGGLES.put("direct_uploads", new Toggle(dev.anneal.client.metal.DirectUploads::enabled, dev.anneal.client.metal.DirectUploads::setEnabled));
        TOGGLES.put("direct_arena_uploads", new Toggle(dev.anneal.client.metal.DirectUploads::arenaEnabled, dev.anneal.client.metal.DirectUploads::setArenaEnabled));
        // A tiny compute dispatch every period keeps the GPU clocked up between light frames (fewer held VSync refreshes).
        TOGGLES.put("gpu_keep_warm_auto", new Toggle(dev.anneal.client.metal.GpuKeepWarm::auto, dev.anneal.client.metal.GpuKeepWarm::setAuto));
        NUMBERS.put("light_sources_check", new Number(dev.anneal.client.flow.LightSources::checkEvery, dev.anneal.client.flow.LightSources::setCheckEvery));
        // Native transfers (ops 24 and 25) share a staging slab ring and one blit encoder per transfer phase.
        // Pipelines vanilla's precompile skips, compiled at the reload; applies from the next resource reload (F3+T) and the next tick.
        TOGGLES.put("prewarm_pipelines", new Toggle(dev.anneal.client.metal.PipelinePrewarm::enabled, dev.anneal.client.metal.PipelinePrewarm::setEnabled));
        // Occlusion policy settings (OcclusionPolicy): 0 = the policy's default threshold (1 legacy, 60 pipelined); 0 turns a trigger off.
        // Single-quad particles: per-pass light table, layer memo, reused rotation, direct quad writer (self-checked).
        TOGGLES.put("particle_fast", new Toggle(dev.anneal.client.particle.ParticleFast::enabled, dev.anneal.client.particle.ParticleFast::setEnabled));
        // particle_fast self-check: every N-th extraction pass (light hits, layer memo, then quads) compared with vanilla (0 = off).
        NUMBERS.put("particle_fast_check", new Number(dev.anneal.client.particle.ParticleFast::checkEvery, dev.anneal.client.particle.ParticleFast::setCheckEvery));
        // Diagnostics only: size counters and JVM and GPU memory once a second, with growth and bound alarms.
        TOGGLES.put("leak_watch", new Toggle(LeakWatch::enabled, LeakWatch::setEnabled));
        // Its growth window in minutes (3 to 30).
        NUMBERS.put("leak_watch_minutes", new Number(LeakWatch::windowMinutes, LeakWatch::setWindowMinutes));
        // VisGraph's flood on compile workers without allocation (row or cell flood, exact result cache); applies to the
        // next compiles. Self-check: every N-th flood also runs vanilla's (0 = off).
        TOGGLES.put("visgraph_fast", new Toggle(dev.anneal.client.flow.VisGraphFast::enabled, dev.anneal.client.flow.VisGraphFast::setEnabled));
        NUMBERS.put("visgraph_fast_check", new Number(dev.anneal.client.flow.VisGraphFast::checkEvery, dev.anneal.client.flow.VisGraphFast::setCheckEvery));
        // Its result cache keyed by the whole opaque bitmap (acts only with visgraph_fast on).
        TOGGLES.put("visgraph_fast_cache", new Toggle(dev.anneal.client.flow.VisGraphFast::cacheEnabled, dev.anneal.client.flow.VisGraphFast::setCacheEnabled));
    }

    static {
        // GPU-encoded terrain ICBs (gpu_indexed_icb launches): on or off (per-draw loop).
        CHOICES.put("icb", new Choice(() -> dev.anneal.client.metal.IcbMode.mode().id(),
                v -> dev.anneal.client.metal.IcbMode.setMode(dev.anneal.client.metal.IcbMode.Mode.parse(v)), java.util.Set.of("on", "off")));
    }

    private LiveSwitches() {}

    /** The toggles in registration order (read-only). */
    public static Map<String, Toggle> toggles() { return Collections.unmodifiableMap(TOGGLES); }

    /** The numbers in registration order (read-only). */
    public static Map<String, Number> numbers() { return Collections.unmodifiableMap(NUMBERS); }

    /** The choices in registration order (read-only). */
    public static Map<String, Choice> choices() { return Collections.unmodifiableMap(CHOICES); }

    /** {@code /anneal set}: every runtime toggle and number with its current value. */
    public static String settingsList() {
        var sb = new StringBuilder("Anneal runtime settings (/anneal set <name> <value>): ");
        boolean first = true;
        for (var e : TOGGLES.entrySet()) {
            sb.append(first ? "" : ", ").append(e.getKey()).append('=').append(safeGet(e.getValue()));
            first = false;
        }
        for (var e : NUMBERS.entrySet()) {
            sb.append(first ? "" : ", ").append(e.getKey()).append('=').append(safeGet(e.getValue()));
            first = false;
        }
        for (var e : CHOICES.entrySet()) {
            sb.append(first ? "" : ", ").append(e.getKey()).append('=').append(safeGet(e.getValue()));
            first = false;
        }
        return sb.toString();
    }

    private static String safeGet(Choice c) {
        try { return c.get().get(); } catch (RuntimeException e) { return "?"; }
    }

    private static String safeGet(Toggle t) {
        try { return t.get().getAsBoolean() ? "on" : "off"; } catch (RuntimeException e) { return "?"; }
    }

    private static String safeGet(Number n) {
        try {
            double v = n.get().getAsDouble();
            return v == Math.rint(v) && Math.abs(v) < 1e15 ? Long.toString((long) v) : Double.toString(v);
        } catch (RuntimeException e) { return "?"; }
    }

    /** The current runtime value of a live setting ("on"/"off", a number or a choice), or null when it is not live. */
    public static String current(String name) {
        Toggle t = TOGGLES.get(name);
        if (t != null) return safeGet(t);
        Number n = NUMBERS.get(name);
        if (n != null) return safeGet(n);
        Choice c = CHOICES.get(name);
        if (c != null) return safeGet(c);
        return null;
    }

    /** Names for chat completion. */
    public static List<String> settingNames() {
        var names = new ArrayList<String>(TOGGLES.keySet());
        names.addAll(NUMBERS.keySet());
        names.addAll(CHOICES.keySet());
        return names;
    }

    /**
     * {@code /anneal set <name> [value]}: shows or switches one runtime toggle (on/off), number or choice, recorded as a
     * {@code setting} event so session analysis can split there. Refused while a guided test or cycle runs (it would
     * change a measured leg).
     */
    public static String setByName(String name, String value) {
        Toggle t = TOGGLES.get(name);
        Number n = NUMBERS.get(name);
        Choice c = CHOICES.get(name);
        if (t == null && n == null && c == null) return "Unknown setting '" + name + "'. /anneal set lists them.";
        if (value == null) return "Anneal " + name + " = " + (t != null ? safeGet(t) : n != null ? safeGet(n) : safeGet(c) + " (one of " + String.join(", ", c.values()) + ")");
        if (dev.anneal.client.play.TestState.planArmedOrRunning()) return "An Anneal test is running or armed; /anneal test stop first.";
        try {
            if (t != null) {
                Boolean on = switch (value.toLowerCase(Locale.ROOT)) {
                    case "on", "true", "1", "yes" -> true;
                    case "off", "false", "0", "no" -> false;
                    default -> null;
                };
                if (on == null) return name + " takes on or off.";
                t.set().accept(on);
                PlayRecorder.setting(name, on ? "on" : "off");
                return "Anneal " + name + " " + (on ? "on" : "off") + " (now " + safeGet(t) + ").";
            }
            if (c != null) {
                String v = value.toLowerCase(Locale.ROOT);
                if (!c.values().contains(v)) return name + " takes one of " + String.join(", ", c.values()) + ".";
                c.set().accept(v);
                PlayRecorder.setting(name, v);
                return "Anneal " + name + " = " + safeGet(c) + ".";
            }
            double v = Double.parseDouble(value);
            n.set().accept(v);
            PlayRecorder.setting(name, value);
            return "Anneal " + name + " = " + safeGet(n) + ".";
        } catch (NumberFormatException e) {
            return name + " takes a number.";
        } catch (RuntimeException e) {
            return "Could not set " + name + ": " + e.getMessage();
        }
    }
}
