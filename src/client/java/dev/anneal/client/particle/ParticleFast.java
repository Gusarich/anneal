package dev.anneal.client.particle;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.anneal.client.AnnealClient;
import dev.anneal.client.mixin.LevelLightEngineAccessor;
import dev.anneal.client.mixin.LightEngineStorageAccessor;
import dev.anneal.client.mixin.ParticleLightMapAccessor;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.function.Function;
import net.minecraft.CrashReport;
import net.minecraft.CrashReportCategory;
import net.minecraft.ReportedException;
import net.minecraft.client.Camera;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.ParticleRenderType;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.state.level.ParticleGroupRenderState;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.lighting.LightEngine;
import org.joml.Quaternionf;
import org.jspecify.annotations.Nullable;

/**
 * Single-quad particles use a per-pass light table, retained layer lookups, reused rotation
 * and direct vertex writes. The iteration, visibility tests and resulting geometry stay unchanged.
 *
 * <p>Four parts, each exact:
 * <ol>
 *   <li><b>Loop</b> (ParticleGroupFastMixin): {@code QuadParticleGroup.extractRenderState}'s own loop (26.3
 *   {@code QuadParticleGroup.java:21-37}): the same iteration, frustum test, {@code extract} call and crash report,
 *   inside a window the hooks below recognise (owner thread, between {@link #begin} and {@link #end}).</li>
 *   <li><b>Light</b> (ParticleLightMixin): the base {@code Particle.getLightCoords} answers from {@link ParticleLight}, a
 *   per-pass table keyed by block, level and the published light maps; subclass overrides call {@code super} and are
 *   unchanged (Flame, Portal, Enchant, Glow, Lava, Drip, Shriek, Sculk, ...). See ParticleLight for the argument.</li>
 *   <li><b>Layer storage</b> (QuadParticleStateMixin): {@code QuadParticleRenderState.add}'s
 *   {@code particles.computeIfAbsent(layer, ...)} (26.3 {@code QuadParticleRenderState.java:37-40}) answered from an
 *   identity memo of the layers this state already holds. The map never loses or replaces an entry (only
 *   {@code clear()} empties the storages), and {@code computeIfAbsent} on a present key returns its value and changes
 *   nothing ({@code HashMap}, no access order), so a hit is that call's result and the map, its iteration order and every
 *   storage stay as vanilla leaves them.</li>
 *   <li><b>Rotation</b> (ParticleRotationMixin): {@code SingleQuadParticle.extract}'s {@code new Quaternionf()}
 *   (26.3 {@code SingleQuadParticle.java:46-54}) becomes one reused quaternion reset with {@code identity()} (the
 *   constructor's state: x = y = z = +0, w = 1). The rotation is consumed before {@code extract} returns:
 *   {@code extractRotatedQuad} copies its four floats into the render state (L66-85); no vanilla particle overrides
 *   either {@code extractRotatedQuad}.</li>
 * </ol>
 * The vertex writer for the prepare is {@link ParticleQuads}.
 *
 * <p>Self-check (every {@code particle_fast_check} passes, default 64; 0 = off): up to 8 light hits are recomputed the
 * vanilla way (skipped if a light map was published meanwhile), the layer memo is compared with the map, and the next
 * prepare compares up to 4 written quads per layer with vanilla's {@code renderRotatedQuad}. Any difference logs one line,
 * disables the feature for the session and reports the reason. Development builds can re-arm it for tests.
 */
public final class ParticleFast {
    private ParticleFast() {}

    private static volatile boolean enabled = false;
    // Checks at most eight light samples and four quads per layer in one of 64 passes.
    private static final int CHECK_PERIOD = 64;
    private static volatile int checkEvery = CHECK_PERIOD;
    private static volatile String disabledReason = "";
    private static volatile String noticeFailure = "";
    private static long noticeEpoch;
    private static volatile @Nullable String firstMismatch;

    // ------------------------------------------------------------------ window (owner thread)

    /** True between {@link #begin} and {@link #end}; read by the hooks together with {@link #owner}. */
    static boolean window;
    static @Nullable Thread owner;
    static final ParticleLight LIGHT = new ParticleLight(new WorldSource());
    private static final Quaternionf ROTATION = new Quaternionf();
    private static int passCounter;
    /** The current pass is a self-check pass; the next prepare checks its quads. */
    static boolean checkPass, checkQuads;

