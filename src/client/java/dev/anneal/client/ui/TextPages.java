package dev.anneal.client.ui;

import dev.anneal.client.config.AnnealSettings;
import dev.anneal.client.support.AnnealMode;
import dev.anneal.client.support.DiagnosticsReport;
import dev.anneal.client.support.ModCompat;
import dev.anneal.client.support.Notices;
import dev.anneal.client.support.Platform;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.FittingMultiLineTextWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.GridLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

/** The Status and Compatibility pages: vanilla's scrolling text panel with a row of buttons under it. */
public final class TextPages {
    private TextPages() {}

    /** A titled page of text and buttons, laid out like vanilla's own information screens. */
    static class Page extends Screen {
        private final Screen parent;
        private final java.util.function.Supplier<Component> body;
        private final List<Button> buttons;
        private final Component backLabel;
        private HeaderAndFooterLayout layout;
        private FittingMultiLineTextWidget text;

        Page(Screen parent, Component title, java.util.function.Supplier<Component> body, List<Button> buttons) {
            this(parent, title, body, buttons, CommonComponents.GUI_DONE);
        }

        Page(Screen parent, Component title, java.util.function.Supplier<Component> body,
             List<Button> buttons, Component backLabel) {
            super(title);
            this.parent = parent;
            this.body = body;
            this.buttons = buttons;
            this.backLabel = backLabel;
        }

        @Override
        protected void init() {
            layout = new HeaderAndFooterLayout(this);
            layout.addTitleHeader(title, font);
            int w = Math.min(width - 40, 420);
            text = layout.addToContents(new FittingMultiLineTextWidget(0, 0, w, Math.max(40, height - 33 - 33 - 8), body.get(), font));
            var grid = new GridLayout().columnSpacing(8).rowSpacing(4);
            int columns = Math.max(1, Math.min(2, (width - 40) / 128));
            var row = grid.createRowHelper(columns);
            for (Button b : buttons) row.addChild(b);
            row.addChild(Button.builder(backLabel, b -> onClose()).width(120).build());
            layout.setFooterHeight(8 + ((buttons.size() + columns) / columns) * 24);
            layout.addToFooter(grid);
            layout.visitWidgets(this::addRenderableWidget);
            repositionElements();
        }

        @Override
        protected void repositionElements() {
            if (text != null) {
                text.setWidth(Math.min(width - 40, 420));
                text.setHeight(Math.max(40, layout.getContentHeight() - 8));
            }
            layout.arrangeElements();
        }

        @Override
        public void onClose() {
            minecraft.gui.setScreen(AnnealSettingsScreen.refresh(parent));
        }
    }

    static Screen status(Screen parent) {
        var buttons = new ArrayList<Button>();
        buttons.add(Button.builder(Component.translatable("anneal.report.button"), b -> DiagnosticsReport.createAndShow())
            .tooltip(Tooltip.create(Component.translatable("anneal.report.tooltip"))).width(120).build());
        buttons.add(Button.builder(Component.translatable("anneal.send.button"),
            b -> ReportSending.ask(mc().gui.screen())).width(120).build());
        buttons.addAll(rendererActions(parent));
        // A notice's own action (Update): runs it, then shows the page again with the notices it left.
        for (Notices.Notice n : Notices.all())
            if (n.action() != null)
                buttons.add(Button.builder(Component.literal(n.action().label()), b -> {
                    var before = mc().gui.screen();
                    n.action().run().run();
                    if (mc().gui.screen() == before) mc().gui.setScreen(status(parent));
                }).width(120).build());
        return new Page(parent, Component.translatable("anneal.status.title"), TextPages::statusText, buttons);
    }

    /** Recovery actions also appear next to the renderer setting. */
    static List<Button> rendererActions(Screen parent) {
        var buttons = new ArrayList<Button>();
        if (AnnealMode.active() && dev.anneal.client.metal.TerrainEngine.hasRememberedFailure())
            buttons.add(Button.builder(Component.translatable("anneal.terrain.retry"), b -> {
                try {
                    dev.anneal.client.metal.TerrainEngine.retryAfterRestart();
                    Notices.info("terrain-retry", Component.translatable("anneal.terrain.retry.ready").getString(),
                        Component.translatable("anneal.terrain.retry.detail").getString());
                    Restart.ACTIONS.add(Component.translatable("anneal.terrain.retry").getString());
                    b.active = false;
                } catch (java.io.IOException e) {
                    Notices.warn("terrain-retry-failed", Component.translatable("anneal.terrain.retry.failed").getString(), e.toString());
                }
            }).width(120).build());
        if (AnnealMode.kind() == AnnealMode.Kind.CONFLICT)
            buttons.add(Button.builder(Component.translatable("anneal.conflict.use"), b ->
                mc().gui.setScreen(ConflictScreen.question(parent))).width(120).build());
        if (AnnealMode.kind() == AnnealMode.Kind.SAFE_MODE)
            buttons.add(Button.builder(Component.translatable("anneal.retry.button"), b -> {
                try {
                    AnnealMode.clearFailedStart();
                    Notices.info("retry", "Anneal will try its Metal renderer again", "Restart Minecraft to apply.");
                    Restart.ACTIONS.add("Try Anneal Again");
                    b.active = false;
                } catch (java.io.IOException e) {
                    Notices.warn("retry-failed", "Could not clear the failed start", e.toString());
                }
            }).tooltip(Tooltip.create(Component.translatable("anneal.retry.tooltip"))).width(120).build());
        if (!ConflictScreen.disabledByAnneal().isEmpty())
            buttons.add(Button.builder(Component.translatable("anneal.restore.button"), b -> {
                b.active = !ConflictScreen.restoreDisabled();
            }).tooltip(Tooltip.create(Component.translatable("anneal.restore.tooltip"))).width(120).build());
        return buttons;
    }

