package dev.anneal.client.mixin;

import com.mojang.blaze3d.vertex.CompactVectorArray;
import dev.anneal.client.fast.SortPoints;
import net.minecraft.client.renderer.StagedVertexBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** The centroid array of each translucent feature draw comes from {@link SortPoints} instead of a new allocation. */
@Mixin(StagedVertexBuffer.class)
public abstract class SortPointsMixin {
    @Redirect(method = "decodeSortingPoints", at = @At(value = "NEW", target = "(I)Lcom/mojang/blaze3d/vertex/CompactVectorArray;"))
    private static CompactVectorArray anneal$reused(int count) {
        return SortPoints.take(count);
    }
}
