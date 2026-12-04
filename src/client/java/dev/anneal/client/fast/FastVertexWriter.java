package dev.anneal.client.fast;

import net.minecraft.util.ARGB;
import net.minecraft.util.Mth;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

/**
 * Direct writes into a {@code BufferBuilder}, reproducing vanilla's element encodings exactly.
 *
 * <p>{@link Builder} is implemented on {@code BufferBuilder} by a mixin. {@link Builder#anneal$reserve}
 * appends complete vertices in one step and leaves the builder in the state vanilla reaches after
 * writing the same vertices one at a time; the caller then writes every element of the format.
 * Semantic indices follow {@code BufferBuilder}: 0 position, 1 color, 2 UV0, 3 UV1 (overlay),
 * 4 UV2 (light), 5 UV3, 6 normal, 7 line width.
 */
public final class FastVertexWriter {
    public static final int POSITION = 0, COLOR = 1, UV0 = 2, UV1 = 3, UV2 = 4, UV3 = 5, NORMAL = 6, LINE_WIDTH = 7, SEMANTICS = 8;
    /** Elements written by vanilla's 11-argument {@code addVertex} (models and baked quads). */
    public static final int VERTEX_ELEMENTS = 1 << COLOR | 1 << UV0 | 1 << UV1 | 1 << UV2 | 1 << NORMAL;
    /** Elements written by the glyph quad path: color, UV0 and light. */
    public static final int GLYPH_ELEMENTS = 1 << COLOR | 1 << UV0 | 1 << UV2;

    public interface Builder {
        /** Offsets for vertices written like vanilla's 11-argument {@code addVertex}; null if the format has other elements. */
        @Nullable Layout anneal$vertexLayout();

        /** Offsets for glyph vertices (position, color, UV0, light); null if the format has other elements. */
        @Nullable Layout anneal$glyphLayout();

        /**
         * Appends {@code count} vertices, as {@code count} calls to vanilla's {@code beginVertex} would,
         * and returns the address of the first. Returns 0, changing nothing, whenever vanilla's own
         * path must run instead: not building, not a quad topology, an incomplete previous vertex
         * (vanilla throws), or the vertex limit.
         */
        long anneal$reserve(int count);
    }

    private FastVertexWriter() {}

    /** Layout for a format, or null when it has elements outside {@code allowed}. */
    public static @Nullable Layout layout(int fillMask, int stride, int[] offsets, int allowed) {
        if ((fillMask & ~allowed) != 0) return null;
        return new Layout(stride, offsets[POSITION], offsets[COLOR], offsets[UV0], offsets[UV1], offsets[UV2], offsets[NORMAL]);
    }

    /** {@code BufferBuilder.putRgba} on a little-endian platform. */
    public static int abgr(int argb) {
        return ARGB.toABGR(argb);
    }

    /** {@code BufferBuilder.normalIntValue}. */
    public static byte normal(float c) {
        return (byte) ((int) (Mth.clamp(c, -1.0F, 1.0F) * 127.0F) & 0xFF);
    }

    /** Element offsets for one vertex format (-1 when absent). */
    public record Layout(int stride, int position, int color, int uv0, int uv1, int uv2, int normal) {
        /** One vertex as vanilla's 11-argument {@code addVertex} writes it (color already in ABGR). */
        public void put(long p, float x, float y, float z, int abgr, float u, float v, int overlay, int light, byte nx, byte ny, byte nz) {
            long at = p + position;
            MemoryUtil.memPutFloat(at, x);
            MemoryUtil.memPutFloat(at + 4L, y);
            MemoryUtil.memPutFloat(at + 8L, z);
            if (color >= 0) MemoryUtil.memPutInt(p + color, abgr);
            if (uv0 >= 0) {
                MemoryUtil.memPutFloat(p + uv0, u);
                MemoryUtil.memPutFloat(p + uv0 + 4L, v);
            }
            if (uv1 >= 0) MemoryUtil.memPutInt(p + uv1, overlay);
            if (uv2 >= 0) MemoryUtil.memPutInt(p + uv2, light);
            if (normal >= 0) {
                // Three bytes, as BufferBuilder.putNormals; the padding byte is left untouched.
                MemoryUtil.memPutByte(p + normal, nx);
                MemoryUtil.memPutByte(p + normal + 1L, ny);
                MemoryUtil.memPutByte(p + normal + 2L, nz);
            }
        }

        /** One vertex as {@code addVertex(pose,x,y,z).setColor(c).setUv(u,v).setLight(l)} writes it. */
        public void putGlyph(long p, float x, float y, float z, int abgr, float u, float v, int light) {
            long at = p + position;
            MemoryUtil.memPutFloat(at, x);
            MemoryUtil.memPutFloat(at + 4L, y);
            MemoryUtil.memPutFloat(at + 8L, z);
            if (color >= 0) MemoryUtil.memPutInt(p + color, abgr);
            if (uv0 >= 0) {
                MemoryUtil.memPutFloat(p + uv0, u);
                MemoryUtil.memPutFloat(p + uv0 + 4L, v);
            }
            if (uv2 >= 0) MemoryUtil.memPutInt(p + uv2, light);
        }
    }
}
