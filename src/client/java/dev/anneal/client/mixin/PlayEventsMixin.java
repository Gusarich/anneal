package dev.anneal.client.mixin;

import com.mojang.blaze3d.platform.SDLEventHandler;
import dev.anneal.client.play.PlayStages;
import org.lwjgl.sdl.SDLEvents;
import org.lwjgl.sdl.SDL_Event;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Recorder attribution for the OS event poll: time inside {@code SDL_PollEvent} (stage {@code events_os}, nested in
 * {@code events}; the rest of {@code events} is Minecraft's own handlers), events polled and key events.
 * This development hook records the original poll without changing its result.
 */
@Mixin(SDLEventHandler.class)
public abstract class PlayEventsMixin {
    @Redirect(method = "pollEvents", at = @At(value = "INVOKE", target = "Lorg/lwjgl/sdl/SDLEvents;SDL_PollEvent(Lorg/lwjgl/sdl/SDL_Event;)Z"))
    private boolean anneal$poll(SDL_Event event) {
        PlayStages.begin(PlayStages.EVENTS_OS);
        boolean got = SDLEvents.SDL_PollEvent(event);
        PlayStages.end(PlayStages.EVENTS_OS);
        if (got) {
            PlayStages.count(PlayStages.EVENT_COUNT);
            int type = event.type();
            if (type == 768 || type == 769) PlayStages.count(PlayStages.KEY_EVENTS);
        }
        return got;
    }
}
