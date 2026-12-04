package dev.anneal.client.bench;

import com.google.gson.*;
import com.mojang.blaze3d.platform.Window;
import net.fabricmc.loader.api.FabricLoader;
import org.lwjgl.sdl.*;
import org.lwjgl.system.MemoryStack;
import java.nio.IntBuffer;
import java.nio.file.*;
import java.util.*;

/** Explicit opt-in placement, before the benchmark window's first presentation. */
public final class BenchmarkDisplay {
    private static final JsonObject settings = readSettings();
    private static final String requested = settings.has("display") ? settings.get("display").getAsString() : null;
    private static int selected;
    private BenchmarkDisplay() {}

    private static JsonObject readSettings() {
        Path path = FabricLoader.getInstance().getGameDir().resolve("anneal-window-options.json");
        if (!Files.exists(path)) return new JsonObject();
        try {
            JsonObject object = JsonParser.parseString(Files.readString(path)).getAsJsonObject();
            String name = object.get("display").getAsString();
            if (name.isBlank() || name.length() > 120) throw new IllegalArgumentException("Invalid display name");
            if (object.has("high_dpi") && (!object.get("high_dpi").isJsonPrimitive() || !object.getAsJsonPrimitive("high_dpi").isBoolean()))
                throw new IllegalArgumentException("high_dpi must be boolean");
            return object;
        } catch (Exception e) { throw new IllegalStateException("Invalid Anneal display request", e); }
    }

    public static long windowFlags(long flags) {
        // The launcher sets this before SDL video initialization: Cocoa caches
        // allow_spaces there. Setting it only now would be too late in SDL 3.4.
        if (settings.has("mac_fullscreen_spaces") && !settings.get("mac_fullscreen_spaces").getAsBoolean()
                && !"0".equals(SDLHints.SDL_GetHint(SDLHints.SDL_HINT_VIDEO_MAC_FULLSCREEN_SPACES)))
            throw new IllegalStateException("Benchmark launcher must disable fullscreen Spaces before SDL initializes");
        return settings.has("high_dpi") && !settings.get("high_dpi").getAsBoolean()
                ? flags & ~SDLVideo.SDL_WINDOW_HIGH_PIXEL_DENSITY : flags;
    }

    public static void prepare(long window) {
        requireTarget(window);
        if (requested != null && !SDLVideo.SDL_RaiseWindow(window))
            throw new IllegalStateException("Cannot bring benchmark window forward: " + SDLError.SDL_GetError());
    }

    public static int select(int fallback) {
        if (requested == null) return fallback;
        if (selected != 0) return selected;
        IntBuffer displays = SDLVideo.SDL_GetDisplays();
        if (displays == null) throw new IllegalStateException("Cannot enumerate requested display");
        List<String> available = new ArrayList<>();
        try {
            for (int i = 0; i < displays.limit(); i++) {
                int id = displays.get(i);
                String name = Objects.requireNonNullElse(SDLVideo.SDL_GetDisplayName(id), "unknown");
                available.add(name);
                if (name.equalsIgnoreCase(requested)) {
                    if (selected != 0) throw new IllegalStateException("Ambiguous display name: " + requested);
                    selected = id;
                }
            }
        } finally { SDLStdinc.SDL_free(displays); }
        if (selected == 0) throw new IllegalStateException("Requested display not found: " + requested + "; available=" + available);
        return selected;
    }

    public static void position(long window) {
        if (requested == null) return;
        int display = select(SDLVideo.SDL_GetPrimaryDisplay());
        int center = SDLVideo.SDL_WINDOWPOS_CENTERED_DISPLAY(display);
        if (!SDLVideo.SDL_SetWindowPosition(window, center, center) || !SDLVideo.SDL_SyncWindow(window))
            throw new IllegalStateException("Cannot place benchmark on " + requested + ": " + SDLError.SDL_GetError());
        requireTarget(window);
    }

    public static boolean setPosition(long window, int x, int y) {
        if (requested == null) return SDLVideo.SDL_SetWindowPosition(window, x, y);
        position(window);
        return true;
    }

    public static void requireTarget(long window) {
        if (requested != null && SDLVideo.SDL_GetDisplayForWindow(window) != select(0))
            throw new IllegalStateException("Benchmark moved away from requested display " + requested);
    }

    public static JsonObject snapshot(Window window) {
        JsonObject out = new JsonObject();
        int display = SDLVideo.SDL_GetDisplayForWindow(window.handle());
        out.addProperty("requested_name", requested);
        out.addProperty("name", SDLVideo.SDL_GetDisplayName(display));
        out.addProperty("sdl_id", display);
        out.addProperty("target_matches", requested == null || display == select(0));
        out.addProperty("fullscreen", (SDLVideo.SDL_GetWindowFlags(window.handle()) & SDLVideo.SDL_WINDOW_FULLSCREEN) != 0);
        out.addProperty("exclusive", window.isExclusiveFullscreen());
        out.addProperty("mac_fullscreen_spaces_hint", SDLHints.SDL_GetHint(SDLHints.SDL_HINT_VIDEO_MAC_FULLSCREEN_SPACES));
        out.addProperty("high_dpi_requested", !settings.has("high_dpi") || settings.get("high_dpi").getAsBoolean());
        out.addProperty("high_dpi_window_flag", (SDLVideo.SDL_GetWindowFlags(window.handle()) & SDLVideo.SDL_WINDOW_HIGH_PIXEL_DENSITY) != 0);
        SDL_DisplayMode mode = SDLVideo.SDL_GetCurrentDisplayMode(display);
        if (mode != null) {
            out.addProperty("desktop_width", mode.w()); out.addProperty("desktop_height", mode.h());
            out.addProperty("desktop_refresh_hz", mode.refresh_rate());
            out.addProperty("desktop_pixel_density", mode.pixel_density());
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            SDL_Rect bounds = SDL_Rect.malloc(stack);
            if (SDLVideo.SDL_GetDisplayBounds(display, bounds)) {
                JsonArray b = new JsonArray(); b.add(bounds.x()); b.add(bounds.y()); b.add(bounds.w()); b.add(bounds.h());
                out.add("desktop_logical_bounds", b);
            }
        }
        return out;
    }
}
