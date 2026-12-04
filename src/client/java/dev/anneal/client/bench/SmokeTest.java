package dev.anneal.client.bench;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonParser;
import dev.anneal.client.AnnealClient;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;

import java.nio.file.Files;
import java.nio.file.Path;

/** Explicit, one-shot development test. Inert unless anneal-smoke-request.json exists. */
public final class SmokeTest {
    private final String worldName;
    private final long seed;
    private final boolean exit;
    private boolean creating, capturing, finished;
    private int readyTicks;
    private Boolean originalPauseOnLostFocus;
    private long startedAt;

    private SmokeTest(String worldName, long seed, boolean exit) {
        this.worldName = worldName; this.seed = seed; this.exit = exit;
    }

    public static SmokeTest load() {
        Path dir = FabricLoader.getInstance().getGameDir();
        Path request = dir.resolve("anneal-smoke-request.json");
        if (!Files.exists(request)) return null;
        try {
            var j = JsonParser.parseString(Files.readString(request)).getAsJsonObject();
            String name = j.get("world_name").getAsString();
            if (!name.matches("[A-Za-z0-9 _-]{1,64}") || Files.exists(dir.resolve("saves").resolve(name))) {
                throw new IllegalArgumentException("Smoke test requires a fresh, safe world name");
            }
            SmokeTest test = new SmokeTest(name, j.get("seed").getAsLong(), j.get("exit_when_done").getAsBoolean());
            Files.move(request, request.resolveSibling("anneal-smoke-consumed-" + System.currentTimeMillis() + ".json"));
            AnnealClient.LOGGER.info("Anneal smoke test armed for fresh creative world {}", name);
            return test;
        } catch (Exception e) {
            AnnealClient.LOGGER.error("Anneal smoke request rejected", e);
            return null;
        }
    }

    public void tick(Minecraft mc) {
        if (finished) return;
        if (originalPauseOnLostFocus == null) {
            originalPauseOnLostFocus = mc.options.pauseOnLostFocus;
            mc.options.pauseOnLostFocus = false;
            startedAt = System.nanoTime();
        }
        if (System.nanoTime() - startedAt > 180_000_000_000L) {
            finished = true;
            restoreOptions(mc);
            AnnealClient.LOGGER.error("ANNEAL_SMOKE_FAIL: timed out after 180 seconds");
            if (exit) mc.stop();
            return;
        }
        if (!creating && mc.isGameLoadFinished() && mc.gui.screen() instanceof TitleScreen) {
            creating = true;
            var settings = new LevelSettings(worldName, GameType.CREATIVE,
                    new LevelSettings.DifficultySettings(Difficulty.PEACEFUL, false, false),
                    true, WorldDataConfiguration.DEFAULT);
            mc.createWorldOpenFlows().createFreshLevel(worldName, settings,
                    new WorldOptions(seed, true, false), WorldPresets::createNormalWorldDimensions, mc.gui.screen());
            return;
        }
        if (mc.level == null || mc.player == null || mc.gui.screen() != null) return;
        if (!mc.hasSingleplayerServer() || mc.gameMode.getPlayerMode() != GameType.CREATIVE) {
            finished = true;
            restoreOptions(mc);
            AnnealClient.LOGGER.error("Anneal smoke test did not reach singleplayer creative mode");
            if (exit) mc.stop();
            return;
        }
        if (!capturing && ++readyTicks >= 60) {
            capturing = true;
            FrameCapture.start(10, 10);
        }
        if (capturing && !FrameCapture.isActive() && FrameCapture.lastResult() != null) {
            finished = true;
            var report = FrameCapture.environment();
            report.addProperty("world_name", worldName);
            report.addProperty("seed", seed);
            report.addProperty("result", "singleplayer creative world reached; capture completed");
            Path out = FrameCapture.lastResult();
            Screenshot.takeScreenshot(mc.gameRenderer.mainRenderTarget(), image -> {
                try (image) {
                    image.writeToFile(out.resolve("world.png"));
                    Files.writeString(out.resolve("smoke.json"), new GsonBuilder().setPrettyPrinting().create().toJson(report));
                    AnnealClient.LOGGER.info("ANNEAL_SMOKE_PASS: {}", out);
                    mc.execute(() -> {
                        restoreOptions(mc);
                        // stop() only requests termination. The main loop releases the acquired
                        // surface before close(); exitWorldAndClose() would close it mid-frame.
                        if (exit) mc.stop();
                    });
                } catch (Exception e) {
                    mc.execute(() -> {
                        restoreOptions(mc);
                        if (exit) mc.stop();
                    });
                    AnnealClient.LOGGER.error("Anneal smoke artifact export failed", e);
                }
            });
        }
    }

    public void restoreOptions(Minecraft mc) {
        if (originalPauseOnLostFocus != null) {
            mc.options.pauseOnLostFocus = originalPauseOnLostFocus;
            mc.options.save();
            originalPauseOnLostFocus = null;
        }
    }
}
