package dev.anneal.client.mixin;

import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexSorting;
import dev.anneal.client.fast.FastIndex;
import dev.anneal.client.fast.FastPaths;
import java.nio.ByteBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MeshData.SortState.class)
public class SortStateFastMixin {
    @Inject(method = "writeSortedIndexBuffer", at = @At("HEAD"), cancellable = true)
    private void anneal$fast(ByteBuffer target, VertexSorting sorting, CallbackInfo ci) {
        if (FastPaths.index() && FastIndex.write((MeshData.SortState) (Object) this, target, sorting)) ci.cancel();
    }
}
