package dev.anneal.client.support;

import dev.anneal.client.AnnealClient;
import java.io.IOException;
import java.nio.file.Files;
import net.minecraft.client.Minecraft;

/** A tool can request a graceful shutdown without enabling the recorder. */
public final class StopFile {
    private static int ticks;

    private StopFile() {}

    public static void tick(Minecraft mc) {
        if (++ticks < 20) return;
        ticks = 0;
        var stop = mc.gameDirectory.toPath().resolve("anneal-stop-once.txt");
        try {
            if (Files.deleteIfExists(stop)) {
                AnnealClient.LOGGER.info("Anneal: {} found; quitting as a tool requested", stop.getFileName());
                mc.stop();
            }
        } catch (IOException e) {
            AnnealClient.LOGGER.warn("Anneal stop file", e);
        }
    }
}
