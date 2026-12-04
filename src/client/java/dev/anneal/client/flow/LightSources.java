package dev.anneal.client.flow;

import com.google.gson.JsonObject;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.lighting.ChunkSkyLightSources;

/**
 * Sky-light sources of arriving chunks, computed on the light thread (option {@code light_sources_thread},
 * requiring {@code light_thread}). In-place re-sends drain the light thread first,
 * fills retry up to three times, and every {@code light_sources_check}-th fill is recomputed and compared (a real
 * mismatch fails that engine session).
 *
 * <p>Vanilla's {@code LevelChunk.replaceWithPacketData} runs {@code ChunkSkyLightSources.fillFrom} on the render
 * thread: for each of 256 columns a scan down from the highest non-empty section to the first light-blocking
 * edge. Here the scan becomes the chunk's first
 * {@link LightThread} call. Until it has run, sky-source updates from block changes in that chunk queue behind it
 * instead of running inline; afterwards they run inline, as in vanilla.
 *
 * <p>Exactness: only the light engine reads sky-light sources, and with {@link LightThread} it runs on that thread,
 * executing calls in the render thread's order. The fill therefore precedes every light call vanilla would have made
 * after it, and every update made before the fill finished runs after it, in order, as vanilla's would.
 */
public final class LightSources {
    private static volatile boolean enabled = true;
    // Compare all 256 columns in one of 64 source fills; this bounds verification work.
    private static final int CHECK_PERIOD = 64;
    private static volatile int checkEvery = CHECK_PERIOD;
    private static final AtomicLong fillRetries = new AtomicLong(), fillFailures = new AtomicLong(), checks = new AtomicLong(),
        checkMismatches = new AtomicLong(), checkSkipped = new AtomicLong(), resendFlushes = new AtomicLong();
    private static final java.util.concurrent.ConcurrentLinkedQueue<String> firstMismatches = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final AtomicLong fills = new AtomicLong(), queuedUpdates = new AtomicLong(), fillNanos = new AtomicLong();

    private LightSources() {}

    public static void configure(JsonObject json) {
        enabled = (!dev.anneal.BuildProfile.DEVELOPMENT || !json.has("light_sources_thread") || json.get("light_sources_thread").getAsBoolean())
            && dev.anneal.client.config.FeatureCatalog.allowEnable("light_sources_thread");
        if (dev.anneal.BuildProfile.DEVELOPMENT && json.has("light_sources_check")) {
            var v = json.get("light_sources_check");
            if (!v.isJsonPrimitive() || !v.getAsJsonPrimitive().isNumber()) throw new IllegalArgumentException("light_sources_check must be a number");
            checkEvery = clampCheck(v.getAsDouble());
        } else checkEvery = CHECK_PERIOD;
    }

    static int clampCheck(double v) { return (int) Math.max(0, Math.min(4096, Math.rint(v))); }
    public static double checkEvery() { return checkEvery; }
    public static void setCheckEvery(double v) { if (dev.anneal.BuildProfile.DEVELOPMENT) checkEvery = clampCheck(v); }

    /** Records the attempted resend fence; the mixin owns the direct LightThread fence. */
    public static void recordInPlaceResend() {
        if (LightThread.enabled()) resendFlushes.incrementAndGet();
    }

    /** Retries initialization up to three times. An exhausted fill fails its owning engine session. */
    static int fillWithRetry(Runnable fill) {
        return LightSourceFill.run(fill, fillRetries, fillFailures);
    }

    /** Self-check comparator: columns whose lowest source differs (256 columns). */
    static int differingColumns(java.util.function.IntBinaryOperator a, java.util.function.IntBinaryOperator b) {
        int n = 0;
        for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) if (a.applyAsInt(x, z) != b.applyAsInt(x, z)) n++;
        return n;
    }

    public static boolean enabled() { return enabled; }

    public static void setEnabled(boolean on) {
        if (!dev.anneal.BuildProfile.DEVELOPMENT) return;
        enabled = on && dev.anneal.client.config.FeatureCatalog.allowEnable("light_sources_thread");
    }

    /** Render thread, {@code replaceWithPacketData}: true when the fill was queued for the light thread. */
    public static boolean deferFill(LevelChunk chunk) {
        if (!enabled || !chunk.getLevel().isClientSide()) return false;
        var engine = chunk.getLevel().getChunkSource().getLightEngine();
        boolean queued = LightThread.deferSourceFill(engine, chunk, () -> {
            long start = System.nanoTime();
            var revision = ((LightSourceRevision.Tracked) chunk).anneal$sourceRevision();
            long before = revision.snapshot();
            try {
                fillWithRetry(() -> revision.readStable(() -> {chunk.initializeLightSources();return null;}));
                int every = checkEvery;
                if (every > 0 && fills.get() % every == 0) selfCheck(chunk, revision, before);
            } finally {
                fillNanos.addAndGet(System.nanoTime() - start);
            }
        });
        if (queued) fills.incrementAndGet();
        return queued;
    }

    /** Light thread, inside the fill's queued call (later updates of this chunk are still queued behind it). */
    private static void selfCheck(LevelChunk chunk, LightSourceRevision revision, long before) {
        java.util.function.BooleanSupplier unchanged = () -> revision.unchanged(before);
        int differ = LightSourceFill.compare(() -> LightThread.sourceCheckCurrent(chunk, unchanged), () -> {
            var fresh = new ChunkSkyLightSources(chunk);
            fresh.fillFrom(chunk);
            var own = chunk.getSkyLightSources();
            return differingColumns(fresh::getLowestSourceY, own::getLowestSourceY);
        });
        if (differ < 0) { checkSkipped.incrementAndGet(); return; }
        checks.incrementAndGet();
        if (differ == 0) return;
        checkMismatches.incrementAndGet();
        if (firstMismatches.size() < 5) firstMismatches.add(chunk.getPos() + ": " + differ + " columns");
        LightSourceFill.requireMatch(differ, chunk.getPos() + ": " + differ + " columns differ");
    }

    /** Render thread, {@code LevelChunk.setBlockState}: true when the update was queued behind the chunk's outstanding calls. */
    public static boolean deferUpdate(LevelChunk chunk, ChunkSkyLightSources sources, int x, int y, int z) {
        if (!chunk.getLevel().isClientSide()) return false;
        var engine = chunk.getLevel().getChunkSource().getLightEngine();
        boolean queued = LightThread.deferSourceUpdate(engine, chunk, () -> sources.update(chunk, x, y, z));
        if (queued) queuedUpdates.incrementAndGet();
        return queued;
    }

    public static void diagnostics(JsonObject o) {
        o.addProperty("sources_on_thread", enabled);
        o.addProperty("sources_fills", fills.get());
        o.addProperty("sources_fill_us", fills.get() == 0 ? 0 : fillNanos.get() / 1e3 / fills.get());
        o.addProperty("sources_queued_updates", queuedUpdates.get());
        o.addProperty("sources_pending", LightThread.sourcePendingChunks());
        o.addProperty("sources_check_every", checkEvery);
        o.addProperty("sources_fill_retries", fillRetries.get());
        o.addProperty("sources_fill_failures", fillFailures.get());
        o.addProperty("sources_checks", checks.get());
        o.addProperty("sources_check_mismatches", checkMismatches.get());
        o.addProperty("sources_check_skipped", checkSkipped.get());
        o.addProperty("sources_resend_flushes", resendFlushes.get());
        o.addProperty("sources_first_mismatches", String.join("; ", firstMismatches));
    }
}
