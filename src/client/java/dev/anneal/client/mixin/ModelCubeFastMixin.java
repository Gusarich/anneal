package dev.anneal.client.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.anneal.client.fast.FastModel;
import dev.anneal.client.fast.FastPaths;
import net.minecraft.client.model.geom.ModelPart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ModelPart.Cube.class)
public class ModelCubeFastMixin {
    @Inject(method = "compile", at = @At("HEAD"), cancellable = true)
    private void anneal$fast(PoseStack.Pose pose, VertexConsumer builder, int lightCoords, int overlayCoords, int color, CallbackInfo ci) {
        if (FastPaths.model() && FastModel.compile((ModelPart.Cube) (Object) this, pose, builder, lightCoords, overlayCoords, color)) ci.cancel();
    }
}
