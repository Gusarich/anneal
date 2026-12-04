package dev.anneal.client.metal;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;

/**
 * Development cache for the original terrain preparer. The shipped engine does not use it.
 * Mesh draws and vertex allocations remain fixed until the mesh closes. Cached SOLID and
 * CUTOUT rows use the shared sequential index source; translucent indices keep live lookups.
 * Sampled identity checks disable the cache with a notice if a stored row becomes invalid.
 */
public final class TerrainDrawCache {
    public interface Owner {
        TerrainDrawCache anneal$drawCache();
    }

    static final int VERIFY_INTERVAL = 256;
    /** With incremental verification, each frame checks this fraction (1/n) of the visible sections. */
    static final int VERIFY_SLICES = 128;
    static final int LAYERS = ChunkSectionLayer.values().length;

    final GpuBuffer[] vertices = new GpuBuffer[LAYERS];
    final int[] base = new int[LAYERS], count = new int[LAYERS];
    final FastTerrainPreparer.Group[] group = new FastTerrainPreparer.Group[LAYERS];
    long groupEpoch = -1;
    /** Layers whose record is final (count 0 means the mesh has no draw in that layer). */
    int known;

    static long hits, fills, verified, failures;
    static volatile boolean disabled;
    private static volatile String disabledReason="",noticeFailure="";

    void fill(int layer, GpuBuffer vertexBuffer, int baseVertex, int indexCount) {
        vertices[layer] = vertexBuffer;
        base[layer] = baseVertex;
        count[layer] = indexCount;
        known |= 1 << layer;
        fills++;
    }

    void none(int layer) {
        vertices[layer] = null;
        count[layer] = 0;
        known |= 1 << layer;
    }

    static synchronized void disable(String reason) {
        failures++;
        if (!disabledReason.isEmpty()) { disabled = true;return; }
        disabledReason = reason;
        disabled = true;
        try { dev.anneal.client.support.Notices.warn("terrain-draw-cache", "Terrain draw cache is off for this session",
                "The normal terrain lookup is in use. " + reason); }
        catch (RuntimeException | LinkageError reporting) { noticeFailure = reporting.toString(); }
        try { dev.anneal.client.AnnealClient.LOGGER.error("Anneal terrain draw cache disabled for this session: {}", reason); }
        catch (RuntimeException | LinkageError ignored) {}
    }

    static com.google.gson.JsonObject diagnostics() {
        var out = new com.google.gson.JsonObject();
        out.addProperty("requested", MetalMetrics.terrainDrawCache());
        out.addProperty("enabled", MetalMetrics.terrainDrawCache() && !disabled);
        out.addProperty("disabled_reason", disabledReason);
        out.addProperty("notice_failure", noticeFailure);
        out.addProperty("hits", hits);
        out.addProperty("fills", fills);
        out.addProperty("verified", verified);
        out.addProperty("failures", failures);
        out.addProperty("scope", "Lifetime counts of cached solid/cutout section draws; verified entries are re-checked against live lookups.");
        return out;
    }
}
