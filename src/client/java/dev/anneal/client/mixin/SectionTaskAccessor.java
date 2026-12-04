package dev.anneal.client.mixin;

import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import java.util.concurrent.atomic.AtomicBoolean;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(SectionRenderDispatcher.RenderSection.SectionTask.class)
public interface SectionTaskAccessor {
    @Accessor("isCancelled") AtomicBoolean anneal$cancellation();
}
