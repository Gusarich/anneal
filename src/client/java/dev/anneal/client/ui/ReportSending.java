package dev.anneal.client.ui;

import com.mojang.blaze3d.Blaze3D;
import dev.anneal.client.support.DiagnosticsReport;
import dev.anneal.client.support.Notices;
import dev.anneal.client.support.ReportDraft;
import dev.anneal.client.support.ReportUpload;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.FittingMultiLineTextWidget;
import net.minecraft.client.gui.components.MultiLineEditBox;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsSubScreen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/** Prepare locally, review the exact contents, then upload only after the player presses Send. */
public final class ReportSending {
    private static final AtomicBoolean BUSY = new AtomicBoolean();
    private ReportSending() {}

    public static void ask(Screen back) {
        if (BUSY.get()) {
            Notices.info("report-busy", text("anneal.send.busy"), text("anneal.send.busy.detail"));
            return;
        }
        Minecraft.getInstance().gui.setScreen(new Form(back));
    }

    private static String text(String key, Object... args) { return Component.translatable(key, args).getString(); }

    private static final class Form extends Screen {
        private final Screen back;
        private HeaderAndFooterLayout layout;
        private MultiLineEditBox description;
        private Button reviewButton;
        private String draftDescription = "";
        private boolean preparing, cancelled;

        Form(Screen back) {
            super(Component.translatable("anneal.send.title"));
            this.back = back;
        }

        @Override protected void init() {
            layout = new HeaderAndFooterLayout(this);
            layout.addTitleHeader(title, font);
            int w = Math.min(420, width - 40);
            var column = LinearLayout.vertical().spacing(8);
            var explanation = new FittingMultiLineTextWidget(0, 0, w, Math.min(66, height / 3),
                Component.translatable("anneal.send.body"), font);
            explanation.minimizeHeight();
            column.addChild(explanation);
            description = MultiLineEditBox.builder()
                .setPlaceholder(Component.translatable("anneal.send.description.placeholder"))
                .build(font, w, Math.max(40, layout.getContentHeight() - explanation.getHeight() - 28),
                    Component.translatable("anneal.send.description"));
            description.setCharacterLimit(4096);
            description.setValue(draftDescription);
            description.setValueListener(value -> draftDescription = value);
            column.addChild(description);
            layout.addToContents(column);
            var row = LinearLayout.horizontal().spacing(8);
            reviewButton = Button.builder(Component.translatable(preparing ? "anneal.send.preparing" : "anneal.send.review"),
                button -> prepare()).width(150).build();
            reviewButton.active = !preparing;
            row.addChild(reviewButton);
            row.addChild(Button.builder(CommonComponents.GUI_CANCEL, button -> onClose()).width(100).build());
            layout.addToFooter(row);
            layout.visitWidgets(this::addRenderableWidget);
            layout.arrangeElements();
            setInitialFocus(description);
        }

        private void prepare() {
            if (!BUSY.compareAndSet(false, true)) return;
            final DiagnosticsReport.Snapshot snapshot;
            try { snapshot = DiagnosticsReport.capture(); }
            catch (RuntimeException e) {
                BUSY.set(false);
                Notices.error("report-failed", text("anneal.send.create_failed"), e.toString());
                return;
            }
            preparing = true;
            reviewButton.active = false;
            reviewButton.setMessage(Component.translatable("anneal.send.preparing"));
            String explanation = draftDescription;
            var mc = Minecraft.getInstance();
            Thread.ofPlatform().daemon().name("Anneal report preparation").start(() -> {
                try {
                    var draft = DiagnosticsReport.prepare(snapshot, explanation);
                    mc.execute(() -> {
                        BUSY.set(false);
                        preparing = false;
                        if (cancelled || mc.gui.screen() != this) discard(draft);
                        else mc.gui.setScreen(new Review(back, draft));
                    });
                } catch (IOException | RuntimeException e) {
                    mc.execute(() -> {
                        BUSY.set(false);
                        preparing = false;
                        // Resizing replaces the widgets while this worker is running.
                        reviewButton.active = true;
                        reviewButton.setMessage(Component.translatable("anneal.send.review"));
                        Notices.error("report-failed", text("anneal.send.create_failed"), e.toString());
                    });
                }
            });
        }

        @Override public void onClose() {
            cancelled = true;
            minecraft.gui.setScreen(back);
        }
    }

    private static final class Review extends OptionsSubScreen {
        private final ReportDraft draft;
        private boolean consumed, saving;
        private Button exportButton, sendButton, cancelButton;

        Review(Screen back, ReportDraft draft) {
            super(back, Minecraft.getInstance().options, Component.translatable("anneal.send.review.title"));
            this.draft = draft;
        }

        @Override protected void addTitle() {
            var column = LinearLayout.vertical().spacing(7);
            column.defaultCellSetting().alignHorizontallyCenter();
            column.addChild(new StringWidget(title, font));
            // OptionsList headers do not wrap. Keep consent readable above the scrolling file list.
            var explanation = new FittingMultiLineTextWidget(0, 0, Math.min(420, width - 40),
                Math.min(72, height / 3), Component.translatable("anneal.send.review.body"), font);
            explanation.minimizeHeight();
            column.addChild(explanation);
            column.arrangeElements();
            layout.setHeaderHeight(column.getHeight() + 24);
            layout.addToHeader(column);
        }

