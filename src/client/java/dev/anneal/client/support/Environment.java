package dev.anneal.client.support;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.systems.RenderSystem;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.time.Instant;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;

/** Runtime facts shared by session records, reports and benchmark captures. */
public final class Environment {
    private Environment() {}

    /** A failed section leaves its error in the snapshot. Safe in every Anneal mode. */
    public static JsonObject snapshot() {
        var out = new JsonObject();
        out.addProperty("timestamp", Instant.now().toString());
        section(out, "versions", () -> {
            out.addProperty("minecraft", Minecraft.getInstance().getLaunchedVersion());
            out.addProperty("anneal", FabricLoader.getInstance().getModContainer("anneal").orElseThrow()
                    .getMetadata().getVersion().getFriendlyString());
            out.addProperty("java", System.getProperty("java.runtime.version"));
            out.addProperty("java_vm", System.getProperty("java.vm.name"));
            out.addProperty("os", System.getProperty("os.name") + " " + System.getProperty("os.version"));
            out.addProperty("arch", System.getProperty("os.arch"));
        });
        section(out, "jvm", () -> {
            out.addProperty("max_heap_bytes", Runtime.getRuntime().maxMemory());
            out.addProperty("used_heap_bytes", Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory());
            out.addProperty("system_load_average", ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage());
            long count = 0, millis = 0;
            for (var gc : ManagementFactory.getGarbageCollectorMXBeans()) {
                count += Math.max(0, gc.getCollectionCount());
                millis += Math.max(0, gc.getCollectionTime());
            }
            out.addProperty("gc_count", count);
            out.addProperty("gc_millis", millis);
            out.addProperty("process_cpu_seconds", ProcessHandle.current().info().totalCpuDuration()
                    .orElse(Duration.ZERO).toNanos() / 1e9);
        });
        section(out, "video", () -> {
            var mc = Minecraft.getInstance();
            out.addProperty("fov_degrees", mc.options.fov().get());
            out.addProperty("view_bobbing", mc.options.bobView().get());
            out.addProperty("improved_transparency", mc.options.improvedTransparency().get());
            out.addProperty("ambient_occlusion", mc.options.ambientOcclusion().get());
            out.addProperty("cloud_status", mc.options.cloudStatus().get().toString());
            out.addProperty("cloud_range", mc.options.cloudRange().get());
            out.addProperty("mipmap_levels", mc.options.mipmapLevels().get());
            out.addProperty("vsync", mc.options.enableVsync().get());
            out.addProperty("fps_limit", mc.options.framerateLimit().get());
            int limiter = mc.getFramerateLimitTracker().getFramerateLimit();
            out.addProperty("limiter_target_fps", limiter);
            out.addProperty("limiter_bypassed", false);
            out.addProperty("effective_fps_limit", limiter);
            out.addProperty("frame_pacing", "game_limiter_and_surface");
            out.addProperty("throttle_reason", mc.getFramerateLimitTracker().getThrottleReason().name());
            out.addProperty("render_distance", mc.options.getEffectiveRenderDistance());
            out.addProperty("simulation_distance", mc.options.simulationDistance().get());
            out.addProperty("singleplayer", mc.hasSingleplayerServer());
        });
        section(out, "device", () -> {
            var device = RenderSystem.getDevice().getDeviceInfo();
            out.addProperty("backend", "Metal".equals(device.backendName()) ? "Anneal Metal" : device.backendName());
            out.addProperty("gpu", device.name());
            out.addProperty("driver", device.driverInfo());
            out.addProperty("device_features", device.features().toString());
            out.addProperty("gpu_timestamp_period_ns", device.timestampPeriod());
        });
        section(out, "framebuffer", () -> {
            var window = Minecraft.getInstance().getWindow();
            var size = window.queryFramebufferSize();
            out.addProperty("framebuffer_width", size.width());
            out.addProperty("framebuffer_height", size.height());
            out.addProperty("pixel_density", window.getPixelDensity());
        });
        section(out, "mods", () -> {
            var mods = new JsonArray();
            FabricLoader.getInstance().getAllMods().stream()
                    .sorted(java.util.Comparator.comparing(m -> m.getMetadata().getId()))
                    .forEach(m -> mods.add(m.getMetadata().getId() + "@" + m.getMetadata().getVersion().getFriendlyString()));
            out.add("mods", mods);
        });
        if (AnnealMode.active()) section(out, "native_diagnostics", () ->
                out.add("native_diagnostics", dev.anneal.client.metal.MetalMetrics.diagnostics()));
        return out;
    }

    private static void section(JsonObject out, String name, Runnable capture) {
        try {
            capture.run();
        } catch (RuntimeException | LinkageError e) {
            out.addProperty(name + "_error", e.toString());
        }
    }
}
