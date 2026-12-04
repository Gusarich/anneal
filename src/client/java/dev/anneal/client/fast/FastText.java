package dev.anneal.client.fast;

import com.mojang.blaze3d.vertex.VertexConsumer;
import org.joml.Matrix4fc;
import org.joml.Vector3f;

/**
 * One glyph quad from {@code BakedSheetGlyph.render} written straight into a {@code BufferBuilder}.
 * The corner expressions are copied from vanilla so the floats round identically; the position
 * transform is the same JOML call vanilla's {@code addVertex(Matrix4fc, x, y, z)} makes.
 * Shared GUI text runs use the same quad writer.
 */
public final class FastText {
    private FastText() {}

    /**
     * A glyph that can write its own quad from its (final) atlas and extent fields. Implemented on
     * {@code BakedSheetGlyph} by a mixin for shared GUI text runs.
     */
    public interface Sheet {
        void anneal$write(FastVertexWriter.Layout layout, long p, Matrix4fc pose, boolean italic, float x, float y, float z, int color, boolean bold,
                int packedLightCoords, Vector3f scratch);
    }

    /**
     * A glyph instance as {@code BakedSheetGlyph.renderChar} reads it (implemented on vanilla's {@code GlyphInstance} record
     * by a mixin): position, colours, style and offsets, and the sheet that writes its quads.
     */
    public interface Styled {
        float anneal$x();
        float anneal$y();
        int anneal$color();
        int anneal$shadowColor();
        Sheet anneal$sheet();
        boolean anneal$italic();
        boolean anneal$bold();
        float anneal$boldOffset();
        float anneal$shadowOffset();
    }

    /** Quads {@code BakedSheetGlyph.renderChar} writes for one glyph: the shadow (and its bold copy), then the glyph (and its bold copy). */
    public static int quads(int shadowColor, boolean bold) {
        return (shadowColor != 0 ? (bold ? 2 : 1) : 0) + (bold ? 2 : 1);
    }

    /**
     * {@code BakedSheetGlyph.renderChar} for one glyph instance written at {@code p}, quad by quad in vanilla's order through
     * the glyph's own writer (the same float operations in the same order); returns where the next glyph starts.
     */
    public static long writeChar(FastVertexWriter.Layout layout, long p, Matrix4fc pose, Styled g, int light, boolean flat, Vector3f scratch) {
        Sheet glyph = g.anneal$sheet();
        boolean italic = g.anneal$italic(), bold = g.anneal$bold();
        float x = g.anneal$x(), y = g.anneal$y();
        int color = g.anneal$color(), shadowColor = g.anneal$shadowColor();
        long step = 4L * layout.stride();
        float zFighter = flat ? 0.0F : 0.001F;
        float depth;
        if (shadowColor != 0) {
            float shadowOffset = g.anneal$shadowOffset();
            glyph.anneal$write(layout, p, pose, italic, x + shadowOffset, y + shadowOffset, 0.0F, shadowColor, bold, light, scratch);
            p += step;
            if (bold) {
                glyph.anneal$write(layout, p, pose, italic, x + g.anneal$boldOffset() + shadowOffset, y + shadowOffset, zFighter, shadowColor, true, light,
                        scratch);
                p += step;
            }
            depth = flat ? 0.0F : 0.03F;
        } else {
            depth = 0.0F;
        }
        glyph.anneal$write(layout, p, pose, italic, x, y, depth, color, bold, light, scratch);
        p += step;
        if (bold) {
            glyph.anneal$write(layout, p, pose, italic, x + g.anneal$boldOffset(), y, depth + zFighter, color, true, light, scratch);
            p += step;
        }
        return p;
    }

