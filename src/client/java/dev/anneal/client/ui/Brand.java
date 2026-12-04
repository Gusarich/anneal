package dev.anneal.client.ui;

import dev.anneal.client.config.FeatureCatalog;
import dev.anneal.client.support.AnnealMode;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.resources.Identifier;

/**
 * The mark and lockup use the palette for Anneal's current state.
 * The remaining controls use Minecraft's own UI.
 */
public final class Brand {
    private Brand() {}

    /** Same pixels, three palettes: blue steel = running, soul fire = a pre-release build or experimental feature, mono = off. */
    public enum Palette {
        PRIMARY("primary"), SOUL_FIRE("soul_fire"), MONO("mono");

        final Identifier mark, lockup;

        Palette(String name) {
            this.mark = Identifier.fromNamespaceAndPath("anneal", "mark/" + name);
            this.lockup = Identifier.fromNamespaceAndPath("anneal", "lockup/" + name);
        }

        public Identifier mark() { return mark; }

        public Identifier lockup() { return lockup; }
    }

    /** A build that is not a stable release (a preview, CI or local build) shows soul fire. */
    public static boolean beta() {
        return !dev.anneal.client.support.AnnealVersion.release();
    }

    /** The state the mark reports now: mono when Anneal is off, soul fire for a pre-release build or an experimental or inexact feature, else blue steel. */
    public static Palette state() {
        if (!AnnealMode.active()) return Palette.MONO;
        if (beta()) return Palette.SOUL_FIRE;
        for (var f : FeatureCatalog.all())
            if ((f.group() == FeatureCatalog.Group.EXPERIMENTAL || !f.exact()) && FeatureCatalog.enabled(f)) return Palette.SOUL_FIRE;
        return Palette.PRIMARY;
    }

    /** The mark, 16x16 GUI px (one pixel per grid cell; its ink is centred in the sprite). */
    public static void mark(GuiGraphicsExtractor g, Palette p, int x, int y) {
        g.blitSprite(RenderPipelines.GUI_TEXTURED, p.mark, x, y, 16, 16);
    }
}
