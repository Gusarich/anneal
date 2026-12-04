package dev.anneal.client.ui;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.anneal.client.config.AnnealSettings;
import dev.anneal.client.config.FeatureCatalog;
import dev.anneal.client.support.AnnealMode;
import dev.anneal.client.support.DiagnosticsReport;
import dev.anneal.client.support.Notices;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * Development aid: a scripted walk through Anneal's screens with screenshots, for checking the UI without a person at
 * the keyboard. {@code anneal-ui-test-once.json} in the game directory (deleted when read) is a JSON array of steps:
 * {@code {"wait": seconds}}, {@code {"wait_world": seconds}}, {@code {"shot": "name"}}, {@code {"open": "settings" |
 * "status" | "compatibility" | "modmenu" | "modmenu_config" |
 * "conflict" | "title" | "close"}}, {@code {"hud": "off|fps|full"}}, {@code {"corner": "..."}},
 * {@code {"conflict_use": true}}, {@code {"conflict_keep": true}},
 * {@code {"retry": true}}, {@code {"restore_mods": true}}, {@code {"report": true}}, {@code {"update": seconds}} (presses
 * Update once the update check has settled and waits for the install), {@code {"quit": true}}.
 * Screenshots and {@code result.json} (each step's outcome, the mode, the notices) go to {@code anneal/ui-test/}.
 * Runs in every mode, so the off, conflict and safe-mode screens can be checked too.
 */
public final class UiTest {
    private UiTest() {}

    public static void arm() {
        Path game = FabricLoader.getInstance().getGameDir();
        Path file = game.resolve("anneal-ui-test-once.json");
        if (!Files.isRegularFile(file)) return;
        JsonArray steps;
        try {
            steps = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonArray();
            Files.delete(file);
        } catch (Exception e) {
            Notices.warn("ui-test", "UI test file unreadable", e.toString());
            return;
        }
        Path out = game.resolve("anneal").resolve("ui-test");
        var t = new Thread(() -> run(steps, out), "Anneal UI test");
        t.setDaemon(true);
        t.start();
    }

    private static void run(JsonArray steps, Path out) {
        var results = new JsonArray();
        var mc = Minecraft.getInstance();
        try {
            Files.createDirectories(out);
            // wait for the title screen
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(180);
            while (System.nanoTime() < deadline && !onRender(mc, () -> mc.gui != null && mc.gui.overlay() == null
                && (mc.gui.screen() instanceof net.minecraft.client.gui.screens.TitleScreen
                || mc.gui.screen() instanceof net.minecraft.client.gui.screens.ConfirmScreen))) Thread.sleep(250);
            Thread.sleep(1500);
            for (var el : steps) {
                JsonObject s = el.getAsJsonObject();
                var r = new JsonObject();
                r.add("step", s);
                try {
                    String note = step(mc, s, out);
                    r.addProperty("ok", true);
                    if (note != null) r.addProperty("note", note);
                } catch (Throwable e) {
                    r.addProperty("ok", false);
                    r.addProperty("error", e.toString());
                }
                results.add(r);
                write(out, results);
            }
        } catch (Throwable e) {
            var r = new JsonObject();
            r.addProperty("fatal", e.toString());
            results.add(r);
            write(out, results);
        }
    }

    private static String step(Minecraft mc, JsonObject s, Path out) throws Exception {
        if (s.has("wait")) {
            Thread.sleep((long) (s.get("wait").getAsDouble() * 1000));
            return null;
        }
        if (s.has("wait_world")) {
            long end = System.nanoTime() + (long) (s.get("wait_world").getAsDouble() * 1e9);
            while (System.nanoTime() < end) {
                if (onRender(mc, () -> mc.level != null && mc.player != null && mc.gui.screen() == null)) return "in world";
                Thread.sleep(250);
            }
            throw new IllegalStateException("no world after " + s.get("wait_world").getAsDouble() + " s");
        }
        if (s.has("shot")) {
            String name = s.get("shot").getAsString();
            var done = new CompletableFuture<String>();
            mc.execute(() -> net.minecraft.client.Screenshot.takeScreenshot(mc.gameRenderer.mainRenderTarget(), image ->
                net.minecraft.util.Util.ioPool().execute(() -> {
                    try (image) {
                        image.writeToFile(out.resolve(name + ".png"));
                        done.complete(name);
                    } catch (Exception e) {
                        done.completeExceptionally(e);
                    }
                })));
            done.get(20, TimeUnit.SECONDS);
            Thread.sleep(300);
            return null;
        }
        if (s.has("open")) {
            String what = s.get("open").getAsString();
            onRender(mc, () -> {
                Screen parent = mc.gui.screen();
                Screen next = switch (what) {
                    case "settings" -> new AnnealSettingsScreen(parent);
                    case "status" -> TextPages.status(parent);
                    case "compatibility" -> TextPages.compatibility(parent);
                    case "dialog" -> new net.minecraft.client.gui.screens.ConfirmScreen(ok -> {}, Component.translatable("anneal.send.title"),
                        Component.translatable("anneal.send.body"), Component.translatable("anneal.send.yes"), net.minecraft.network.chat.CommonComponents.GUI_CANCEL);
                    case "conflict" -> ConflictScreen.question(parent);
                    case "modmenu" -> modMenu(parent);
                    case "modmenu_config" -> new ModMenuIntegration().getModConfigScreenFactory().create(parent);
                    case "title" -> new net.minecraft.client.gui.screens.TitleScreen();
                    case "pause" -> new net.minecraft.client.gui.screens.PauseScreen(true);
                    case "send_confirm" -> { ReportSending.ask(parent); yield mc.gui.screen(); }
                    case "close" -> null;
                    default -> throw new IllegalArgumentException("unknown screen " + what);
                };
                mc.gui.setScreen(next);
                return true;
            });
            Thread.sleep(700);
            return null;
        }
        if (s.has("world")) {
            // QuickWorld from here: opens or creates the named world once the title screen is showing
            Path game = FabricLoader.getInstance().getGameDir();
            Files.writeString(game.resolve(dev.anneal.client.play.QuickWorld.FILE), s.get("world").toString(), StandardCharsets.UTF_8);
            dev.anneal.client.play.QuickWorld.arm(game);
            return null;
        }
        if (s.has("hud")) {
            String v = s.get("hud").getAsString();
            onRender(mc, () -> {
                AnnealSettings.get().hud = v;
                dev.anneal.client.FrameStatsOverlay.setMode(v);
                return true;
            });
            return null;
        }
        if (s.has("corner")) {
            String v = s.get("corner").getAsString();
            onRender(mc, () -> {
                dev.anneal.client.FrameStatsOverlay.setCorner(v);
                return true;
            });
            return null;
        }
        if (s.has("conflict_use")) {
            int[] n = new int[1];
            onRender(mc, () -> {
                try {
                    n[0] = ConflictScreen.disable(ConflictScreen.plan());
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
                return true;
            });
            return "disabled " + n[0];
        }
        if (s.has("conflict_keep")) {
            onRender(mc, () -> {
                var st = AnnealSettings.get();
                for (var c : dev.anneal.client.support.ModCompat.conflicts()) st.keepMods.add(c.id());
                st.save();
                return true;
            });
            return null;
        }
        if (s.has("retry")) {
            AnnealMode.clearFailedStart();
            return null;
        }
        if (s.has("update")) {
            long end = System.nanoTime() + (long) (s.get("update").getAsDouble() * 1e9);
            dev.anneal.client.update.Updater.awaitSettled(java.time.Duration.ofNanos(Math.max(0, end - System.nanoTime())));
            onRender(mc, () -> {
                dev.anneal.client.update.Updater.install();
                return true;
            });
            while (System.nanoTime() < end) {
                var state = dev.anneal.client.update.Updater.status().state();
                if (state == dev.anneal.client.update.Updater.State.INSTALLED || state == dev.anneal.client.update.Updater.State.FAILED)
                    return state.name();
                Thread.sleep(250);
            }
            throw new IllegalStateException("update still " + dev.anneal.client.update.Updater.status().state());
        }
        if (s.has("restore_mods")) {
            onRender(mc, () -> {
                ConflictScreen.restoreDisabled();
                return true;
            });
            return null;
        }
        if (s.has("send")) {
            var zip = DiagnosticsReport.create();
            var r = dev.anneal.client.support.ReportUpload.send(zip);
            if (r.id() == null) throw new IllegalStateException("upload failed: " + r.error());
            return "sent " + r.id();
        }
        if (s.has("report")) {
            return DiagnosticsReport.create().toString();
        }
        if (s.has("quit")) {
            write(out, null);
            mc.execute(mc::stop);
            return null;
        }
        throw new IllegalArgumentException("unknown step " + s);
    }

    private static Screen modMenu(Screen parent) {
        try {
            var api = Class.forName("com.terraformersmc.modmenu.api.ModMenuApi");
            return (Screen) api.getMethod("createModsScreen", Screen.class).invoke(null, parent);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Mod Menu is not installed", e);
        }
    }

    /** Runs on the render thread and waits for the answer. */
    private static boolean onRender(Minecraft mc, java.util.function.BooleanSupplier body) throws Exception {
        var f = new CompletableFuture<Boolean>();
        mc.execute(() -> {
            try {
                f.complete(body.getAsBoolean());
            } catch (Throwable t) {
                f.completeExceptionally(t);
            }
        });
        return f.get(30, TimeUnit.SECONDS);
    }

    private static synchronized void write(Path out, JsonArray steps) {
        try {
            var o = new JsonObject();
            o.addProperty("mode", AnnealMode.kind().name());
            o.addProperty("reason", AnnealMode.reason());
            if (steps != null) o.add("steps", steps);
            var n = new JsonArray();
            for (var x : Notices.all()) {
                var j = new JsonObject();
                j.addProperty("level", x.level().name());
                j.addProperty("id", x.id());
                j.addProperty("title", x.title());
                j.addProperty("detail", x.detail());
                n.add(j);
            }
            o.add("notices", n);
            var feats = new JsonObject();
            for (var f : FeatureCatalog.all()) feats.addProperty(f.id(), FeatureCatalog.enabled(f) ? "on" : FeatureCatalog.unavailable(f) != null ? "unavailable" : "off");
            o.add("features", feats);
            Path target = out.resolve(steps == null ? "result-final.json" : "result.json");
            Files.writeString(target, o.toString(), StandardCharsets.UTF_8);
        } catch (Exception ignored) {
            // the screenshots remain
        }
    }
}
