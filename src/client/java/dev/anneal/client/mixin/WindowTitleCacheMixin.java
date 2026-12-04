package dev.anneal.client.mixin;

import com.mojang.blaze3d.platform.Window;
import dev.anneal.client.play.ScreenOpen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Skips {@code SDL_SetWindowTitle} when the title is unchanged ({@code screen_open_fixes}). Vanilla re-sets it on
 * every screen change; on macOS that is an AppKit window call on the render thread.
 */
@Mixin(Window.class)
public abstract class WindowTitleCacheMixin {
    @Unique private String anneal$lastTitle;

    @Inject(method = "setTitle", at = @At("HEAD"), cancellable = true)
    private void anneal$skipSameTitle(String title, CallbackInfo ci) {
        if (ScreenOpen.fixes() && title != null && title.equals(anneal$lastTitle)) {
            ScreenOpen.titleSkipped();
            ci.cancel();
            return;
        }
        anneal$lastTitle = title;
    }
}