        @Override protected void addOptions() {
            for (var entry : draft.entries().entrySet()) {
                list.addBig(Button.builder(Component.literal(entry.getKey()), b -> {
                    String value = entry.getValue();
                    if (value.length() > 12000)
                        value = value.substring(0, 12000) + "\n\n" + text("anneal.send.review.truncated");
                    final String preview = value;
                    minecraft.gui.setScreen(new TextPages.Page(this, Component.literal(entry.getKey()),
                        () -> Component.literal(preview), List.of(), CommonComponents.GUI_BACK));
                }).build());
            }
            exportButton = Button.builder(Component.translatable("anneal.send.save_copy"), b -> {
                if (saving || consumed) return;
                saving = true;
                updateActions();
                save(draft, () -> {
                    saving = false;
                    updateActions();
                });
            }).build();
            list.addSmall(
                Button.builder(Component.translatable("anneal.send.open"), b -> Blaze3D.openPath(draft.archive())).build(),
                exportButton);
        }

        @Override protected void addFooter() {
            var row = LinearLayout.horizontal().spacing(8);
            sendButton = Button.builder(Component.translatable("anneal.send.yes"), b -> {
                if (saving || consumed || !BUSY.compareAndSet(false, true)) return;
                consumed = true;
                minecraft.gui.setScreen(lastScreen);
                send(draft);
            }).width(150).build();
            cancelButton = Button.builder(CommonComponents.GUI_CANCEL, b -> onClose()).width(100).build();
            row.addChild(sendButton);
            row.addChild(cancelButton);
            updateActions();
            layout.addToFooter(row);
        }

        private void updateActions() {
            boolean active = !saving && !consumed;
            if (exportButton != null) exportButton.active = active;
            if (sendButton != null) sendButton.active = active;
            if (cancelButton != null) cancelButton.active = active;
        }

        // This is a report browser, not a Minecraft options editor.
        @Override public void removed() {}

        @Override public void onClose() {
            // An accepted export must finish before cancellation can remove its source.
            if (saving) return;
            if (!consumed) {
                consumed = true;
                discard(draft);
            }
            minecraft.gui.setScreen(lastScreen);
        }
    }

    private static void send(ReportDraft draft) {
        var mc = Minecraft.getInstance();
        Notices.info("report-sending", text("anneal.send.sending"), text("anneal.send.sending.detail"));
        Thread.ofPlatform().daemon().name("Anneal report upload").start(() -> {
            ReportUpload.Result result;
            String cleanupError = null;
            try {
                result = ReportUpload.send(draft);
                if (result.id() != null) {
                    try { draft.discardUploadCopy(); }
                    catch (IOException e) { cleanupError = e.toString(); }
                }
            } catch (RuntimeException e) {
                result = new ReportUpload.Result(null, e.toString());
            }
            var reply = result;
            var cleanup = cleanupError;
            mc.execute(() -> {
                BUSY.set(false);
                Notices.dismiss("report-sending");
                if (reply.id() != null) {
                    mc.keyboardHandler.setClipboard(reply.id());
                    Notices.info("report-sent-" + reply.id(), text("anneal.send.sent", reply.id()), text("anneal.send.sent.detail"));
                    if (cleanup != null)
                        Notices.warn("report-cleanup", text("anneal.send.cleanup_failed"),
                            text("anneal.send.cleanup_failed.detail", draft.archive()) + "\n" + cleanup);
                } else {
                    Notices.warn("report-send-failed", text("anneal.send.failed"),
                        reply.error() + "\n" + text("anneal.send.failed.detail", draft.archive().toAbsolutePath()));
                }
            });
        });
    }

    private static void save(ReportDraft draft, Runnable finished) {
        var mc = Minecraft.getInstance();
        Thread.ofPlatform().daemon().name("Anneal report export").start(() -> {
            try {
                var copy = draft.saveCopy();
                mc.execute(() -> {
                    finished.run();
                    mc.keyboardHandler.setClipboard(copy.toAbsolutePath().toString());
                    Notices.info("report-export", text("anneal.send.saved"), text("anneal.send.saved.detail"));
                    Blaze3D.openPath(copy.getParent());
                });
            } catch (IOException | RuntimeException e) {
                mc.execute(() -> {
                    finished.run();
                    Notices.warn("report-export-failed", text("anneal.send.create_failed"), e.toString());
                });
            }
        });
    }

    private static void discard(ReportDraft draft) {
        var mc = Minecraft.getInstance();
        Thread.ofPlatform().daemon().name("Anneal report cleanup").start(() -> {
            try { draft.discardUploadCopy(); }
            catch (IOException e) {
                mc.execute(() -> Notices.warn("report-cleanup", text("anneal.send.cleanup_failed"),
                    text("anneal.send.cleanup_failed.detail", draft.archive()) + "\n" + e));
            }
        });
    }
}
