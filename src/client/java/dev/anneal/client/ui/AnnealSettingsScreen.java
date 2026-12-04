package dev.anneal.client.ui;

import dev.anneal.client.FrameStatsOverlay;
import dev.anneal.client.config.AnnealSettings;
import dev.anneal.client.support.AnnealMode;
import dev.anneal.client.support.DevTools;
import dev.anneal.client.support.Notices;
import dev.anneal.client.update.Updater;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.components.OptionsList;
import net.minecraft.client.gui.components.FocusableTextWidget;
import java.util.List;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsSubScreen;
import net.minecraft.network.chat.Component;

/**
 * Anneal's settings, built like vanilla's own option screens (OptionsSubScreen: title, a list of paired buttons with
 * headers, "Done"). Opened from Mod Menu, or without it from the Anneal button on the title screen and pause menu, and
 * with {@code /anneal}.
 */
public class AnnealSettingsScreen extends OptionsSubScreen {
    /** The update state this screen shows: when it changes (a check or a download finished), the screen is rebuilt. */
    private Updater.State shownUpdate;
    private boolean shownRestore;
    private List<Notices.Notice> shownNotices = List.of();

    public AnnealSettingsScreen(Screen parent) {
        super(parent, Minecraft.getInstance().options, Component.translatable("anneal.settings.title"));
    }

    /** The Anneal lockup (mark + lettering, pixel art at one pixel per grid cell) in place of the title text. */
    @Override
    protected void addTitle() {
        layout.addToHeader(net.minecraft.client.gui.components.ImageWidget.sprite(68, 16, Brand.state().lockup()));
    }

    @Override
    protected void addContents() {
        list = layout.addToContents(new SettingsList(minecraft, width, this));
        addOptions();
    }

    /** Long error reasons wrap inside their own row and remain keyboard accessible. */
    private static final class SettingsList extends OptionsList {
        private final AnnealSettingsScreen screen;
        SettingsList(Minecraft minecraft, int width, AnnealSettingsScreen screen) {
            super(minecraft, width, screen);
            this.screen = screen;
        }
        void addText(Component text) {
            var widget = FocusableTextWidget.builder(text, screen.getFont()).maxWidth(310)
                .alwaysShowBorder(false).backgroundFill(FocusableTextWidget.BackgroundFill.ON_FOCUS).build();
            addEntry(Entry.big(widget, screen), widget.getHeight() + 8);
        }
    }

    private void addText(Component text) {
        ((SettingsList) list).addText(text);
    }

    @Override
    protected void addOptions() {
        var s = AnnealSettings.get();
        var restart = Restart.line();
        if (restart != null) list.addHeader(restart);
        shownNotices = Notices.all();

        var renderer = CycleButton.<String>builder(v -> Component.translatable("anneal.renderer." + v), s.renderer)
            .withValues("metal", "vanilla")
            .withTooltip(v -> Tooltip.create(Component.translatable("anneal.renderer.tooltip")))
            .create(Component.translatable("anneal.renderer"), (b, v) -> {
                s.renderer = v;
                s.save();
                rebuild();
            });
        list.addSmall(renderer, null);
        if (AnnealMode.kind() != AnnealMode.Kind.ACTIVE && AnnealMode.kind() != AnnealMode.Kind.OFF_BY_USER) {
            addText(stateLine());
            if (!AnnealMode.reason().isEmpty())
                addText(Component.literal(AnnealMode.reason()).withStyle(ChatFormatting.GRAY));
        }
        for (var notice : shownNotices) {
            if (!notice.id().startsWith("terrain-") || notice.level() == Notices.Level.INFO) continue;
            addText(Component.literal(notice.title()).withStyle(ChatFormatting.YELLOW));
            if (!notice.detail().isEmpty()) addText(Component.literal(notice.detail()).withStyle(ChatFormatting.GRAY));
        }
        var recovery = TextPages.rendererActions(this);
        for (var button : recovery) button.setWidth(150);
        for (int i = 0; i < recovery.size(); i += 2)
            list.addSmall(recovery.get(i), i + 1 < recovery.size() ? recovery.get(i + 1) : null);

        list.addHeader(Component.translatable("anneal.settings.hud"));
        var hud = CycleButton.<String>builder(v -> Component.translatable("anneal.hud." + v), s.hud)
            .withValues("off", "fps", "full")
            .withTooltip(v -> Tooltip.create(Component.translatable("anneal.hud.tooltip." + v)))
            .create(Component.translatable("anneal.hud"), (b, v) -> {
                s.hud = v;
                s.save();
                FrameStatsOverlay.setMode(v);
            });
        var corner = CycleButton.<String>builder(v -> Component.translatable("anneal.hud_corner." + v), s.hudCorner)
            .withValues("top_left", "top_right", "bottom_left", "bottom_right")
            .create(Component.translatable("anneal.hud_corner"), (b, v) -> {
                s.hudCorner = v;
                s.save();
                FrameStatsOverlay.setCorner(v);
            });
        list.addSmall(hud, corner);

        addUpdates(s);
        if(dev.anneal.BuildProfile.DEVELOPMENT)addTools(s);

        list.addHeader(Component.translatable("anneal.settings.help"));
        int problems = Notices.problems();
        var status = Button.builder(problems == 0 ? Component.translatable("anneal.status.button")
                    : Component.translatable("anneal.status.button.problems", problems).withStyle(ChatFormatting.YELLOW),
                b -> minecraft.gui.setScreen(TextPages.status(this)))
            .tooltip(Tooltip.create(Component.translatable("anneal.status.tooltip"))).build();
        list.addSmall(status, page("anneal.page.compatibility", () -> TextPages.compatibility(this)));
        var send = Button.builder(Component.translatable("anneal.send.button"), b -> ReportSending.ask(this))
            .tooltip(Tooltip.create(Component.translatable("anneal.send.tooltip"))).build();
        list.addSmall(send, null);
    }

