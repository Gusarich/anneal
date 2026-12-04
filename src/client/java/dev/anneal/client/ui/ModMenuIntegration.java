package dev.anneal.client.ui;

import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;
import com.terraformersmc.modmenu.api.UpdateChannel;
import com.terraformersmc.modmenu.api.UpdateChecker;
import com.terraformersmc.modmenu.api.UpdateInfo;
import dev.anneal.client.update.ReleaseVersion;
import dev.anneal.client.update.Updater;
import java.time.Duration;
import net.minecraft.network.chat.Component;

/**
 * Mod Menu's "Configure" button opens Anneal's settings, and its update badge shows Anneal's own offer (entrypoint
 * "modmenu" in fabric.mod.json). With a checker of its own, Mod Menu does not look Anneal up on Modrinth.
 */
public final class ModMenuIntegration implements ModMenuApi {
    @Override
    public ConfigScreenFactory<?> getModConfigScreenFactory() {
        return AnnealSettingsScreen::new;
    }

    /**
     * Runs on Mod Menu's checker thread. It makes no request of its own: it waits for this launch's check (which may
     * be switched off) and reports what that found.
     */
    @Override
    public UpdateChecker getUpdateChecker() {
        return () -> {
            var status = Updater.awaitSettled(Duration.ofSeconds(60));
            var offer = status.offer();
            if (offer == null || status.state() != Updater.State.AVAILABLE) return null;
            String label = offer.version().label();
            String link = offer.notes() != null ? offer.notes().toString()
                : "https".equalsIgnoreCase(offer.url().getScheme()) ? offer.url().toString() : "https://annealmc.com";
            boolean preview = offer.version().kind() == ReleaseVersion.Kind.PREVIEW;
            return new UpdateInfo() {
                @Override
                public boolean isUpdateAvailable() { return true; }

                @Override
                public Component getUpdateMessage() {
                    return Component.translatable("anneal.update.modmenu", label);
                }

                @Override
                public String getDownloadLink() { return link; }

                /** Mod Menu hides a BETA update from players whose Mod Menu channel is Release; Anneal's own notice still shows. */
                @Override
                public UpdateChannel getUpdateChannel() { return preview ? UpdateChannel.BETA : UpdateChannel.RELEASE; }
            };
        };
    }
}
