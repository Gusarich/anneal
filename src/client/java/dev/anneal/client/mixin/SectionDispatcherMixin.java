package dev.anneal.client.mixin;

import com.mojang.blaze3d.vertex.UberGpuBuffer;
import dev.anneal.client.metal.NativeTerrainAllocation;
import java.lang.reflect.Method;
import java.util.Map;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(SectionRenderDispatcher.class)
public abstract class SectionDispatcherMixin implements NativeTerrainAllocation {
    @Shadow @Final private Map<ChunkSectionLayer, ?> chunkUberBuffers;
    @Unique private static volatile Method anneal$vertexBufferAccessor;

    @Inject(method="dispose",at=@At("HEAD"))
    private void anneal$releaseFaces(CallbackInfo ci){dev.anneal.client.metal.NativeTerrainUpdates.invalidate();}

    @Override
    @SuppressWarnings("unchecked")
    public long anneal$allocationBytes(SectionMesh mesh, ChunkSectionLayer layer) {
        Object ubers = chunkUberBuffers.get(layer);
        if (ubers == null) return 0L;
        try {
            Method accessor = anneal$vertexBufferAccessor;
            if (accessor == null) {
                accessor = ubers.getClass().getDeclaredMethod("vertexBuffer");
                accessor.setAccessible(true);
                anneal$vertexBufferAccessor = accessor;
            }
            var uber = (UberGpuBuffer<SectionMesh>) accessor.invoke(ubers);
            var alloc = uber == null ? null : uber.getAllocation(mesh);
            return alloc == null ? 0L : alloc.getSize();
        } catch (ReflectiveOperationException e) {
            return 0L;
        }
    }
}
