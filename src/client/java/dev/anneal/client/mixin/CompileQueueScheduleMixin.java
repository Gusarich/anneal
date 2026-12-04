package dev.anneal.client.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.anneal.client.flow.CompileQueueInbox;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.chunk.SectionTaskDynamicQueue;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** compile_queue_nolock: the dispatcher's adds (schedule, and runTask's re-add) go to the queue's lock-free inbox. */
@Mixin(SectionRenderDispatcher.class)
public abstract class CompileQueueScheduleMixin {
    @WrapOperation(method = {"schedule", "runTask"}, at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/chunk/SectionTaskDynamicQueue;add(Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection$SectionTask;)V"))
    private void anneal$offer(SectionTaskDynamicQueue queue, SectionRenderDispatcher.RenderSection.SectionTask task, Operation<Void> original) {
        if (!CompileQueueInbox.offer(queue, task)) original.call(queue, task);
    }
}
