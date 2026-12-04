package dev.anneal.client.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.anneal.client.development.ScreenOpenTiming;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.screens.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Times each part of {@code Gui.setScreen} for the recorder's {@code screen_open} event (see {@link ScreenOpenTiming}). */
@Mixin(Gui.class)
public abstract class PlayScreenOpenMixin {
    @Inject(method = "setScreen", at = @At("HEAD"))
    private void anneal$screenBegin(Screen screen, CallbackInfo ci) { ScreenOpenTiming.begin(); }

    @Inject(method = "setScreen", at = @At("RETURN"))
    private void anneal$screenEnd(Screen screen, CallbackInfo ci) { ScreenOpenTiming.end(screen); }

    @WrapOperation(method = "setScreen", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/MouseHandler;releaseMouse()V"))
    private void anneal$timeRelease(MouseHandler mouse, Operation<Void> op) {
        long t = System.nanoTime(); op.call(mouse); ScreenOpenTiming.add(ScreenOpenTiming.RELEASE_MOUSE, System.nanoTime() - t);
    }

    @WrapOperation(method = "setScreen", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/screens/Screen;added()V"))
    private void anneal$timeAdded(Screen s, Operation<Void> op) {
        long t = System.nanoTime(); op.call(s); ScreenOpenTiming.add(ScreenOpenTiming.ADDED, System.nanoTime() - t);
    }

    @WrapOperation(method = "setScreen", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/screens/Screen;removed()V"))
    private void anneal$timeRemoved(Screen s, Operation<Void> op) {
        long t = System.nanoTime(); op.call(s); ScreenOpenTiming.add(ScreenOpenTiming.REMOVED, System.nanoTime() - t);
    }

    @WrapOperation(method = "setScreen", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/screens/Screen;init(II)V"))
    private void anneal$timeInit(Screen s, int w, int h, Operation<Void> op) {
        long t = System.nanoTime(); op.call(s, w, h); ScreenOpenTiming.add(ScreenOpenTiming.INIT, System.nanoTime() - t);
    }

    @WrapOperation(method = "setScreen", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/MouseHandler;resyncMousePosition()V"))
    private void anneal$timeResync(MouseHandler mouse, Operation<Void> op) {
        long t = System.nanoTime(); op.call(mouse); ScreenOpenTiming.add(ScreenOpenTiming.RESYNC, System.nanoTime() - t);
    }

    @WrapOperation(method = "setScreen", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;updateTitle()V"))
    private void anneal$timeTitle(Minecraft mc, Operation<Void> op) {
        long t = System.nanoTime(); op.call(mc); ScreenOpenTiming.add(ScreenOpenTiming.TITLE, System.nanoTime() - t);
    }
}