    private void addTools(AnnealSettings s) {
        list.addHeader(Component.translatable("anneal.settings.tools"));
        boolean forced = DevTools.forced();
        CycleButton<Boolean> commands = null;
        if (!forced) {
            commands = CycleButton.onOffBuilder(s.devCommands)
                .withTooltip(v -> Tooltip.create(Component.translatable("anneal.dev.tooltip")))
                .create(Component.translatable("anneal.dev"), (b, v) -> {
                    s.devCommands = v;
                    s.save();
                    rebuild();
                });
        }
        CycleButton<Boolean> record = null;
        if (forced || s.devCommands) record = CycleButton.onOffBuilder(s.recordSessions)
            .withTooltip(v -> Tooltip.create(Component.translatable("anneal.record.tooltip")))
            .create(Component.translatable("anneal.record"), (b, v) -> {
                s.recordSessions = v;
                s.save();
                rebuild();
            });
        list.addSmall(commands != null ? commands : record, commands != null ? record : null);
    }

    /** Updates: what the updater found, Update and the release notes when there is a release, and the two switches. */
    private void addUpdates(AnnealSettings s) {
        list.addHeader(Component.translatable("anneal.settings.updates"));
        var u = Updater.status();
        shownUpdate = u.state();
        shownRestore = Updater.restoreAvailable();
        Component line = updateLine(u);
        if (line != null) addText(line);
        for (var notice : shownNotices) {
            if (!notice.id().startsWith("update-") || notice.level() == Notices.Level.INFO) continue;
            if (!notice.id().equals("update-failed"))
                addText(Component.literal(notice.title()).withStyle(ChatFormatting.YELLOW));
            if (!notice.detail().isEmpty()) addText(Component.literal(notice.detail()).withStyle(ChatFormatting.GRAY));
        }
        if (u.installable()) {
            String label = u.offer().version().label();
            var update = Button.builder(Component.translatable("anneal.update.button", label), b -> {
                    Updater.install();
                    rebuild();
                })
                .tooltip(Tooltip.create(Component.translatable(minecraft.level == null
                    ? "anneal.update.button.tooltip" : "anneal.update.leave_world", label))).build();
            update.active = minecraft.level == null;
            Button notes = null;
            if (u.offer().notes() != null) {
                var uri = u.offer().notes();
                notes = Button.builder(Component.translatable("anneal.update.notes"),
                        b -> net.minecraft.client.gui.screens.ConfirmLinkScreen.confirmLinkNow(this, uri))
                    .tooltip(Tooltip.create(Component.translatable("anneal.update.notes.tooltip"))).build();
            }
            list.addSmall(update, notes);
        }
        if (shownRestore) {
            var restore = Button.builder(Component.translatable("anneal.update.restore.button"), b -> {
                    Updater.restore();
                    rebuild();
                }).tooltip(Tooltip.create(Component.translatable(minecraft.level == null
                    ? "anneal.update.restore.tooltip" : "anneal.update.restore.leave_world"))).build();
            restore.active = minecraft.level == null;
            list.addSmall(restore, null);
        }
        boolean development = Updater.development();
        if (development) return;
        var check = CycleButton.onOffBuilder(s.updateCheck)
            .withTooltip(v -> Tooltip.create(Component.translatable("anneal.update.check.tooltip")))
            .create(Component.translatable("anneal.update.check"), (b, v) -> {
                s.updateCheck = v;
                s.save();
                Updater.settingsChanged();
                rebuild();
            });
        var channel = CycleButton.<Boolean>builder(v -> Component.translatable(
                v ? "anneal.update.channel.preview" : "anneal.update.channel.stable"), s.updatePreviews)
            .withValues(false, true)
            .withTooltip(v -> Tooltip.create(Component.translatable("anneal.update.channel.tooltip")))
            .create(Component.translatable("anneal.update.channel"), (b, v) -> {
                s.updatePreviews = v;
                s.save();
                Updater.settingsChanged();
                rebuild();
            });
        list.addSmall(check, channel);
        if (s.updatePreviews)
            list.addHeader(Component.translatable("anneal.update.channel.warning").withStyle(ChatFormatting.YELLOW));
    }