    // ------------------------------------------------------------------ counters (owner thread)

    static long passes, nested, particles, culled, extracted, rotations, memoHits, memoMisses, checkPasses, memoChecks, failures;
    static int lastPassParticles, maxPassParticles;

    // ------------------------------------------------------------------ switches

    public static synchronized void configure(JsonObject json) {
        if (!dev.anneal.BuildProfile.DEVELOPMENT) {
            enabled = dev.anneal.client.config.FeatureCatalog.allowEnable("particle_fast");
            checkEvery = CHECK_PERIOD;
            if (enabled) rearmNotice();
            return;
        }
        if (json.has("particle_fast")) {
            var v = json.get("particle_fast");
            if (!v.isJsonPrimitive() || !v.getAsJsonPrimitive().isBoolean()) throw new IllegalArgumentException("particle_fast must be boolean");
            enabled = v.getAsBoolean() && dev.anneal.client.config.FeatureCatalog.allowEnable("particle_fast");
        } else enabled = false;
        if (enabled) rearmNotice();
        if (json.has("particle_fast_check")) {
            var v = json.get("particle_fast_check");
            if (!v.isJsonPrimitive() || !v.getAsJsonPrimitive().isNumber()) throw new IllegalArgumentException("particle_fast_check must be a number");
            checkEvery = clampCheck(v.getAsDouble());
        } else checkEvery = CHECK_PERIOD;
        disabledReason = "";
    }

    static int clampCheck(double v) { return (int) Math.max(0, Math.min(4096, Math.rint(v))); }

    /** On, and not switched off by its self-check. */
    public static boolean enabled() { return enabled; }

    /** Render thread (commands, the pixel check). On re-arms after a self-check stop. */
    public static synchronized void setEnabled(boolean on) {
        if (!dev.anneal.BuildProfile.DEVELOPMENT) return;
        on = on && dev.anneal.client.config.FeatureCatalog.allowEnable("particle_fast");
        if (on) rearmNotice();
        enabled = on;
        checkQuads = false;
    }

    private static void rearmNotice() {
        noticeEpoch++;
        disabledReason = "";
        noticeFailure = "";
        firstMismatch = null;
        dev.anneal.client.support.Notices.dismiss("particle-fast");
    }

    public static double checkEvery() { return checkEvery; }

    public static void setCheckEvery(double v) { if (dev.anneal.BuildProfile.DEVELOPMENT) checkEvery = clampCheck(v); }

    public static String disabledReason() { return disabledReason; }

    // ------------------------------------------------------------------ the loop

    /** A particle's tick position (ParticleLightMixin implements it on {@code Particle}). */
    public interface Positioned {
        double anneal$x();
        double anneal$y();
        double anneal$z();
    }

    /**
     * {@code QuadParticleGroup.extractRenderState} with the fast hooks on: vanilla's loop (26.3
     * {@code QuadParticleGroup.java:21-37}), statement for statement, inside the window.
     */
    public static ParticleGroupRenderState extract(Queue<?> particles, QuadParticleRenderState state, ParticleRenderType type,
                                                   Frustum frustum, Camera camera, float partialTickTime) {
        if (window) {
            // A pass inside a pass (no vanilla particle does this): the plain loop, the open window left as it is.
            nested++;
            loop(particles, state, type, frustum, camera, partialTickTime);
            return state;
        }
        begin();
        long counts = 0;
        try {
            counts = loop(particles, state, type, frustum, camera, partialTickTime);
        } finally {
            end(state, (int) (counts >>> 32), (int) counts);
        }
        return state;
    }

    /** Vanilla's loop; returns (particles seen << 32 | outside the frustum). */
    private static long loop(Queue<?> particles, QuadParticleRenderState state, ParticleRenderType type, Frustum frustum, Camera camera,
                             float partialTickTime) {
        long seen = 0, outside = 0;
        for (Object element : particles) {
            SingleQuadParticle particle = (SingleQuadParticle) element;
            seen++;
            Positioned p = (Positioned) particle;
            if (frustum.pointInFrustum(p.anneal$x(), p.anneal$y(), p.anneal$z())) {
                try {
                    particle.extract(state, camera, partialTickTime);
                } catch (Throwable throwable) {
                    CrashReport report = CrashReport.forThrowable(throwable, "Rendering Particle");
                    CrashReportCategory category = report.addCategory("Particle being rendered");
                    category.setDetail("Particle", particle::toString);
                    category.setDetail("Particle Type", type::toString);
                    throw new ReportedException(report);
                }
            } else outside++;
        }
        return seen << 32 | outside;
    }

