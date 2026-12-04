package com.terraformersmc.modmenu.api;

import net.minecraft.network.chat.Component;

/** Compile-only stand-in for Mod Menu's UpdateInfo (modmenu 21.0.0, same methods and erasures). Not packaged. */
public interface UpdateInfo {
    boolean isUpdateAvailable();

    default Component getUpdateMessage() {
        return null;
    }

    String getDownloadLink();

    UpdateChannel getUpdateChannel();
}
