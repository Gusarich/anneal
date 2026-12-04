package dev.anneal.client.play;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.anneal.client.AnnealClient;
import dev.anneal.client.metal.MetalPresent;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;

/**
 * One launch, no commands: {@value #FILE} in the game directory names a singleplayer world. From the
 * title screen the client opens it, or creates it as a fresh creative world (peaceful, cheats on, the
 * given seed), and optionally turns on uncapped preview once the player is in. The file is deleted
 * when the world starts opening, so it acts once. Ordinary launches only (not scripted sessions).
 */
public final class QuickWorld {
    public static final String FILE = "anneal-world-once.json";

    private static Path armedFile;
    private static String name;
    private static long seed;
    private static boolean uncapped, opening, announced;
    private static java.util.List<String> verify = java.util.List.of();
    private static int verifyDelay = -1;
    private static int inWorldTicks;

    private QuickWorld() {}

    public static void arm(Path gameDir) {
        Path file = gameDir.resolve(FILE);
        if (!Files.isRegularFile(file)) return;
        try {
            JsonObject o = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
            name = o.get("name").getAsString();
            if (!name.matches("[A-Za-z0-9_.-]{1,64}")) throw new IllegalArgumentException("world name must be letters, digits, _ . - (folder name)");
            seed = o.has("seed") ? o.get("seed").getAsLong() : 0L;
            uncapped = o.has("uncapped") && o.get("uncapped").getAsBoolean();
            if (o.has("verify")) {
                var list = new java.util.ArrayList<String>();
                for (var e : o.getAsJsonArray("verify")) list.add(e.getAsString());
                verify = list;
            }
            armedFile = file;
            AnnealClient.LOGGER.info("Anneal quick world armed: {} (seed {}, uncapped {})", name, seed, uncapped);
        } catch (Exception e) {
            AnnealClient.LOGGER.error("Anneal quick world file {} is invalid", file, e);
        }
    }

    /** End of every client tick. */
    public static void tick(Minecraft mc) {
        if (armedFile != null && !opening && mc.isGameLoadFinished() && mc.gui.screen() instanceof TitleScreen) {
            opening = true;
            try {
                Files.deleteIfExists(armedFile);
            } catch (Exception e) {
                AnnealClient.LOGGER.warn("Could not delete {}", armedFile, e);
            }
            armedFile = null;
            if (mc.getLevelSource().levelExists(name)) {
                AnnealClient.LOGGER.info("Anneal quick world: opening {}", name);
                mc.createWorldOpenFlows().openWorld(name, () -> AnnealClient.LOGGER.warn("Anneal quick world: opening {} was cancelled", name));
            } else {
                AnnealClient.LOGGER.info("Anneal quick world: creating {} (creative, seed {})", name, seed);
                var settings = new LevelSettings(name, GameType.CREATIVE,
                        new LevelSettings.DifficultySettings(Difficulty.PEACEFUL, false, false), true, WorldDataConfiguration.DEFAULT);
                mc.createWorldOpenFlows().createFreshLevel(name, settings, new WorldOptions(seed, true, false),
                        WorldPresets::createNormalWorldDimensions, mc.gui.screen());
            }
            return;
        }
        if (verifyDelay > 0 && --verifyDelay == 0 && mc.level != null) {
            String message = ExactnessCheck.start(verify);
            mc.gui.hud.getChat().addClientSystemMessage(Component.literal(message).withStyle(ChatFormatting.GRAY));
        }
        if (!opening || announced) return;
        if (mc.level == null || mc.player == null || !mc.hasSingleplayerServer()) return;
        if (++inWorldTicks < 40) return; // let the first chunks settle
        announced = true;
        // With a guided test armed, the plan sets every switch; the world file must not leave hidden state in its legs.
        boolean testArmed = TestState.planArmedOrRunning();
        if (testArmed && uncapped)
            dev.anneal.client.AnnealClient.LOGGER.info("Anneal quick world: uncapped left to the armed guided test");
        if (uncapped && !testArmed) MetalPresent.requestUncapped(true);
        if (!verify.isEmpty()) verifyDelay = 600; // 30 s: let 32 chunks finish loading and building first
        var hud = mc.gui.hud;
        hud.setTimes(10, 80, 20);
        hud.setSubtitle(Component.literal(uncapped ? "FPS overlay = real render rate. Screen stays synced at your refresh rate"
                : "Singleplayer creative world").withStyle(ChatFormatting.YELLOW));
        hud.setTitle(Component.literal(uncapped ? "Uncapped" : name));
        mc.gui.hud.getChat().addClientSystemMessage(Component.literal(uncapped
                ? "Anneal uncapped preview is on: the game renders as fast as it can and your display shows the newest frame each refresh "
                  + "(VSync stays on). /anneal uncapped shows counts; /anneal uncapped off goes back to normal."
                : "Anneal opened " + name + ".").withStyle(ChatFormatting.GRAY));
    }
}
