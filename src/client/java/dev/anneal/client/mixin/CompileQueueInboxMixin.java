package dev.anneal.client.mixin;

import dev.anneal.client.flow.CompileQueueInbox;
import java.util.List;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.chunk.SectionTaskDynamicQueue;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * compile_queue_nolock (see {@link CompileQueueInbox}): a lock-free inbox in front of the task list. {@code poll} and
 * {@code clear} are synchronized, so the drain at their head runs inside the monitor. The drain always runs, so tasks
 * left in the inbox after the switch is turned off are still served.
 */
@Mixin(SectionTaskDynamicQueue.class)
public abstract class CompileQueueInboxMixin implements CompileQueueInbox.Owner {
    @Shadow @Final private List<SectionRenderDispatcher.RenderSection.SectionTask> tasks;
    @Unique private final CompileQueueInbox.Inbox<SectionRenderDispatcher.RenderSection.SectionTask> anneal$inbox = new CompileQueueInbox.Inbox<>();

    @Override
    public void anneal$offer(Object task) { anneal$inbox.offer((SectionRenderDispatcher.RenderSection.SectionTask) task); }

    @Override
    public int anneal$inboxSize() { return anneal$inbox.size(); }

    @Inject(method = "poll", at = @At("HEAD"))
    private void anneal$drainBeforePoll(CallbackInfoReturnable<?> cir) { anneal$inbox.drainTo(tasks); }

    @Inject(method = "clear", at = @At("HEAD"))
    private void anneal$drainBeforeClear(CallbackInfo ci) { anneal$inbox.drainTo(tasks); }

    @Inject(method = "size", at = @At("RETURN"), cancellable = true)
    private void anneal$sizeWithInbox(CallbackInfoReturnable<Integer> cir) { cir.setReturnValue(cir.getReturnValueI() + anneal$inbox.size()); }
}
