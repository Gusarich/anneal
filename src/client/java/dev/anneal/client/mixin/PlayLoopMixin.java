package dev.anneal.client.mixin;

import dev.anneal.client.play.PlayStages;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Gameplay-recorder scopes for main-loop work outside GameRenderer: events, packets, tasks, ticks, surface calls.
 */
@Mixin(Minecraft.class)
public abstract class PlayLoopMixin {
    @Inject(method="run()V",at=@At(value="INVOKE",target="Lcom/mojang/blaze3d/systems/RenderSystem;pollEvents(Lcom/mojang/blaze3d/platform/SDLEventHandler;)V"))
    private void anneal$eventsBegin(CallbackInfo ci){
        PlayStages.begin(PlayStages.EVENTS);
    }
    @Inject(method="run()V",at=@At(value="INVOKE",target="Lcom/mojang/blaze3d/systems/RenderSystem;pollEvents(Lcom/mojang/blaze3d/platform/SDLEventHandler;)V",shift=At.Shift.AFTER))
    private void anneal$eventsEnd(CallbackInfo ci){PlayStages.end(PlayStages.EVENTS);}

    @Inject(method="runTick(Z)V",at=@At(value="INVOKE",target="Lnet/minecraft/network/PacketProcessor;processQueuedPackets()V"))
    private void anneal$packetsBegin(CallbackInfo ci){PlayStages.begin(PlayStages.PACKETS);}
    @Inject(method="runTick(Z)V",at=@At(value="INVOKE",target="Lnet/minecraft/network/PacketProcessor;processQueuedPackets()V",shift=At.Shift.AFTER))
    private void anneal$packetsEnd(CallbackInfo ci){PlayStages.end(PlayStages.PACKETS);}

    @Inject(method="runTick(Z)V",at=@At(value="INVOKE",target="Lnet/minecraft/client/Minecraft;runAllTasks()V"))
    private void anneal$tasksBegin(CallbackInfo ci){PlayStages.begin(PlayStages.TASKS);}
    @Inject(method="runTick(Z)V",at=@At(value="INVOKE",target="Lnet/minecraft/client/Minecraft;runAllTasks()V",shift=At.Shift.AFTER))
    private void anneal$tasksEnd(CallbackInfo ci){PlayStages.end(PlayStages.TASKS);}

    @Inject(method="runTick(Z)V",at=@At(value="INVOKE",target="Lnet/minecraft/client/resources/model/sprite/AtlasManager;tick()V"))
    private void anneal$texturesBegin(CallbackInfo ci){PlayStages.begin(PlayStages.TEXTURES);}
    @Inject(method="runTick(Z)V",at=@At(value="INVOKE",target="Lnet/minecraft/client/resources/model/sprite/AtlasManager;tick()V",shift=At.Shift.AFTER))
    private void anneal$texturesEnd(CallbackInfo ci){PlayStages.end(PlayStages.TEXTURES);}

    @Inject(method="runTick(Z)V",at=@At(value="INVOKE",target="Lnet/minecraft/client/Minecraft;tick()V"))
    private void anneal$tickBegin(CallbackInfo ci){PlayStages.count(PlayStages.TICKS);PlayStages.begin(PlayStages.TICK);}
    @Inject(method="runTick(Z)V",at=@At(value="INVOKE",target="Lnet/minecraft/client/Minecraft;tick()V",shift=At.Shift.AFTER))
    private void anneal$tickEnd(CallbackInfo ci){PlayStages.end(PlayStages.TICK);}

    @Inject(method="runTick(Z)V",at=@At(value="INVOKE",target="Lnet/minecraft/client/sounds/SoundManager;updateSource(Lnet/minecraft/client/Camera;)V"))
    private void anneal$soundBegin(CallbackInfo ci){PlayStages.begin(PlayStages.SOUND);}
    @Inject(method="runTick(Z)V",at=@At(value="INVOKE",target="Lnet/minecraft/client/sounds/SoundManager;updateSource(Lnet/minecraft/client/Camera;)V",shift=At.Shift.AFTER))
    private void anneal$soundEnd(CallbackInfo ci){PlayStages.end(PlayStages.SOUND);}

    @Inject(method="renderFrame(Z)V",at=@At(value="INVOKE",target="Lcom/mojang/renderpearl/api/device/GpuSurface;acquireNextTexture()V"))
    private void anneal$acquireBegin(CallbackInfo ci){PlayStages.begin(PlayStages.ACQUIRE);}
    @Inject(method="renderFrame(Z)V",at=@At(value="INVOKE",target="Lcom/mojang/renderpearl/api/device/GpuSurface;acquireNextTexture()V",shift=At.Shift.AFTER))
    private void anneal$acquireEnd(CallbackInfo ci){PlayStages.end(PlayStages.ACQUIRE);}

    @Inject(method="renderFrame(Z)V",at=@At(value="INVOKE",target="Lcom/mojang/blaze3d/systems/RenderSystem;executePendingTasks()V"))
    private void anneal$pendingBegin(CallbackInfo ci){PlayStages.begin(PlayStages.PENDING_TASKS);}
    @Inject(method="renderFrame(Z)V",at=@At(value="INVOKE",target="Lcom/mojang/blaze3d/systems/RenderSystem;executePendingTasks()V",shift=At.Shift.AFTER))
    private void anneal$pendingEnd(CallbackInfo ci){PlayStages.end(PlayStages.PENDING_TASKS);}

    @Inject(method="renderFrame(Z)V",at=@At(value="INVOKE",target="Lcom/mojang/renderpearl/api/device/GpuSurface;blitFromTexture(Lcom/mojang/renderpearl/api/commands/CommandEncoder;Lcom/mojang/renderpearl/api/textures/GpuTextureView;)V"))
    private void anneal$blitBegin(CallbackInfo ci){PlayStages.begin(PlayStages.BLIT);}
    @Inject(method="renderFrame(Z)V",at=@At(value="INVOKE",target="Lcom/mojang/renderpearl/api/device/GpuSurface;blitFromTexture(Lcom/mojang/renderpearl/api/commands/CommandEncoder;Lcom/mojang/renderpearl/api/textures/GpuTextureView;)V",shift=At.Shift.AFTER))
    private void anneal$blitEnd(CallbackInfo ci){PlayStages.end(PlayStages.BLIT);}

    @Inject(method="renderFrame(Z)V",at=@At(value="INVOKE",target="Lcom/mojang/renderpearl/api/commands/CommandEncoder;submit()V"))
    private void anneal$submitBegin(CallbackInfo ci){PlayStages.begin(PlayStages.SUBMIT);}
    @Inject(method="renderFrame(Z)V",at=@At(value="INVOKE",target="Lcom/mojang/renderpearl/api/commands/CommandEncoder;submit()V",shift=At.Shift.AFTER))
    private void anneal$submitEnd(CallbackInfo ci){PlayStages.end(PlayStages.SUBMIT);}

    @Inject(method="renderFrame(Z)V",at=@At(value="INVOKE",target="Lcom/mojang/renderpearl/api/device/GpuSurface;present()V"))
    private void anneal$presentBegin(CallbackInfo ci){PlayStages.begin(PlayStages.PRESENT);}
    @Inject(method="renderFrame(Z)V",at=@At(value="INVOKE",target="Lcom/mojang/renderpearl/api/device/GpuSurface;present()V",shift=At.Shift.AFTER))
    private void anneal$presentEnd(CallbackInfo ci){PlayStages.end(PlayStages.PRESENT);}
}