    /** Returns true when the quad was written; false means vanilla must run (nothing was written). */
    public static boolean glyph(VertexConsumer consumer, Matrix4fc pose, boolean italic, float x, float y, float z, int color, boolean bold,
            int packedLightCoords, float u0, float u1, float v0, float v1, float left, float right, float up, float down) {
        if (!(consumer instanceof FastVertexWriter.Builder builder)) return false;
        FastVertexWriter.Layout layout = builder.anneal$glyphLayout();
        if (layout == null) return false;
        float x0 = x + left;
        float x1 = x + right;
        float y0 = y + up;
        float y1 = y + down;
        // BakedSheetGlyph.shearTop() and shearBottom().
        float shearY0 = italic ? 1.0F - 0.25F * up : 0.0F;
        float shearY1 = italic ? 1.0F - 0.25F * down : 0.0F;
        float extraThickness = bold ? 0.1F : 0.0F;
        long p = builder.anneal$reserve(4);
        if (p == 0L) return false;
        int stride = layout.stride();
        int abgr = FastVertexWriter.abgr(color);
        Vector3f s = new Vector3f();
        Vector3f a = pose.transformPosition(x0 + shearY0 - extraThickness, y0 - extraThickness, z, s);
        layout.putGlyph(p, a.x(), a.y(), a.z(), abgr, u0, v0, packedLightCoords);
        a = pose.transformPosition(x0 + shearY1 - extraThickness, y1 + extraThickness, z, s);
        layout.putGlyph(p + stride, a.x(), a.y(), a.z(), abgr, u0, v1, packedLightCoords);
        a = pose.transformPosition(x1 + shearY1 + extraThickness, y1 + extraThickness, z, s);
        layout.putGlyph(p + 2L * stride, a.x(), a.y(), a.z(), abgr, u1, v1, packedLightCoords);
        a = pose.transformPosition(x1 + shearY0 + extraThickness, y0 - extraThickness, z, s);
        layout.putGlyph(p + 3L * stride, a.x(), a.y(), a.z(), abgr, u1, v0, packedLightCoords);
        return true;
    }

    /**
     * Shared run copy of {@link #glyph}'s arithmetic: the four vertices of vanilla's
     * {@code BakedSheetGlyph.render}, written at {@code p}. A separate copy so the inline path keeps
     * its measured shape; both are contract-tested byte-exact against vanilla.
     */
    public static void write(FastVertexWriter.Layout layout, long p, Matrix4fc pose, boolean italic, float x, float y, float z, int color, boolean bold,
            int packedLightCoords, float u0, float u1, float v0, float v1, float left, float right, float up, float down, Vector3f s) {
        float x0 = x + left;
        float x1 = x + right;
        float y0 = y + up;
        float y1 = y + down;
        // BakedSheetGlyph.shearTop() and shearBottom().
        float shearY0 = italic ? 1.0F - 0.25F * up : 0.0F;
        float shearY1 = italic ? 1.0F - 0.25F * down : 0.0F;
        float extraThickness = bold ? 0.1F : 0.0F;
        int stride = layout.stride();
        int abgr = FastVertexWriter.abgr(color);
        Vector3f a = pose.transformPosition(x0 + shearY0 - extraThickness, y0 - extraThickness, z, s);
        layout.putGlyph(p, a.x(), a.y(), a.z(), abgr, u0, v0, packedLightCoords);
        a = pose.transformPosition(x0 + shearY1 - extraThickness, y1 + extraThickness, z, s);
        layout.putGlyph(p + stride, a.x(), a.y(), a.z(), abgr, u0, v1, packedLightCoords);
        a = pose.transformPosition(x1 + shearY1 + extraThickness, y1 + extraThickness, z, s);
        layout.putGlyph(p + 2L * stride, a.x(), a.y(), a.z(), abgr, u1, v1, packedLightCoords);
        a = pose.transformPosition(x1 + shearY0 + extraThickness, y0 - extraThickness, z, s);
        layout.putGlyph(p + 3L * stride, a.x(), a.y(), a.z(), abgr, u1, v0, packedLightCoords);
    }
}
