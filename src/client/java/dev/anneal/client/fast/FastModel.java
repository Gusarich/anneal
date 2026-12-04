package dev.anneal.client.fast;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.SpriteCoordinateExpander;
import net.minecraft.client.renderer.texture.UvMapping;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * {@code ModelPart.Cube.compile} written straight into a {@code BufferBuilder}.
 *
 * <p>Same transforms in the same order as vanilla (the JOML calls are identical), same element
 * encodings, one buffer reservation per cube instead of a chain of interface calls per vertex.
 * Also handles a {@code SpriteCoordinateExpander} around a {@code BufferBuilder} (atlas-mapped
 * entity textures), applying the same UV mapping. Anything else falls back to vanilla.
 */
public final class FastModel {
    private FastModel() {}

    /** Returns true when the cube was written; false means vanilla must run (nothing was written). */
    public static boolean compile(ModelPart.Cube cube, PoseStack.Pose pose, VertexConsumer consumer, int lightCoords, int overlayCoords, int color) {
        UvMapping mapping = null;
        VertexConsumer target = consumer;
        if (consumer instanceof SpriteCoordinateExpander expander) {
            mapping = expander.mapping();
            target = expander.delegate();
        }
        if (!(target instanceof FastVertexWriter.Builder builder)) return false;
        FastVertexWriter.Layout layout = builder.anneal$vertexLayout();
        if (layout == null) return false;
        ModelPart.Polygon[] polygons = cube.polygons;
        int count = 0;
        for (ModelPart.Polygon polygon : polygons) count += polygon.vertices().length;
        if (count == 0) return true;
        long p = builder.anneal$reserve(count);
        if (p == 0L) return false;
        int stride = layout.stride();
        int abgr = FastVertexWriter.abgr(color);
        Matrix4f matrix = pose.pose();
        Vector3f scratch = new Vector3f();
        for (ModelPart.Polygon polygon : polygons) {
            Vector3f normal = pose.transformNormal(polygon.normal(), scratch);
            byte nx = FastVertexWriter.normal(normal.x());
            byte ny = FastVertexWriter.normal(normal.y());
            byte nz = FastVertexWriter.normal(normal.z());
            for (ModelPart.Vertex vertex : polygon.vertices()) {
                Vector3f pos = matrix.transformPosition(vertex.worldX(), vertex.worldY(), vertex.worldZ(), scratch);
                float u = vertex.u();
                float v = vertex.v();
                if (mapping != null) {
                    u = mapping.getU(u);
                    v = mapping.getV(v);
                }
                layout.put(p, pos.x(), pos.y(), pos.z(), abgr, u, v, overlayCoords, lightCoords, nx, ny, nz);
                p += stride;
            }
        }
        return true;
    }

}
