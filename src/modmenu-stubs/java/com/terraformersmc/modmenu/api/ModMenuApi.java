package com.terraformersmc.modmenu.api;

/**
 * Compile-only stand-in for Mod Menu's API (checked against modmenu 21.0.0 for Minecraft 26.3 with javap): only the
 * methods Anneal implements. It is not packaged; with Mod Menu installed the real interface is used, without it the
 * "modmenu" entrypoint is never loaded.
 */
public interface ModMenuApi {
    default ConfigScreenFactory<?> getModConfigScreenFactory() {
        return null;
    }

    default UpdateChecker getUpdateChecker() {
        return null;
    }
}
