package dev.anneal.client.fast;

import com.mojang.blaze3d.vertex.CompactVectorArray;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;

/**
 * Reused quad-centroid arrays for {@code StagedVertexBuffer.decodeSortingPoints} (render thread). Vanilla allocates a
 * {@code CompactVectorArray} per translucent feature buffer per frame; its upload loop builds each draw's sort state, writes that draw's sorted indices and only then decodes the
 * next draw, so one array per size can serve every draw of that size. Vanilla's decode overwrites every entry.
 * A thread other than the one that created the pool, or a pool over its budget, falls back to a fresh array.
 */
public final class SortPoints {
    private SortPoints() {}

    static final long MAX_FLOATS = 8L << 20;   // 32 MiB of floats across sizes
    private static final Int2ObjectOpenHashMap<CompactVectorArray> BY_SIZE = new Int2ObjectOpenHashMap<>();
    private static long floats;
    private static Thread owner;
    static long reused, allocated, cleared;

    /** A centroid array of exactly {@code count} entries (contents unspecified: the caller overwrites them all). */
    public static CompactVectorArray take(int count) {
        Thread current = Thread.currentThread();
        if (owner == null) owner = current;
        if (current != owner || count <= 0) return new CompactVectorArray(count);
        CompactVectorArray points = BY_SIZE.get(count);
        if (points != null) {
            reused++;
            return points;
        }
        if (floats + 3L * count > MAX_FLOATS) {
            BY_SIZE.clear();
            floats = 0;
            cleared++;
        }
        points = new CompactVectorArray(count);
        BY_SIZE.put(count, points);
        floats += 3L * count;
        allocated++;
        return points;
    }

    public static com.google.gson.JsonObject diagnostics() {
        var o = new com.google.gson.JsonObject();
        o.addProperty("reused", reused);
        o.addProperty("allocated", allocated);
        o.addProperty("cleared", cleared);
        o.addProperty("sizes", BY_SIZE.size());
        return o;
    }
}