    static void begin() {
        owner = Thread.currentThread();
        int every = checkEvery;
        checkQuads = false;
        checkPass = every > 0 && ++passCounter >= every;
        if (checkPass) passCounter = 0;
        LIGHT.beginPass(checkPass ? 8 : 0);
        window = true;
    }

    static void end(QuadParticleRenderState state, int seen, int outside) {
        window = false;
        LIGHT.endPass();
        passes++;
        lastPassParticles = seen;
        if (seen > maxPassParticles) maxPassParticles = seen;
        particles += seen;
        culled += outside;
        extracted += seen - outside;
        if (!checkPass) return;
        checkPasses++;
        checkQuads = true;
        long lightBad = LIGHT.takeMismatches();
        if (lightBad > 0) fail("light", String.valueOf(LIGHT.firstMismatch));
        if ((Object) state instanceof StateHooks hooks) {
            memoChecks++;
            String bad = hooks.anneal$memo().verify(hooks.anneal$particleMap());
            if (bad != null) fail("layer memo", bad);
        }
    }

    /** {@code new Quaternionf()} in {@code SingleQuadParticle.extract}: the reused one inside the window. */
    public static Quaternionf rotation() {
        if (window && Thread.currentThread() == owner) {
            rotations++;
            return ROTATION.identity();
        }
        return new Quaternionf();
    }

    /** {@code Particle.getLightCoords}'s base answers from the table: inside the window, on its owner thread. */
    public static boolean lightActive() {
        return window && Thread.currentThread() == owner;
    }

    /** The base value for a particle at its tick position (only while {@link #lightActive}). */
    public static int light(ClientLevel level, double x, double y, double z) {
        return LIGHT.get(level, x, y, z);
    }

    // ------------------------------------------------------------------ layer memo

    /** QuadParticleStateMixin's view of its state: the memo, the layer map and vanilla's quad emission. */
    public interface StateHooks {
        LayerMemo anneal$memo();
        Map<?, ?> anneal$particleMap();
        /** Vanilla's protected {@code renderRotatedQuad} (the quad self-check's reference). */
        void anneal$vanillaQuad(VertexConsumer builder, float x, float y, float z, float xRot, float yRot, float zRot, float wRot, float scale,
                                float u0, float u1, float v0, float v1, int color, int lightCoords);
    }

    /** Identity memo of one render state's layer -> storage entries (owner thread inside the window only). */
    public static final class LayerMemo {
        static final int SIZE = 8;
        final Object[] layers = new Object[SIZE], storages = new Object[SIZE];
        int size;

        /** {@code map.computeIfAbsent(layer, create)}, answered from the memo when this layer object was seen before. */
        @SuppressWarnings({"unchecked", "rawtypes"})
        public Object storage(Map map, Object layer, Function create) {
            if (!window || Thread.currentThread() != owner) return map.computeIfAbsent(layer, create);
            Object[] keys = layers;
            for (int i = 0, n = size; i < n; i++) {
                if (keys[i] == layer) {
                    memoHits++;
                    return storages[i];
                }
            }
            memoMisses++;
            Object storage = map.computeIfAbsent(layer, create);
            if (size < SIZE) {
                storages[size] = storage;
                keys[size] = layer;
                size++;
            }
            return storage;
        }

        /** Null when every memo entry is still the map's value for its layer, else a description. */
        public @Nullable String verify(Map<?, ?> map) {
            for (int i = 0; i < size; i++) {
                if (map.get(layers[i]) != storages[i]) return "layer " + layers[i] + ": memo storage is not the map's";
            }
            return null;
        }
    }

    // ------------------------------------------------------------------ failures and reports

    static synchronized void fail(String part, String what) {
        failures++;
        checkQuads = false;
        String reason = "self-check mismatch (" + part + "): " + what;
        if (firstMismatch == null) firstMismatch = reason;
        if (enabled) {
            enabled = false;
            disabledReason = reason;
            long receipt = noticeEpoch;
            try { dev.anneal.client.support.Notices.warn("particle-fast", "Fast particle rendering is off for this session", disabledReason); }
            catch (RuntimeException | LinkageError reporting) { if (receipt == noticeEpoch && !enabled) noticeFailure = reporting.toString(); }
            AnnealClient.LOGGER.error("Anneal particle_fast: {}; particle_fast is off for this session", reason);
        }
    }

