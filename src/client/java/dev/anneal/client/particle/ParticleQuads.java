package dev.anneal.client.particle;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.anneal.client.fast.FastVertexWriter;
import net.minecraft.util.ARGB;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

/**
 * particle_fast's prepare: {@code QuadParticleRenderState.buildLayer} (26.3 {@code QuadParticleRenderState.java:53-108})
 * written straight into the {@code BufferBuilder}.
 *
 * <p>Vanilla, per stored particle: {@code new Quaternionf(xRot, yRot, zRot, wRot)}, then for the corners (1,-1), (1,1),
 * (-1,1), (-1,-1) with UVs (u1,v1), (u1,v0), (u0,v0), (u0,v1): {@code new Vector3f(nx, ny, 0).rotate(q).mul(scale)
 * .add(x, y, z)} and {@code addVertex(x, y, z).setUv(u, v).setColor(color).setLight(light)}. Here: one reservation of
 * {@code 4 * count} vertices ({@link FastVertexWriter.Builder#anneal$reserve}, which leaves the builder exactly as that
 * many complete vertices would) and the same values written with {@code BufferBuilder}'s encodings ({@code putGlyph}:
 * position floats, {@code putRgba} = {@code ARGB.toABGR}, UV floats, {@code putPackedUv} = the int on little-endian).
 * The rotated corners are JOML's own: {@code Quaternionf.set} and {@code Vector3f.set(nx, ny, 0).rotate(q)} are the
 * constructor's field stores and the same {@code rotate} call, so they are bit-identical; they are reused for the next
 * particle when its four rotation floats have the same bits (camera-facing particles all share the camera's). Then
 * {@code mul(scale)} is {@code c * scale} and {@code add} is {@code + x} (JOML 1.10.9 {@code Vector3f.mul(F)},
 * {@code add(FFF)}: plain float multiply and add, no fused operation), written here as {@code c * scale + x}, the same
 * two roundings in the same order. Particle order, vertex order and every byte are vanilla's; anything else (a builder
 * that is not a {@code BufferBuilder}, a format with other elements, the vertex limit) runs vanilla's loop.
 */
public final class ParticleQuads {
    private ParticleQuads() {}

    /** QuadParticleStorageMixin: the private {@code Storage}'s arrays (12 floats and 2 ints per particle). */
    public interface StorageView {
        float[] anneal$floats();
        int[] anneal$ints();
        int anneal$count();
    }

    static long layers, quads, cornerReuses, cornerComputes, fallbackBuilder, fallbackLayout, fallbackReserve, nanos, checks, checkedQuads;

    /** True when the layer was written here; false leaves it to vanilla's loop (nothing was written). */
    public static boolean write(Object state, @Nullable Object storage, VertexConsumer builder) {
        if (!(storage instanceof StorageView view)) return false;
        int count = view.anneal$count();
        if (count <= 0) return false;   // vanilla writes nothing either
        if (!(builder instanceof FastVertexWriter.Builder fast)) {
            fallbackBuilder++;
            return false;
        }
        FastVertexWriter.Layout layout = fast.anneal$glyphLayout();
        if (layout == null) {
            fallbackLayout++;
            return false;
        }
        long start = System.nanoTime();
        long base = fast.anneal$reserve(4 * count);
        if (base == 0L) {
            fallbackReserve++;
            return false;
        }
        float[] floats = view.anneal$floats();
        int[] ints = view.anneal$ints();
        writeAll(floats, ints, count, layout, base);
        if (ParticleFast.checkQuads && state instanceof ParticleFast.StateHooks hooks) check(hooks, floats, ints, count, layout, base);
        layers++;
        quads += count;
        nanos += System.nanoTime() - start;
        return true;
    }

    /** Particles [0, count) of a storage's arrays as vertices from {@code p} on; returns the address after the last. */
    public static long writeAll(float[] f, int[] in, int count, FastVertexWriter.Layout layout, long p) {
        int stride = layout.stride();
        Quaternionf q = new Quaternionf();
        Vector3f v = new Vector3f();
        boolean have = false;
        int bx = 0, by = 0, bz = 0, bw = 0;
        float c0x = 0, c0y = 0, c0z = 0, c1x = 0, c1y = 0, c1z = 0, c2x = 0, c2y = 0, c2z = 0, c3x = 0, c3y = 0, c3z = 0;
        long reused = 0;
        for (int i = 0; i < count; i++) {
            int fi = i * 12, ii = i * 2;
            float x = f[fi], y = f[fi + 1], z = f[fi + 2];
            float xRot = f[fi + 3], yRot = f[fi + 4], zRot = f[fi + 5], wRot = f[fi + 6];
            float scale = f[fi + 7], u0 = f[fi + 8], u1 = f[fi + 9], v0 = f[fi + 10], v1 = f[fi + 11];
            int rx = Float.floatToRawIntBits(xRot), ry = Float.floatToRawIntBits(yRot), rz = Float.floatToRawIntBits(zRot),
                rw = Float.floatToRawIntBits(wRot);
            if (have && rx == bx && ry == by && rz == bz && rw == bw) reused++;
            else {
                q.set(xRot, yRot, zRot, wRot);
                v.set(1.0F, -1.0F, 0.0F).rotate(q);
                c0x = v.x; c0y = v.y; c0z = v.z;
                v.set(1.0F, 1.0F, 0.0F).rotate(q);
                c1x = v.x; c1y = v.y; c1z = v.z;
                v.set(-1.0F, 1.0F, 0.0F).rotate(q);
                c2x = v.x; c2y = v.y; c2z = v.z;
                v.set(-1.0F, -1.0F, 0.0F).rotate(q);
                c3x = v.x; c3y = v.y; c3z = v.z;
                bx = rx; by = ry; bz = rz; bw = rw;
                have = true;
            }
            int abgr = FastVertexWriter.abgr(in[ii]);
            int light = in[ii + 1];
            layout.putGlyph(p, c0x * scale + x, c0y * scale + y, c0z * scale + z, abgr, u1, v1, light);
            p += stride;
            layout.putGlyph(p, c1x * scale + x, c1y * scale + y, c1z * scale + z, abgr, u1, v0, light);
            p += stride;
            layout.putGlyph(p, c2x * scale + x, c2y * scale + y, c2z * scale + z, abgr, u0, v0, light);
            p += stride;
            layout.putGlyph(p, c3x * scale + x, c3y * scale + y, c3z * scale + z, abgr, u0, v1, light);
            p += stride;
        }
        cornerReuses += reused;
        cornerComputes += count - reused;
        return p;
    }

