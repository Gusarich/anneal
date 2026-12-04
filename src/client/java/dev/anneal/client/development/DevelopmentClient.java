package dev.anneal.client.development;

import dev.anneal.client.FrameStatsOverlay;
import dev.anneal.client.bench.FrameCapture;
import dev.anneal.client.bench.SmokeTest;
import dev.anneal.client.bench.BenchmarkRunner;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.minecraft.network.chat.Component;
import static dev.anneal.client.AnnealClient.LOGGER;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.*;
import static com.mojang.brigadier.arguments.IntegerArgumentType.*;

/** Tool startup lives outside the player entrypoint and is excluded from player jars. */
public final class DevelopmentClient {
    private DevelopmentClient(){}
    public static void initializeUi(){dev.anneal.client.ui.UiTest.arm();}
    public static void initialize(){
        // Research, benchmark and test tools: development builds, or Developer Commands under Tools (DevTools).
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            if (!dev.anneal.client.support.DevTools.commands()) return;
            dispatcher.register(
                literal("anneal")
                        .then(literal("hud").executes(ctx -> {
                            boolean shown = FrameStatsOverlay.toggle();
                            ctx.getSource().sendFeedback(Component.literal("Anneal FPS overlay " + (shown ? "on" : "off")));
                            return 1;
                        }))
                        .then(literal("record").executes(ctx -> {
                            ctx.getSource().sendFeedback(Component.literal(dev.anneal.client.play.PlayRecorder.status()));
                            return 1;
                        }))
                        .then(literal("mark")
                                .executes(ctx -> mark(ctx.getSource(), null))
                                .then(argument("note", com.mojang.brigadier.arguments.StringArgumentType.greedyString())
                                        .executes(ctx -> mark(ctx.getSource(), com.mojang.brigadier.arguments.StringArgumentType.getString(ctx, "note")))))
                        .then(literal("fast")
                                .executes(ctx -> fastStatus(ctx.getSource()))
                                .then(argument("path", com.mojang.brigadier.arguments.StringArgumentType.word())
                                        .then(literal("on").executes(ctx -> fast(ctx.getSource(),
                                                com.mojang.brigadier.arguments.StringArgumentType.getString(ctx, "path"), true)))
                                        .then(literal("off").executes(ctx -> fast(ctx.getSource(),
                                                com.mojang.brigadier.arguments.StringArgumentType.getString(ctx, "path"), false)))))
                        .then(literal("test")
                                .then(literal("stop").executes(ctx -> cycle(ctx.getSource(), dev.anneal.client.play.GuidedTest.stop())))
                                .then(literal("list").executes(ctx -> cycle(ctx.getSource(), "Anneal plans in " + dev.anneal.client.play.GuidedTest.plansDir()
                                        + ": " + String.join(", ", dev.anneal.client.play.GuidedTest.planNames()))))
                                .then(argument("plan", com.mojang.brigadier.arguments.StringArgumentType.word())
                                        .suggests((ctx, builder) -> {
                                            dev.anneal.client.play.GuidedTest.planNames().forEach(builder::suggest);
                                            return builder.buildFuture();
                                        })
                                        .executes(ctx -> cycle(ctx.getSource(), dev.anneal.client.play.GuidedTest.startNamed(
                                                com.mojang.brigadier.arguments.StringArgumentType.getString(ctx, "plan"))))))
                        .then(literal("set")
                                .executes(ctx -> cycle(ctx.getSource(), dev.anneal.client.config.LiveSwitches.settingsList()))
                                .then(argument("name", com.mojang.brigadier.arguments.StringArgumentType.word())
                                        .suggests((ctx, builder) -> {
                                            dev.anneal.client.config.LiveSwitches.settingNames().forEach(builder::suggest);
                                            return builder.buildFuture();
                                        })
                                        .executes(ctx -> cycle(ctx.getSource(), dev.anneal.client.config.LiveSwitches.setByName(
                                                com.mojang.brigadier.arguments.StringArgumentType.getString(ctx, "name"), null)))
                                        .then(argument("value", com.mojang.brigadier.arguments.StringArgumentType.word())
                                                .suggests((ctx, builder) -> builder.suggest("on").suggest("off").buildFuture())
                                                .executes(ctx -> cycle(ctx.getSource(), dev.anneal.client.config.LiveSwitches.setByName(
                                                        com.mojang.brigadier.arguments.StringArgumentType.getString(ctx, "name"),
                                                        com.mojang.brigadier.arguments.StringArgumentType.getString(ctx, "value")))))))
                        .then(literal("verify")
                                .executes(ctx -> cycle(ctx.getSource(), dev.anneal.client.play.ExactnessCheck.start(java.util.List.of())))
                                .then(literal("capture").then(argument("tag", com.mojang.brigadier.arguments.StringArgumentType.word()).executes(ctx ->
                                        cycle(ctx.getSource(), dev.anneal.client.play.ExactnessCheck.capture(
                                                com.mojang.brigadier.arguments.StringArgumentType.getString(ctx, "tag"))))))
                                .then(argument("features", com.mojang.brigadier.arguments.StringArgumentType.greedyString()).executes(ctx ->
                                        cycle(ctx.getSource(), dev.anneal.client.play.ExactnessCheck.start(java.util.Arrays.asList(
                                                com.mojang.brigadier.arguments.StringArgumentType.getString(ctx, "features").trim().split("\\s+")))))))
                        .then(literal("uncapped")
                                .executes(ctx -> cycle(ctx.getSource(), dev.anneal.client.metal.MetalPresent.uncappedStatus()))
                                .then(literal("on").executes(ctx -> {
                                    dev.anneal.client.metal.MetalPresent.requestUncapped(true);
                                    return cycle(ctx.getSource(), "Anneal uncapped preview on from the next frame: the FPS overlay shows the render rate, the display stays synced.");
                                }))
                                .then(literal("off").executes(ctx -> {
                                    dev.anneal.client.metal.MetalPresent.requestUncapped(false);
                                    return cycle(ctx.getSource(), "Anneal uncapped preview off from the next frame.");
                                })))
                        .then(literal("occlusion")
                                .executes(ctx -> cycle(ctx.getSource(), dev.anneal.client.metal.OcclusionCulling.status()))
                                .then(literal("off").executes(ctx -> occlusion(ctx.getSource(), dev.anneal.client.metal.OcclusionCulling.Mode.OFF)))
                                .then(literal("cull").executes(ctx -> occlusion(ctx.getSource(), dev.anneal.client.metal.OcclusionCulling.Mode.CULL))))
                        .then(literal("icb")
                                .executes(ctx -> cycle(ctx.getSource(), "Anneal " + dev.anneal.client.metal.IcbMode.status()
                                        + ". /anneal icb <on|off>"))
                                .then(literal("on").executes(ctx -> icb(ctx.getSource(), dev.anneal.client.metal.IcbMode.Mode.ON)))
                                .then(literal("off").executes(ctx -> icb(ctx.getSource(), dev.anneal.client.metal.IcbMode.Mode.OFF))))
                        .then(literal("status").executes(ctx -> {
                            ctx.getSource().sendFeedback(Component.literal(FrameCapture.environment(false).toString()));
                            return 1;
                        }))
                        .then(literal("bench")
                                .then(argument("warmup_seconds", integer(0, 300))
                                        .then(argument("measurement_seconds", integer(1, 300)).executes(ctx -> {
                                            try {
                                                FrameCapture.start(getInteger(ctx, "warmup_seconds"), getInteger(ctx, "measurement_seconds"));
                                                ctx.getSource().sendFeedback(Component.literal("Anneal capture scheduled. Close chat; results go to anneal/benchmarks."));
                                                return 1;
                                            } catch (IllegalStateException e) {
                                                ctx.getSource().sendError(Component.literal(e.getMessage()));
                                                return 0;
                                            }
                                        })))));
        });
        SmokeTest smoke = SmokeTest.load();
        if (smoke != null) {
            dev.anneal.client.flow.EndOfTick.register(smoke::tick);
            ClientLifecycleEvents.CLIENT_STOPPING.register(smoke::restoreOptions);
        }
        BenchmarkRunner benchmark=BenchmarkRunner.load();
        if(benchmark!=null)dev.anneal.client.flow.EndOfTick.register(benchmark::tick);
        // Scripted sessions keep their measured frames and screenshots free of the overlay and recorder.
        boolean scripted = smoke != null || benchmark != null;
        var settings = dev.anneal.client.config.AnnealSettings.get();
        FrameStatsOverlay.configure(!scripted && !Boolean.getBoolean("anneal.noFpsOverlay"));
        FrameStatsOverlay.setMode(settings.hud);
        FrameStatsOverlay.setCorner(settings.hudCorner);
        // The play recorder: when the player turned on "Record sessions", and for a prepared guided test (scripts/live.py).
        var gameDir = net.minecraft.client.Minecraft.getInstance().gameDirectory.toPath();
        boolean testArmed = java.nio.file.Files.exists(gameDir.resolve("anneal-test-once.json"));
        var recordingPolicy = new dev.anneal.client.config.RecordingPolicy(
                !scripted && !Boolean.getBoolean("anneal.noPlayRecorder"),
                dev.anneal.client.support.DevTools.forced(), testArmed);
        boolean recording = recordingPolicy.enabled(settings.devCommands, settings.recordSessions);
        dev.anneal.client.play.PlayRecorder.configure(gameDir, recording);
        dev.anneal.client.ui.Restart.recordingConfigured(recordingPolicy, recording);
        dev.anneal.client.flow.EndOfTick.register(dev.anneal.client.support.StopFile::tick);
        // A prepared anneal-test-once.json runs by itself after the player joins a world.
        if (!scripted) dev.anneal.client.play.GuidedTest.arm(net.minecraft.client.Minecraft.getInstance().gameDirectory.toPath());
        // A prepared anneal-world-once.json creates or opens a singleplayer world from the title screen.
        if (!scripted) dev.anneal.client.play.QuickWorld.arm(net.minecraft.client.Minecraft.getInstance().gameDirectory.toPath());
        dev.anneal.client.flow.EndOfTick.register(dev.anneal.client.play.QuickWorld::tick);
        dev.anneal.client.flow.EndOfTick.register(dev.anneal.client.play.ExactnessCheck::tick);
        dev.anneal.client.flow.EndOfTick.register(dev.anneal.client.play.GuidedTest::tick);
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> dev.anneal.client.play.PlayRecorder.stop());
        dev.anneal.client.flow.EndOfTick.register(dev.anneal.client.play.LeakWatch::tick);
    }

    private static int cycle(net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource source, String message) {
        source.sendFeedback(Component.literal(message));
        return 1;
    }

    private static int occlusion(net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource source, dev.anneal.client.metal.OcclusionCulling.Mode mode) {
        if (!dev.anneal.client.metal.OcclusionCulling.available()) {
            source.sendFeedback(Component.literal("Anneal occlusion culling needs the native backend with fast_terrain (and has not failed this session)."));
            return 0;
        }
        dev.anneal.client.metal.OcclusionCulling.setMode(mode);
        dev.anneal.client.play.PlayRecorder.setting("occlusion", mode.name().toLowerCase(java.util.Locale.ROOT));
        source.sendFeedback(Component.literal("Anneal " + dev.anneal.client.metal.OcclusionCulling.status()
                + ". cull skips drawing hidden terrain (exact: hidden terrain never reaches a pixel)."));
        return 1;
    }

    /** /anneal icb on|off: GPU-encoded terrain ICBs (gpu_indexed_icb launches) or the per-draw loop; exact either way. */
    private static int icb(net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource source, dev.anneal.client.metal.IcbMode.Mode mode) {
        dev.anneal.client.metal.IcbMode.setMode(mode);
        dev.anneal.client.play.PlayRecorder.setting("icb", mode.id());
        source.sendFeedback(Component.literal("Anneal " + dev.anneal.client.metal.IcbMode.status()
                + ". on = GPU-encoded command buffers (less CPU), off = per-draw loop (less GPU)."));
        return 1;
    }

    private static int fastStatus(net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource source) {
        var sb = new StringBuilder("Anneal fast paths:");
        dev.anneal.client.fast.FastPaths.states().forEach((name, on) -> sb.append(' ').append(name).append('=').append(on ? "on" : "off"));
        sb.append(". /anneal fast <model|item|text|index|all> <on|off>");
        source.sendFeedback(Component.literal(sb.toString()));
        return 1;
    }

    private static int fast(net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource source, String path, boolean on) {
        var before = dev.anneal.client.fast.FastPaths.states();
        if (!dev.anneal.client.fast.FastPaths.set(path, on)) {
            source.sendError(Component.literal("Unknown fast path '" + path + "'. Use model, item, text, index or all."));
            return 0;
        }
        dev.anneal.client.fast.FastPaths.states().forEach((name, now) -> {
            if (!now.equals(before.get(name))) dev.anneal.client.play.PlayRecorder.setting("fast." + name, now ? "on" : "off");
        });
        return fastStatus(source);
    }

    private static int mark(net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource source, String note) {
        if (dev.anneal.client.play.PlayRecorder.mark(note)) {
            source.sendFeedback(Component.literal("Anneal mark recorded"));
            return 1;
        }
        source.sendError(Component.literal("Anneal play recorder is not running"));
        return 0;
    }
}
