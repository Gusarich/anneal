package dev.anneal.client.ui;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.toasts.Toast;
import net.minecraft.client.gui.components.toasts.ToastManager;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.util.FormattedCharSequence;

/** A fixed notice layout: brand, event, and where to find its details. */
public final class AnnealToast implements Toast {
    static final Identifier BACKGROUND = Identifier.withDefaultNamespace("toast/advancement");
    // The icon and insets leave 194 pixels for text within the 232-pixel toast.
    static final int WIDTH = 232, TEXT_X = 30, TEXT_W = WIDTH - TEXT_X - 8;
    private static final int LINE_HEIGHT = 9, TITLE_Y = 7;

    private final List<FormattedCharSequence> lines;
    private final Component hint = Component.translatable("anneal.toast.details");
    private final Brand.Palette palette;
    private final long showMs;
    private final boolean mainMenuOnly;
    private final int textColor, hintY, height;
    private Visibility visibility = Visibility.SHOW;

    public AnnealToast(Brand.Palette palette, Component title, long showMs,
                       boolean mainMenuOnly, int textColor) {
        this.mainMenuOnly = mainMenuOnly;
        this.palette = palette;
        this.showMs = showMs;
        this.textColor = textColor;
        Font font = Minecraft.getInstance().font;
        var wrapped = font.split(title, TEXT_W);
        // Unbounded dynamic text must not exceed ToastManager's five-slot capacity.
        if (wrapped.size() > 4) {
            var shortened = new ArrayList<>(wrapped.subList(0, 3));
            shortened.add(font.split(Component.literal("..."), TEXT_W).getFirst());
            lines = List.copyOf(shortened);
        } else {
            lines = List.copyOf(wrapped);
        }
        hintY = TITLE_Y + lines.size() * LINE_HEIGHT + 4;
        height = hintY + LINE_HEIGHT + 7;
    }

    @Override public int width() { return WIDTH; }
    @Override public int height() { return height; }
    @Override public float yPos(int firstSlotIndex) { return firstSlotIndex * SLOT_HEIGHT; }
    @Override public Visibility getWantedVisibility() { return visibility; }

    @Override
    public void update(ToastManager manager, long fullyVisibleForMs) {
        if (fullyVisibleForMs >= showMs || mainMenuOnly && !AnnealUi.atMainMenu()) visibility = Visibility.HIDE;
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, Font font, long fullyVisibleForMs) {
        if (mainMenuOnly && !AnnealUi.atMainMenu()) return;
        g.blitSprite(RenderPipelines.GUI_TEXTURED, BACKGROUND, 0, 0, width(), height());
        int y = TITLE_Y;
        for (var line : lines) {
            g.text(font, line, TEXT_X, y, textColor, false);
            y += LINE_HEIGHT;
        }
        g.text(font, hint, TEXT_X, hintY, 0xFFAAAAAA, false);
        Brand.mark(g, palette, 8, 8);
    }
}
