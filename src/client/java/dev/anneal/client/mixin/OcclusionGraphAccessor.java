package dev.anneal.client.mixin;

import net.minecraft.client.renderer.SectionOcclusionGraph;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.*;

/** Read-only benchmark observation of the pinned 26.3 visibility worker. */
@Mixin(SectionOcclusionGraph.class)
public interface OcclusionGraphAccessor {
    @Accessor("needsFullUpdate") boolean anneal$needsFullUpdate();
    @Accessor("fullUpdateTask") Future<?> anneal$fullUpdateTask();
    @Accessor("needsFrustumUpdate") AtomicBoolean anneal$needsFrustumUpdate();
    @Accessor("currentGraph") AtomicReference<?> anneal$currentGraph();
}
