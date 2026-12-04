package dev.anneal.client.fast;

import com.mojang.blaze3d.vertex.CompactVectorArray;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexSorting;
import com.mojang.renderpearl.api.pipeline.IndexType;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.joml.Vector3f;
import org.lwjgl.system.MemoryUtil;

/**
 * {@code MeshData.SortState.writeSortedIndexBuffer} without a lambda call per index.
 *
 * <p>For vanilla's perspective sorting ({@link VertexSorting#DISTANCE_TO_ORIGIN}) the quad order is
 * computed with the same JOML distance and a stable radix sort on the float keys, which yields the
 * same permutation as vanilla's stable merge sort with {@code Floats.compare} (descending, ties in
 * submission order). Other sortings call {@code sort} as vanilla does.
 */
public final class FastIndex {
    private static final Vector3f ORIGIN = new Vector3f(0.0F, 0.0F, 0.0F);

    private FastIndex() {}

    /** Returns true when the indices were written; false means vanilla must run (nothing was written). */
    public static boolean write(MeshData.SortState state, ByteBuffer target, VertexSorting sorting) {
        if (!target.isDirect() || target.order() != ByteOrder.LITTLE_ENDIAN) return false;
        IndexType type = state.indexType();
        int quads = state.centroids().size();
        long need = (long) quads * 6L * type.bytes;
        if (need > target.remaining()) return false;
        int[] starts;
        int count;
        if (sorting == VertexSorting.DISTANCE_TO_ORIGIN) {
            Scratch scratch = SCRATCH.get();
            count = sortInto(state.centroids(), scratch);
            starts = scratch.result;
        } else {
            starts = sorting.sort(state.centroids());
            count = starts.length;
        }
        if (count != quads) return false;
        long p = MemoryUtil.memAddress(target);
        if (type == IndexType.SHORT) {
            for (int k = 0; k < count; k++) {
                int base = starts[k] * 4;
                MemoryUtil.memPutShort(p, (short) base);
                MemoryUtil.memPutShort(p + 2L, (short) (base + 1));
                MemoryUtil.memPutShort(p + 4L, (short) (base + 2));
                MemoryUtil.memPutShort(p + 6L, (short) (base + 2));
                MemoryUtil.memPutShort(p + 8L, (short) (base + 3));
                MemoryUtil.memPutShort(p + 10L, (short) base);
                p += 12L;
            }
        } else {
            for (int k = 0; k < count; k++) {
                int base = starts[k] * 4;
                MemoryUtil.memPutInt(p, base);
                MemoryUtil.memPutInt(p + 4L, base + 1);
                MemoryUtil.memPutInt(p + 8L, base + 2);
                MemoryUtil.memPutInt(p + 12L, base + 2);
                MemoryUtil.memPutInt(p + 16L, base + 3);
                MemoryUtil.memPutInt(p + 20L, base);
                p += 24L;
            }
        }
        target.position(target.position() + (int) need);
        return true;
    }

    /**
     * Same result as {@code VertexSorting.byDistance(origin).sort(points)}: indices by descending
     * {@code origin.distanceSquared(point)}, ties keeping their original order.
     */
    public static int[] sortByDistanceToOrigin(CompactVectorArray points) {
        Scratch scratch = new Scratch();
        int n = sortInto(points, scratch);
        return java.util.Arrays.copyOf(scratch.result, n);
    }

    /**
     * Per-thread buffers of {@link #sortInto}: the feature uploads on the render thread and the section resorts on the
     * workers each keep theirs. Buffers grow only when the current capacity is too small.
     */
    static final class Scratch {
        int[] result = new int[0], keys = new int[0], spare = new int[0];
        final int[] count = new int[256];
        final Vector3f point = new Vector3f();

        void ensure(int n) {
            if (result.length >= n) return;
            int size = Math.max(n, result.length + (result.length >> 1));
            result = new int[size];
            keys = new int[size];
            spare = new int[size];
        }
    }

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    /** The sorted quad order into {@code scratch.result[0, n)}; returns n. Same permutation as the allocating version. */
    static int sortInto(CompactVectorArray points, Scratch s) {
        int n = points.size();
        if (n == 0) return 0;
        s.ensure(n);
        int[] result = s.result, keys = s.keys, scratch = s.spare, count = s.count;
        Vector3f point = s.point;
        for (int i = 0; i < n; i++) {
            float distance = ORIGIN.distanceSquared(points.get(i, point));
            // Monotonic in Float.compare order (NaN canonical and largest, -0.0 below 0.0), then
            // inverted so an ascending stable sort gives the descending order vanilla wants, and
            // biased so unsigned byte digits order like the signed key.
            int bits = Float.floatToIntBits(distance);
            if (bits < 0) bits ^= 0x7FFFFFFF;
            keys[i] = ~bits ^ 0x80000000;
            result[i] = i;
        }
        int[] from = result, to = scratch;
        for (int shift = 0; shift < 32; shift += 8) {
            java.util.Arrays.fill(count, 0);
            for (int i = 0; i < n; i++) count[keys[from[i]] >>> shift & 0xFF]++;
            int sum = 0;
            for (int d = 0; d < 256; d++) {
                int c = count[d];
                count[d] = sum;
                sum += c;
            }
            for (int i = 0; i < n; i++) {
                int index = from[i];
                to[count[keys[index] >>> shift & 0xFF]++] = index;
            }
            int[] swap = from;
            from = to;
            to = swap;
        }
        // Four passes end in the array we started from.
        if (from != result) System.arraycopy(from, 0, result, 0, n);
        return n;
    }
}