    /** One line about updates, or null when there is nothing to say (switched off, or not checked yet). */
    static Component updateLine(Updater.Status u) {
        if (Updater.development()) return Component.translatable("anneal.update.line.development").withStyle(ChatFormatting.GRAY);
        String label = u.offer() == null ? "" : u.offer().version().label();
        return switch (u.state()) {
            case OFF -> null;
            case CHECKING -> Component.translatable("anneal.update.line.checking").withStyle(ChatFormatting.GRAY);
            case CHECK_FAILED -> Component.translatable(u.offer() == null
                ? "anneal.update.line.check_failed" : "anneal.update.line.check_failed_offer", label).withStyle(ChatFormatting.YELLOW);
            case UP_TO_DATE -> Component.translatable("anneal.update.line.current").withStyle(ChatFormatting.GRAY);
            case AVAILABLE -> Component.translatable("anneal.update.line.available", label).withStyle(ChatFormatting.YELLOW);
            case DOWNLOADING -> Component.translatable("anneal.update.line.downloading", label).withStyle(ChatFormatting.GRAY);
            case INSTALLED -> Component.translatable("anneal.update.line.installed", label).withStyle(ChatFormatting.GOLD);
            case RESTORING -> Component.translatable("anneal.update.restore.working").withStyle(ChatFormatting.GRAY);
            case RESTORED -> Component.translatable("anneal.update.restore.restart").withStyle(ChatFormatting.GOLD);
            case FAILED -> Component.translatable("anneal.update.line.failed", label).withStyle(ChatFormatting.YELLOW);
        };
    }

    private Button page(String key, java.util.function.Supplier<Screen> screen) {
        return Button.builder(Component.translatable(key), b -> minecraft.gui.setScreen(screen.get()))
            .tooltip(Tooltip.create(Component.translatable(key + ".tooltip"))).build();
    }

    /** One line: what Anneal is doing in this launch. */
    static Component stateLine() {
        return switch (AnnealMode.kind()) {
            case ACTIVE -> Component.translatable("anneal.state.active").withStyle(ChatFormatting.GREEN);
            case OFF_BY_USER -> Component.translatable("anneal.state.off_by_user").withStyle(ChatFormatting.GRAY);
            case CONFLICT -> Component.translatable("anneal.state.conflict").withStyle(ChatFormatting.YELLOW);
            case UNSUPPORTED -> Component.translatable("anneal.state.unsupported").withStyle(ChatFormatting.YELLOW);
            case SAFE_MODE -> Component.translatable("anneal.state.safe_mode").withStyle(ChatFormatting.RED);
            case CHECK_FAILED -> Component.translatable("anneal.state.check_failed").withStyle(ChatFormatting.RED);
        };
    }

    void rebuild() {
        minecraft.gui.setScreen(new AnnealSettingsScreen(lastScreen));
    }

    @Override
    public void tick() {
        super.tick();
        if (shownUpdate != null && (Updater.status().state() != shownUpdate
            || Updater.restoreAvailable() != shownRestore || !shownNotices.equals(Notices.all()))) rebuild();
    }

    /**
     * Refresh settings when returning from a page, so its restart line and notices reflect changes.
     */
    static Screen refresh(Screen s) {
        if (s instanceof AnnealSettingsScreen settings) return new AnnealSettingsScreen(settings.lastScreen);
        return s;
    }

    @Override
    public void onClose() {
        Restart.notice();
        super.onClose();
    }
}