    static Screen compatibility(Screen parent) {
        return new Page(parent, Component.translatable("anneal.page.compatibility.title"), TextPages::compatibilityText, List.of());
    }

    static Component statusText() {
        MutableComponent t = Component.empty();
        t.append(Component.translatable("anneal.renderer").withStyle(ChatFormatting.WHITE, ChatFormatting.BOLD)).append("\n");
        t.append(AnnealSettingsScreen.stateLine()).append("\n");
        if (!AnnealMode.active() && AnnealMode.kind() != AnnealMode.Kind.OFF_BY_USER)
            t.append(Component.literal(AnnealMode.reason()).withStyle(ChatFormatting.GRAY)).append("\n");

        var notices = new ArrayList<Notices.Notice>();
        for (Notices.Notice n : Notices.all()) {
            // The welcome toast and renderer section already explain these states.
            if (n.id().equals("welcome")) continue;
            if (!AnnealMode.active() && n.id().equals("mode") && n.detail().equals(AnnealMode.reason())) continue;
            if (AnnealMode.kind() == AnnealMode.Kind.CHECK_FAILED && n.id().equals("mode-decision")) {
                if (!n.detail().isEmpty()) t.append(Component.literal(n.detail()).withStyle(ChatFormatting.GRAY)).append("\n");
                continue;
            }
            notices.add(n);
        }
        if (!notices.isEmpty() || AnnealMode.active()) {
            t.append("\n").append(Component.translatable("anneal.status.notices")
                .withStyle(ChatFormatting.WHITE, ChatFormatting.BOLD)).append("\n");
            if (notices.isEmpty())
                t.append(Component.translatable("anneal.status.none").withStyle(ChatFormatting.GREEN)).append("\n");
        }
        notices.sort(java.util.Comparator.comparing(Notices.Notice::level).reversed());
        for (Notices.Notice n : notices) {
            ChatFormatting c = switch (n.level()) {
                case ERROR -> ChatFormatting.RED;
                case WARNING -> ChatFormatting.YELLOW;
                case INFO -> ChatFormatting.WHITE;
            };
            t.append(Component.literal(n.title() + (n.count() > 1 ? " (" + n.count() + "x)" : "")).withStyle(c)).append("\n");
            if (!n.detail().isEmpty()) t.append(Component.literal(n.detail()).withStyle(ChatFormatting.GRAY)).append("\n");
            t.append("\n");
        }
        return t;
    }

    static Component compatibilityText() {
        var info = Platform.info();
        MutableComponent t = Component.empty();
        t.append(Component.translatable("anneal.compat.mac").withStyle(ChatFormatting.WHITE, ChatFormatting.BOLD)).append("\n");
        t.append(Component.literal(info.summary()).withStyle(ChatFormatting.GRAY)).append("\n");
        t.append(Component.translatable("anneal.compat.gpu", info.gpuFamily(), info.model()).withStyle(ChatFormatting.GRAY)).append("\n");
        String unsupported = Platform.unsupportedReason(info);
        t.append(unsupported == null ? Component.translatable("anneal.compat.supported").withStyle(ChatFormatting.GREEN)
            : Component.literal(unsupported).withStyle(ChatFormatting.YELLOW)).append("\n\n");

        t.append(Component.translatable("anneal.compat.mods").withStyle(ChatFormatting.WHITE, ChatFormatting.BOLD)).append("\n");
        var mods = ModCompat.installed();
        if (mods.isEmpty()) t.append(Component.translatable("anneal.compat.no_mods").withStyle(ChatFormatting.GRAY)).append("\n");
        for (var m : mods) {
            ChatFormatting c = m.rule() == null ? ChatFormatting.GRAY : switch (m.rule().kind()) {
                case CONFLICT -> ChatFormatting.RED;
                case ADJUSTED -> ChatFormatting.YELLOW;
                case TESTED -> ChatFormatting.GREEN;
                case UNTESTED -> ChatFormatting.GRAY;
            };
            t.append(Component.literal(m.name() + " " + m.version()).withStyle(ChatFormatting.WHITE)).append(" - ")
                .append(Component.literal(ModCompat.label(m.rule())).withStyle(c)).append("\n");
            if (m.rule() != null && (m.rule().kind() == ModCompat.Kind.CONFLICT || m.rule().kind() == ModCompat.Kind.ADJUSTED))
                t.append(Component.literal(m.rule().reason()).withStyle(ChatFormatting.GRAY)).append("\n");
        }
        var disabled = ConflictScreen.disabledByAnneal();
        if (!disabled.isEmpty()) {
            t.append("\n").append(Component.translatable("anneal.compat.disabled").withStyle(ChatFormatting.WHITE, ChatFormatting.BOLD)).append("\n");
            for (String d : disabled) t.append(Component.literal(d).withStyle(ChatFormatting.GRAY)).append("\n");
        }
        return t;
    }

    /** Used by the report: the same pages as plain text. */
    public static String plain(Component c) { return c.getString(); }

    static AnnealSettings settings() { return AnnealSettings.get(); }

    static Minecraft mc() { return Minecraft.getInstance(); }
}
