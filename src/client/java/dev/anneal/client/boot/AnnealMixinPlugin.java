package dev.anneal.client.boot;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/**
 * Sampler-only mode ({@code anneal-sampler-only.txt} in the game directory): only the gameplay recorder, its
 * stage timers, the end-of-tick hooks (guided tests, quick world) and the shared offscreen sink are applied.
 * Rendering, ticking, lighting, chunk and thread changes are left out, so the game is vanilla plus the
 * measurement. Used for comparisons with other renderers.
 * Without the file, active features apply subject to installed-mod restrictions.
 */
public final class AnnealMixinPlugin implements IMixinConfigPlugin {
    private static final Set<String> SAMPLER = Set.of(
            "MinecraftMixin", "DevelopmentMinecraftMixin", "PlayLoopMixin", "PlayMouseMixin", "PlayExtractMixin", "PlayLevelRenderMixin", "PlayGuiMixin",
            "PlayGuiRendererMixin", "EndOfTickMixin", "FramerateLimiterMixin", "CommonOffscreenMixin",
            "BenchmarkWindowMixin");
    private static boolean samplerOnly;
    /** Decided once in onLoad: Anneal's mixins apply only when Anneal is active (always in the offline contracts). */
    private static boolean active = true;
    private static Set<String> unavailableFeatures = Set.of();

    public static boolean samplerOnly() { return samplerOnly; }

    /**
     * Decides this launch's mode first (dev.anneal.client.support.AnnealMode): unless Anneal is active (Apple silicon,
     * a supported macOS, no conflicting renderer mod, not turned off, no failed start pending), no Anneal mixin applies
     * and the game runs as vanilla; the reason is shown in game. The sampler-only marker is read from the game directory.
     */
    @Override public void onLoad(String mixinPackage) {
        // The offline mixin contracts apply the configuration in a bare JVM whose class guard forbids loading Fabric
        // Loader: there every mixin applies. In the game this plugin is loaded by Fabric's Knot class loader.
        ClassLoader loader = AnnealMixinPlugin.class.getClassLoader();
        if (loader == null || !loader.getClass().getName().startsWith("net.fabricmc.loader")) {
            samplerOnly = dev.anneal.BuildProfile.DEVELOPMENT && Files.exists(Path.of("anneal-sampler-only.txt"));
            return;
        }
        active = false;
        samplerOnly = false;
        Path game;
        try {
            game = net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir();
        } catch (Throwable unavailable) {
            checkFailed(Path.of(""), unavailable);
            return;
        }
        try {
            dev.anneal.client.support.AnnealMode.decide(game);
            unavailableFeatures = Set.copyOf(dev.anneal.client.support.ModCompat.featuresOff().keySet());
            samplerOnly = dev.anneal.BuildProfile.DEVELOPMENT && Files.exists(game.resolve("anneal-sampler-only.txt"));
            active = dev.anneal.client.support.AnnealMode.active();
        } catch (Throwable t) {
            checkFailed(game, t);
        }
    }

    private static void checkFailed(Path game, Throwable cause) {
        active = false;
        samplerOnly = false;
        unavailableFeatures = Set.of();
        dev.anneal.client.support.AnnealMode.checkFailed(game, cause);
    }

    @Override public String getRefMapperConfig() { return null; }

    @Override public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        if (!active) return false;
        String name = mixinClassName.substring(mixinClassName.lastIndexOf('.') + 1);
        if (!unavailableFeatures.isEmpty()
                && !dev.anneal.client.support.ModCompat.mixinAllowed(name, unavailableFeatures)) return false;
        return !samplerOnly || SAMPLER.contains(name);
    }

    @Override public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}

    @Override public List<String> getMixins() { return null; }

    @Override public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}

    @Override public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
}
