package dev.anneal.client;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.minecraft.network.chat.Component;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class AnnealClient implements ClientModInitializer {
    public static final Logger LOGGER = LoggerFactory.getLogger("anneal");

    /** Opens the settings on the next tick: the chat screen that ran the command closes itself after running it. */
    private static int openSettings() {
        var mc = net.minecraft.client.Minecraft.getInstance();
        mc.schedule(() -> mc.gui.setScreen(new dev.anneal.client.ui.AnnealSettingsScreen(null)));
        return 1;
    }

    @Override
    public void onInitializeClient() {
        // Anneal's own UI works in every mode: a player whose Anneal is off can read why and switch it back on.
        dev.anneal.client.ui.AnnealUi.install();
        if(dev.anneal.BuildProfile.DEVELOPMENT)dev.anneal.client.development.DevelopmentClient.initializeUi();
        // The daily update check runs in every mode, since an update can also fix a failed start. It only offers.
        dev.anneal.client.update.Updater.start();
        // /anneal (or /anneal settings) opens the settings; /anneal report saves a report. Every mode, every build.
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> dispatcher.register(
                literal("anneal")
                        .executes(ctx -> openSettings())
                        .then(literal("settings").executes(ctx -> openSettings()))
                        .then(literal("report").executes(ctx -> {
                            dev.anneal.client.support.DiagnosticsReport.createAndShow();
                            return 1;
                        }))));
        boolean firstRun = dev.anneal.client.config.AnnealSettings.get().firstLaunch();
        if (!dev.anneal.client.support.AnnealMode.active()) {
            dev.anneal.client.support.AnnealMode.notifyInactive();
            return;
        }
        if (firstRun) {
            dev.anneal.client.config.AnnealSettings.get().save();
            dev.anneal.client.support.Notices.info("welcome", "Anneal is on: Metal renderer",
                    "Open its settings " + dev.anneal.client.ui.AnnealUi.whereSettings() + ", or type /anneal.");
        }
        // Sampler-only mode (AnnealMixinPlugin): the recorder, guided tests and offscreen sink, nothing else.
        if (dev.anneal.BuildProfile.DEVELOPMENT&&java.nio.file.Files.exists(net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir().resolve("anneal-sampler-only.txt"))) {
            LOGGER.info("Anneal sampler-only mode: gameplay recorder, guided tests and the shared offscreen sink only");
        }
        LOGGER.info("Anneal {} on {} {} ({}), Java {}", dev.anneal.client.support.AnnealVersion.full(),
                System.getProperty("os.name"), System.getProperty("os.version"), System.getProperty("os.arch"),
                System.getProperty("java.version"));
        net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry.addLast(
                net.minecraft.resources.Identifier.fromNamespaceAndPath("anneal", "frame_stats"), FrameStatsOverlay::extract);
        if(dev.anneal.BuildProfile.DEVELOPMENT)dev.anneal.client.development.DevelopmentClient.initialize();
        else {
            var settings=dev.anneal.client.config.AnnealSettings.get();
            FrameStatsOverlay.configure(true);
            FrameStatsOverlay.setMode(settings.hud);
            FrameStatsOverlay.setCorner(settings.hudCorner);
        }
        dev.anneal.client.flow.EndOfTick.register(dev.anneal.client.metal.VsyncPolicy::tick);
        dev.anneal.client.flow.EndOfTick.register(dev.anneal.client.metal.GpuKeepWarm::tick);
        dev.anneal.client.flow.EndOfTick.register(dev.anneal.client.metal.PipelinePrewarm::tick);
        dev.anneal.client.flow.EndOfTick.register(dev.anneal.client.metal.NativeTerrainUpdates::tick);
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> FrameStatsOverlay.configure(false));
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> dev.anneal.client.metal.MetalMetrics.stopPresentationFeed());
    }
}
