package dev.anneal.client.mixin;

import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import java.util.concurrent.BlockingQueue;

@Mixin(targets="net.minecraft.client.renderer.SectionOcclusionGraph$GraphState")
public interface OcclusionStateAccessor {
    @Accessor("sectionsToPropagateFrom") BlockingQueue<SectionRenderDispatcher.RenderSection> anneal$sectionsToPropagateFrom();
}
