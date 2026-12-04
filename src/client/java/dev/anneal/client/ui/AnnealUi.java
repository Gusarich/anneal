package dev.anneal.client.ui;

import dev.anneal.client.support.AnnealMode;
import dev.anneal.client.support.Notices;
import java.util.List;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.SpriteIconButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

/**
 * Anneal's place in vanilla's own UI: notices as toasts, the one-time conflict question, and, when Mod Menu is not
 * installed, an Anneal button in the row of small icon buttons on the title screen and the pause menu (with Mod Menu,
 * Anneal's settings open from its Mods list instead). Installed in every mode, so a player whose Anneal is off can still
 * read why and turn it back on.
 */
public final class AnnealUi {
    private static boolean firstTitle = true;

    private AnnealUi() {}

    public static void install() {
        Notices.onNew(() -> {
            var mc = Minecraft.getInstance();
            if (mc != null) mc.execute(AnnealUi::showToasts);
        });
        // Every screen's tick (render thread) and every HUD frame show pending toasts once loading has finished.
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> ScreenEvents.afterTick(screen).register(s -> showToasts()));
        net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry.addLast(
            Identifier.fromNamespaceAndPath("anneal", "notices"), (graphics, delta) -> showToasts());
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            if (!(screen instanceof TitleScreen)) return;
            if (firstTitle) {
                firstTitle = false;
                AnnealMode.started();
                ConflictScreen.maybeAsk(client, screen);
            }
            if (ownButtons()) addTitleButton(screen);
            showToasts();
        });
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            if (screen instanceof PauseScreen pause && pause.showsPauseMenu() && ownButtons()) addPauseButton(screen);
        });
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            if (!AnnealMode.active()
                || !(screen instanceof net.minecraft.client.gui.screens.options.VideoSettingsScreen)) return;
            for (var child : screen.children()) {
                if (!(child instanceof net.minecraft.client.gui.components.OptionsList options)) continue;
                var button = options.findOption(client.options.enableVsync());
                if (button == null) continue;
                // Vanilla has no VSync tooltip. Keep the advice beside the
                // control, including after its cycle button refreshes.
                var warning = Tooltip.create(Component.translatable("anneal.vsync.tooltip"));
                boolean[] previous = {client.options.enableVsync().get()};
                if (!previous[0]) button.setTooltip(warning);
                ScreenEvents.afterTick(screen).register(s -> {
                    boolean enabled = client.options.enableVsync().get();
                    if (enabled == previous[0]) return;
                    previous[0] = enabled;
                    button.setTooltip(enabled ? null : warning);
                });
            }
        });
        // Quick play and "play this world" launchers skip the title screen: joining a world also means the game started.
        net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents.JOIN.register(
            (handler, sender, client) -> AnnealMode.started());
    }

    /** Without Mod Menu, Anneal adds its own button to the title screen and the pause menu. */
    public static boolean ownButtons() {
        return !net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("modmenu");
    }

    /** How the player opens Anneal's settings, to finish "Open Anneal's settings ...". */
    public static String whereSettings() {
        return ownButtons() ? "with the Anneal button on the title screen or pause menu" : "from Anneal in the Mods list";
    }

    /** Every notice not yet toasted, as vanilla system toasts (one each, so none replaces another). */
    static void showToasts() {
        var mc = Minecraft.getInstance();
        // Not while resources load: the font and sprites may not be ready.
        if (mc == null || mc.gui == null || mc.gui.overlay() != null) return;
        boolean mainMenu = atMainMenu();
        if (mainMenu) dev.anneal.client.update.Updater.onMainMenu();
        if (!Notices.hasUnshown()) return;
        for (Notices.Notice n : Notices.takeUnshown(n -> mainMenu || !updateNotice(n))) {
            int color = switch (n.level()) {
                case INFO -> 0xFFFFFFFF;
                case WARNING -> 0xFFFFFF55;
                case ERROR -> 0xFFFF5555;
            };
            mc.gui.toastManager().addToast(new AnnealToast(Brand.state(), Component.literal(n.title()),
                n.level() == Notices.Level.ERROR ? 15000L : 8000L,
                updateNotice(n), color));
        }
    }

    static boolean atMainMenu() {
        var mc = Minecraft.getInstance();
        return mc != null && mc.level == null && mc.gui != null && mc.gui.screen() instanceof TitleScreen;
    }

    private static boolean updateNotice(Notices.Notice n) {
        return n.id().equals("update") || n.id().startsWith("update-");
    }

    /** Adds the mark to the row of 20 px icon buttons under the main menu (friends, language, accessibility). */
    static void addTitleButton(Screen screen) {
        addToIconRow(screen, "options.language");
    }

    /** Adds the mark to the pause menu's row of 20 px icon buttons (report bugs, feedback, friends, player reporting). */
    static void addPauseButton(Screen screen) {
        addToIconRow(screen, "menu.reportBugs");
    }

    /**
     * Puts the Anneal button at the end of the row of 20 px icon buttons that holds the button named {@code anchorKey}:
     * the row is re-centred for one more button, 4 px apart, exactly as vanilla centres its own rows. A screen another
     * mod rearranged gets the button in its top-left corner.
     */
    static void addToIconRow(Screen screen, String anchorKey) {
        List<AbstractWidget> buttons = Screens.getWidgets(screen);
        AbstractWidget anchor = null;
        for (AbstractWidget w : buttons)
            if (w.getWidth() == 20 && w.getHeight() == 20 && w.getMessage().equals(Component.translatable(anchorKey))) anchor = w;
        // The mark in the palette of the state it reports; its ink is centred in the 16x16 sprite, which vanilla
        // centres in the 20x20 button (2 + 8 = 10).
        var button = SpriteIconButton.builder(Component.translatable("anneal.title.button"),
                b -> Minecraft.getInstance().gui.setScreen(new AnnealSettingsScreen(screen)), true)
            .width(20).sprite(Brand.state().mark(), 16, 16).build();
        button.setTooltip(Tooltip.create(tooltip()));
        if (anchor == null) {
            button.setPosition(4, 4);
        } else {
            int y = anchor.getY();
            var row = new java.util.ArrayList<AbstractWidget>();
            for (AbstractWidget w : buttons) if (w.getY() == y && w.getWidth() == 20 && w.getHeight() == 20) row.add(w);
            row.sort((a, b) -> Integer.compare(a.getX(), b.getX()));
            int n = row.size() + 1;
            int total = n * 20 + (n - 1) * 4;
            int x = screen.width / 2 - total / 2;
            for (AbstractWidget w : row) {
                w.setX(x);
                x += 24;
            }
            button.setPosition(x, y);
        }
        buttons.add(button);
    }

    static Component tooltip() {
        Component state = switch (AnnealMode.kind()) {
            case ACTIVE -> Component.translatable("anneal.state.active");
            case OFF_BY_USER -> Component.translatable("anneal.state.off_by_user");
            case CONFLICT -> Component.translatable("anneal.state.conflict");
            case UNSUPPORTED -> Component.translatable("anneal.state.unsupported");
            case SAFE_MODE -> Component.translatable("anneal.state.safe_mode");
            case CHECK_FAILED -> Component.translatable("anneal.state.check_failed");
        };
        var t = Component.translatable("anneal.title.button").append("\n").append(state.copy().withStyle(AnnealMode.active() ? ChatFormatting.GRAY : ChatFormatting.YELLOW));
        int notices = Notices.problems();
        if (notices > 0) t.append("\n").append((notices == 1 ? Component.translatable("anneal.title.problems.one")
            : Component.translatable("anneal.title.problems", notices)).withStyle(ChatFormatting.YELLOW));
        var update = dev.anneal.client.update.Updater.status();
        if (update.offer() != null && update.state() == dev.anneal.client.update.Updater.State.AVAILABLE)
            t.append("\n").append(Component.translatable("anneal.title.update", update.offer().version().label()).withStyle(ChatFormatting.YELLOW));
        return t;
    }
}
