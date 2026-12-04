package dev.anneal.client.mixin;

import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.anneal.client.fast.FastPaths;
import dev.anneal.client.fast.FastText;
import dev.anneal.client.fast.FastVertexWriter;
import net.minecraft.client.gui.font.glyphs.BakedSheetGlyph;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(BakedSheetGlyph.class)
public class BakedSheetGlyphFastMixin implements FastText.Sheet {
    @Shadow @Final private float u0;
    @Shadow @Final private float u1;
    @Shadow @Final private float v0;
    @Shadow @Final private float v1;
    @Shadow @Final private float left;
    @Shadow @Final private float right;
    @Shadow @Final private float up;
    @Shadow @Final private float down;

    @Inject(method = "render(ZFFFLorg/joml/Matrix4fc;Lcom/mojang/blaze3d/vertex/VertexConsumer;IZI)V", at = @At("HEAD"), cancellable = true)
    private void anneal$fast(boolean italic, float x, float y, float z, Matrix4fc pose, VertexConsumer builder, int color, boolean bold,
            int packedLightCoords, CallbackInfo ci) {
        if (FastPaths.text() && FastText.glyph(builder, pose, italic, x, y, z, color, bold, packedLightCoords, u0, u1, v0, v1, left, right, up, down)) ci.cancel();
    }

    @Override
    public void anneal$write(FastVertexWriter.Layout layout, long p, Matrix4fc pose, boolean italic, float x, float y, float z, int color, boolean bold,
            int packedLightCoords, Vector3f scratch) {
        FastText.write(layout, p, pose, italic, x, y, z, color, bold, packedLightCoords, u0, u1, v0, v1, left, right, up, down, scratch);
    }
}
