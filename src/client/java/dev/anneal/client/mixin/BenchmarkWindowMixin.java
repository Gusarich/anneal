package dev.anneal.client.mixin;

import com.mojang.blaze3d.platform.Window;
import dev.anneal.client.bench.BenchmarkDisplay;
import org.lwjgl.sdl.SDLVideo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Window.class)
abstract class BenchmarkWindowMixin {
    @ModifyArg(method="createWindow", at=@At(value="INVOKE", target="Lcom/mojang/renderpearl/api/device/GpuBackend;createWindow(Ljava/lang/String;IIJ)J"), index=3)
    private long anneal$density(long flags) { return BenchmarkDisplay.windowFlags(flags); }

    @Redirect(method="setWindowSizeAndPosition", at=@At(value="INVOKE", target="Lorg/lwjgl/sdl/SDLVideo;SDL_SetWindowPosition(JII)Z"))
    private boolean anneal$position(long window, int x, int y) { return BenchmarkDisplay.setPosition(window, x, y); }

    @Inject(method="createWindow", at=@At("RETURN"))
    private void anneal$placeWindow(CallbackInfoReturnable<Long> result) { BenchmarkDisplay.position(result.getReturnValue()); }
}