    public static JsonObject diagnostics() {
        var o = new JsonObject();
        o.addProperty("enabled", enabled);
        o.addProperty("check_every", checkEvery);
        o.addProperty("passes", passes);
        o.addProperty("nested_passes", nested);
        o.addProperty("particles", particles);
        o.addProperty("last_pass_particles", lastPassParticles);
        o.addProperty("max_pass_particles", maxPassParticles);
        o.addProperty("culled", culled);
        o.addProperty("extracted", extracted);
        o.addProperty("rotations_reused", rotations);
        o.addProperty("layer_memo_hits", memoHits);
        o.addProperty("layer_memo_misses", memoMisses);
        ParticleLight l = LIGHT;
        o.addProperty("light_lookups", l.lookups);
        o.addProperty("light_hits", l.hits);
        o.addProperty("light_misses", l.misses);
        o.addProperty("light_hit_pct", l.lookups == 0 ? 0.0 : Math.round(1000.0 * l.hits / l.lookups) / 10.0);
        o.addProperty("light_generations", l.generations);
        o.addProperty("light_epochs", l.epochs);
        o.addProperty("light_grows", l.grows);
        o.addProperty("light_full", l.full);
        o.addProperty("light_unbound", l.unbound);
        o.addProperty("light_capacity", l.capacity());
        o.addProperty("light_peak_entries", l.peakUsed);
        o.addProperty("light_checks", l.checks);
        o.addProperty("light_check_skipped", l.checkSkipped);
        ParticleQuads.diagnostics(o);
        o.addProperty("check_passes", checkPasses);
        o.addProperty("memo_checks", memoChecks);
        o.addProperty("failures", failures);
        o.addProperty("first_mismatch", firstMismatch == null ? "" : firstMismatch);
        o.addProperty("disabled_reason", disabledReason);
        o.addProperty("notice_failure", noticeFailure);
        return o;
    }

    public static String summary() {
        ParticleLight l = LIGHT;
        return String.format(Locale.ROOT, "particle_fast %s: %d passes, %d particles (%d culled), light hits %d of %d, memo hits %d, quads fast %d, "
                + "checks %d (light %d, quads %d), failures %d%s", enabled ? "on" : "off", passes, particles, culled, l.hits, l.lookups, memoHits,
            ParticleQuads.quads, checkPasses, l.checks, ParticleQuads.checks, failures, disabledReason.isEmpty() ? "" : " (" + disabledReason + ")");
    }

    // ------------------------------------------------------------------ the world's light maps

    /** The level's sky and block storages (accessors), their published maps by identity, vanilla's base value. */
    static final class WorldSource implements ParticleLight.Source {
        private @Nullable ParticleLightMapAccessor sky, block;

        @Override
        public void release() {
            sky = null;
            block = null;
        }

        @Override
        public boolean bind(Object level) {
            sky = null;
            block = null;
            if (!(level instanceof ClientLevel clientLevel)) return false;
            try {
                LevelLightEngine engine = clientLevel.getLightEngine();
                if (!((Object) engine instanceof LevelLightEngineAccessor access)) return false;
                sky = storage(access.anneal$skyEngine());
                block = storage(access.anneal$blockEngine());
                return true;
            } catch (ClassCastException e) {
                sky = null;
                block = null;
                return false;
            }
        }

        private static @Nullable ParticleLightMapAccessor storage(@Nullable LightEngine<?, ?> engine) {
            if (engine == null) return null;
            return (ParticleLightMapAccessor) ((LightEngineStorageAccessor) engine).anneal$storage();
        }

        @Override
        public @Nullable Object skyMap() {
            ParticleLightMapAccessor s = sky;
            return s == null ? null : s.anneal$visibleSectionData();
        }

        @Override
        public @Nullable Object blockMap() {
            ParticleLightMapAccessor b = block;
            return b == null ? null : b.anneal$visibleSectionData();
        }

        @Override
        public int light(Object level, int x, int y, int z) {
            return ParticleLight.vanilla((ClientLevel) level, x, y, z);
        }
    }
}