    // ------------------------------------------------------------------ self-check

    /** Up to four written quads compared with vanilla's {@code renderRotatedQuad} of the same stored particle. */
    private static void check(ParticleFast.StateHooks hooks, float[] f, int[] in, int count, FastVertexWriter.Layout layout, long base) {
        checks++;
        int[] picks = {0, count / 3, (2 * count) / 3, count - 1};
        int last = -1;
        Capture capture = new Capture();
        for (int k : picks) {
            if (k == last) continue;
            last = k;
            capture.reset();
            int fi = k * 12, ii = k * 2;
            hooks.anneal$vanillaQuad(capture, f[fi], f[fi + 1], f[fi + 2], f[fi + 3], f[fi + 4], f[fi + 5], f[fi + 6], f[fi + 7],
                f[fi + 8], f[fi + 9], f[fi + 10], f[fi + 11], in[ii], in[ii + 1]);
            String bad = capture.compare(layout, base + (long) k * 4 * layout.stride());
            checkedQuads++;
            if (bad != null) {
                ParticleFast.fail("quads", "particle " + k + " of " + count + ": " + bad);
                return;
            }
        }
    }

    /** Records what vanilla's quad emission calls; anything but the four expected setters is a difference. */
    static final class Capture implements VertexConsumer {
        final float[] pos = new float[12], uv = new float[8];
        final int[] color = new int[4], light = new int[4];
        int vertex = -1;
        @Nullable String unexpected;

        void reset() {
            vertex = -1;
            unexpected = null;
        }

        @Override public VertexConsumer addVertex(float x, float y, float z) {
            if (++vertex >= 4) { unexpected = "more than four vertices"; vertex = 3; }
            pos[3 * vertex] = x;
            pos[3 * vertex + 1] = y;
            pos[3 * vertex + 2] = z;
            return this;
        }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) { unexpected = "setColor(r, g, b, a)"; return this; }
        @Override public VertexConsumer setColor(int c) { if (vertex >= 0) color[vertex] = c; return this; }
        @Override public VertexConsumer setUv(float u, float v) {
            if (vertex >= 0) { uv[2 * vertex] = u; uv[2 * vertex + 1] = v; }
            return this;
        }
        @Override public VertexConsumer setLight(int packed) { if (vertex >= 0) light[vertex] = packed; return this; }
        @Override public VertexConsumer setUv1(int u, int v) { unexpected = "setUv1"; return this; }
        @Override public VertexConsumer setUv2(int u, int v) { unexpected = "setUv2"; return this; }
        @Override public VertexConsumer setUv3(float u, float v) { unexpected = "setUv3"; return this; }
        @Override public VertexConsumer setNormal(float x, float y, float z) { unexpected = "setNormal"; return this; }
        @Override public VertexConsumer setLineWidth(float width) { unexpected = "setLineWidth"; return this; }

        /** Null when the four written vertices at {@code p} hold exactly the recorded values in BufferBuilder's encoding. */
        @Nullable String compare(FastVertexWriter.Layout layout, long p) {
            if (unexpected != null) return "vanilla called " + unexpected;
            if (vertex != 3) return "vanilla wrote " + (vertex + 1) + " vertices";
            for (int j = 0; j < 4; j++, p += layout.stride()) {
                long at = p + layout.position();
                for (int c = 0; c < 3; c++) {
                    if (MemoryUtil.memGetInt(at + 4L * c) != Float.floatToRawIntBits(pos[3 * j + c])) return "vertex " + j + " position";
                }
                if (layout.color() >= 0 && MemoryUtil.memGetInt(p + layout.color()) != ARGB.toABGR(color[j])) return "vertex " + j + " color";
                if (layout.uv0() >= 0 && (MemoryUtil.memGetInt(p + layout.uv0()) != Float.floatToRawIntBits(uv[2 * j])
                    || MemoryUtil.memGetInt(p + layout.uv0() + 4L) != Float.floatToRawIntBits(uv[2 * j + 1]))) return "vertex " + j + " uv";
                if (layout.uv2() >= 0 && MemoryUtil.memGetInt(p + layout.uv2()) != light[j]) return "vertex " + j + " light";
            }
            return null;
        }
    }

    static void diagnostics(JsonObject o) {
        o.addProperty("layers_fast", layers);
        o.addProperty("quads_fast", quads);
        o.addProperty("corner_reuses", cornerReuses);
        o.addProperty("corner_computes", cornerComputes);
        o.addProperty("fallback_builder", fallbackBuilder);
        o.addProperty("fallback_layout", fallbackLayout);
        o.addProperty("fallback_reserve", fallbackReserve);
        o.addProperty("write_us", nanos / 1000);
        o.addProperty("quad_checks", checks);
        o.addProperty("quads_checked", checkedQuads);
    }
}
