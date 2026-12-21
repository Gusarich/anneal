package dev.anneal.client.fast;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.util.ARGB;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector3fc;

/**
 * {@code VertexConsumer.putBakedQuad} written straight into a {@code BufferBuilder}: the same
 * per-vertex values as the vanilla default method, one reservation per quad.
 */
public final class FastItem {
    private FastItem() {}

    /** Returns true when the quad was written; false means vanilla must run (nothing was written). */
    public static boolean putBakedQuad(VertexConsumer consumer, PoseStack.Pose pose, BakedQuad quad, QuadInstance instance) {
        if (!(consumer instanceof FastVertexWriter.Builder builder)) return false;
        FastVertexWriter.Layout layout = builder.anneal$vertexLayout();
        if (layout == null) return false;
        Vector3fc normalVec = quad.direction().getUnitVec3f();
        Matrix4f matrix = pose.pose();
        Vector3f normal = pose.transformNormal(normalVec, new Vector3f());
        int lightEmission = quad.materialInfo().lightEmission();
        byte nx = FastVertexWriter.normal(normal.x());
        byte ny = FastVertexWriter.normal(normal.y());
        byte nz = FastVertexWriter.normal(normal.z());
        int overlayCoords = instance.overlayCoords();
        long p = builder.anneal$reserve(4);
        if (p == 0L) return false;
        int baseColor = instance.getColor();
        int stride = layout.stride();
        Vector3f scratch = new Vector3f();
        for (int vertex = 0; vertex < 4; vertex++) {
            Vector3fc position = quad.position(vertex);
            long packedUv = quad.packedUV(vertex);
            int vertexColor = ARGB.scaleRGB(baseColor, instance.getBrightness(vertex));
            int light = instance.getLightCoordsWithEmission(vertex, lightEmission);
            Vector3f pos = matrix.transformPosition(position, scratch);
            float u = UVPair.unpackU(packedUv);
            float v = UVPair.unpackV(packedUv);
            layout.put(p, pos.x(), pos.y(), pos.z(), FastVertexWriter.abgr(vertexColor), u, v, overlayCoords, light, nx, ny, nz);
            p += stride;
        }
        return true;
    }

}
