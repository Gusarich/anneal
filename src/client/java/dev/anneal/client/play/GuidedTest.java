package dev.anneal.client.play;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.anneal.client.AnnealClient;
import dev.anneal.client.config.LiveSwitches;
import dev.anneal.client.support.Hashes;
import dev.anneal.client.fast.FastPaths;
import dev.anneal.client.metal.MetalPresent;
import dev.anneal.client.metal.OcclusionCulling;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;

/**
 * A test that runs itself: it switches settings on a schedule and tells the player on screen what
 * to do (big title and a sound at every change, a countdown in the action bar), then restores the
 * original settings. Started by {@code /anneal test}, or with no command at all when the game
 * directory holds {@value #FILE}: that plan starts a few seconds after the player joins a world and
 * the file is deleted when the test begins, so it runs once.
 *
 * <p>Each step is logged as a {@code cycle_block} recorder event with its settings and a
 * {@code group} name for analysis; unspecified settings keep their value from before the test.
 * Blind steps show only their label (for example "A"/"B"), never the setting behind it. Render
 * thread only (client ticks and commands run there).
 */
public final class GuidedTest {
    /** One step. Null settings keep the value from before the test. {@code verify} (nullable) runs the pixel
     * check on those features when the step starts; the step lasts at least until the check reports. */
    public record Step(String title, String say, int seconds, Boolean fast,
                       String group, OcclusionCulling.Mode occlusion, List<String> verify,
                       double[] teleport, Fly fly, Boolean lightThread, Boolean grid,
                       Map<String, Boolean> toggles, List<String> commands, Map<String, Double> numbers, double screenshotAt,
                       boolean screenshotHud, JsonObject raw) {
        /** Analysis counts this step (false: a settle or warm-up step). */
        boolean measure() { return !raw.has("measure") || raw.get("measure").getAsBoolean(); }

        /** No title or sound at the step's start (they land inside measured frames); the action bar stays. */
        boolean quiet() { return raw.has("quiet") && raw.get("quiet").getAsBoolean(); }
    }

    /**
     * The runtime switches a step may set by name ({@code "particle_fast": true},
     * {@code "icb": "off"}); each is restored when the test ends.
     */
    private static final Map<String, LiveSwitches.Toggle> TOGGLES = LiveSwitches.toggles();
    private static final Map<String, LiveSwitches.Number> NUMBERS = LiveSwitches.numbers();
    private static final Map<String, LiveSwitches.Choice> CHOICES = LiveSwitches.choices();
    private static final Map<String, Double> savedNumbers = new java.util.LinkedHashMap<>();
    private static final Map<String, String> savedChoices = new java.util.LinkedHashMap<>();

    /**
     * Automatic flight for a step: every client tick the player looks along {@code yaw}/{@code pitch} and moves
     * {@code speed} blocks per second horizontally along {@code yaw}, at a constant height, in spectator mode
     * (no collisions) when {@code spectator}. Yaw follows Minecraft: 0 = south (+Z), 90 = west, 180 = north, -90 = east.
     */
    public record Fly(float yaw, float pitch, double speed, boolean spectator, float yawRate, float weaveDeg, float weaveSeconds) {
        public Fly(float yaw, float pitch, double speed, boolean spectator) { this(yaw, pitch, speed, spectator, 0f, 0f, 0f); }
        /** Heading after {@code ticks}: the base yaw, plus a constant turn, plus a sinusoidal weave. */
        float yawAt(long ticks) {
            double t = ticks / 20.0;
            double weave = weaveSeconds > 0 ? weaveDeg * Math.sin(2 * Math.PI * t / weaveSeconds) : 0;
            return (float) (yaw + yawRate * t + weave);
        }
    }

    public record Plan(String name, int startDelaySeconds, List<Step> steps, String end, boolean quitAtEnd) {
        public Plan(String name, int startDelaySeconds, List<Step> steps, String end) { this(name, startDelaySeconds, steps, end, false); }
    }

    public static final String FILE = "anneal-test-once.json";
    /** SHA-256 of the armed or running plan file's text (logged with every step). */
    private static String armedSha = "", planSha = "";

    private static final long SECOND = 1_000_000_000L;

    private static Path armedFile;
    private static Plan armed;
    private static String armError;
    private static long countdownStart = -1, nextHud;
    private static boolean warnedRecorder;

    private static Plan plan;
    private static boolean active;
    private static int index;
    private static long stepStart;
    private static Map<String, Boolean> savedFast;
    private static OcclusionCulling.Mode savedOcclusion;
    private static String savedGameMode;
    private static boolean savedLightThread, savedGrid;
    private static final Map<String, Boolean> savedToggles = new java.util.LinkedHashMap<>();
    private static boolean spectatorByTest;
    private static long flyTicks;
    /** The current step's screen toggling ({@link #screens}): ticks so far, whether the open screen is the test's, totals. */
    private static long screenTicks;
    private static boolean screenByTest;
    static long screensOpened, screensClosed;
    private static boolean shotTaken;
    private static String shotFolder;

    /** A PNG of the frame into anneal/screenshots/<test start>/ (written off the render thread). */
    private static void screenshot(Minecraft mc, String name) {
        if (shotFolder == null) shotFolder = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        Path dir = mc.gameDirectory.toPath().resolve("anneal").resolve("screenshots").resolve(shotFolder);
        PlayRecorder.setting("screenshot", dir.resolve(name + ".png").toString());
        net.minecraft.client.Screenshot.takeScreenshot(mc.gameRenderer.mainRenderTarget(), image ->
                net.minecraft.util.Util.ioPool().execute(() -> {
                    try (image) {
                        Files.createDirectories(dir);
                        image.writeToFile(dir.resolve(name + ".png"));
                    } catch (Exception e) {
                        AnnealClient.LOGGER.warn("Anneal test screenshot failed", e);
                    }
                }));
    }
    private static long quitAt = -1;
    /** Server plans pause over a world change and restart the step (see tick); the limit before the plan ends. */
    private static boolean serverPlan, restartedStep;
    private static long outOfWorldSince = -1;
    static final long WORLD_CHANGE_LIMIT = 60 * SECOND;
    /** A HUD-free screenshot in progress: its name, ticks left before the capture, and the HUD state to restore. */
    private static String shotName;
    private static int shotTicks;
    private static boolean shotHudWas;

    private GuidedTest() {}

    // ---------------------------------------------------------------- plans

    private static final java.util.Set<String> PLAN_KEYS = java.util.Set.of("name", "start_delay_seconds", "quit_at_end", "end", "steps", "comment");
    private static final java.util.Set<String> STEP_KEYS = java.util.Set.of("title", "say", "seconds", "occlusion", "teleport",
            "fly", "verify", "commands", "group", "fast", "light_thread", "grid", "screenshot_at",
            "screenshot_hud", "comment", "measure", "quiet", "until", "freeze", "render_distance", "shots", "capture", "ground", "remesh",
            "screens");
    private static final java.util.Set<String> UNTIL_KEYS = java.util.Set.of("compile_queue_below", "max_seconds", "min_seconds");
    private static final java.util.Set<String> SHOT_KEYS = java.util.Set.of("at", "name", "toggles", "hud");
    private static final java.util.Set<String> SCREEN_KEYS = java.util.Set.of("every_ticks", "screen");

    private static final java.util.Set<String> BOOLEAN_KEYS = java.util.Set.of("measure", "quiet", "freeze", "screenshot_hud", "fast",
            "light_thread", "grid", "remesh");
    private static final java.util.Set<String> NUMBER_KEYS = java.util.Set.of("seconds", "render_distance", "screenshot_at");
    private static final java.util.Set<String> STRING_KEYS = java.util.Set.of("title", "say", "group", "occlusion", "capture", "ground");

    private static boolean isBoolean(JsonElement e) { return e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean(); }
    private static boolean isNumber(JsonElement e) { return e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber(); }
    private static boolean isString(JsonElement e) { return e.isJsonPrimitive() && e.getAsJsonPrimitive().isString(); }

    /**
     * Value types of a step, checked at arming time: a wrong type (a string where a number belongs, "yes" for true)
     * would otherwise throw in the middle of a test or silently read as false.
     */
    private static void validateTypes(JsonObject s) {
        for (var e : s.entrySet()) {
            String k = e.getKey();
            JsonElement v = e.getValue();
            if ((BOOLEAN_KEYS.contains(k) || TOGGLES.containsKey(k)) && !isBoolean(v)) throw new IllegalArgumentException(k + " must be true or false");
            if ((NUMBER_KEYS.contains(k) || NUMBERS.containsKey(k)) && !isNumber(v)) throw new IllegalArgumentException(k + " must be a number");
            if (STRING_KEYS.contains(k) && !isString(v)) throw new IllegalArgumentException(k + " must be a string");
        }
        if (s.has("teleport")) {
            var t = s.get("teleport");
            if (!t.isJsonArray() || t.getAsJsonArray().size() != 3) throw new IllegalArgumentException("teleport must be [x, y, z]");
            for (JsonElement c : t.getAsJsonArray()) if (!isNumber(c)) throw new IllegalArgumentException("teleport must be numbers");
        }
        if (s.has("screens")) {
            if (!s.get("screens").isJsonObject()) throw new IllegalArgumentException("screens must be an object");
            for (var e : s.getAsJsonObject("screens").entrySet()) {
                if (!SCREEN_KEYS.contains(e.getKey())) throw new IllegalArgumentException("unknown screens key " + e.getKey());
                if (e.getKey().equals("screen") ? !isString(e.getValue()) || !java.util.Set.of("inventory", "chat").contains(e.getValue().getAsString())
                        : !isNumber(e.getValue()))
                    throw new IllegalArgumentException(e.getKey().equals("screen") ? "screens screen must be inventory or chat" : "screens every_ticks must be a number");
            }
        }
        for (String list : new String[]{"verify", "commands"})
            if (s.has(list)) {
                if (!s.get(list).isJsonArray()) throw new IllegalArgumentException(list + " must be a list of strings");
                for (JsonElement c : s.getAsJsonArray(list)) if (!isString(c)) throw new IllegalArgumentException(list + " must be a list of strings");
            }
        if (s.has("fly") && !s.get("fly").isJsonObject()) throw new IllegalArgumentException("fly must be an object");
        if (s.has("until")) {
            if (!s.get("until").isJsonObject()) throw new IllegalArgumentException("until must be an object");
            for (var e : s.getAsJsonObject("until").entrySet())
                if (!isNumber(e.getValue())) throw new IllegalArgumentException("until " + e.getKey() + " must be a number");
        }
        if (s.has("shots")) {
            if (!s.get("shots").isJsonArray()) throw new IllegalArgumentException("shots must be a list");
            for (JsonElement e : s.getAsJsonArray("shots")) {
                if (!e.isJsonObject()) throw new IllegalArgumentException("each shot must be an object");
                JsonObject shot = e.getAsJsonObject();
                if (shot.has("at") && !isNumber(shot.get("at"))) throw new IllegalArgumentException("shot at must be a number");
                if (shot.has("hud") && !isBoolean(shot.get("hud"))) throw new IllegalArgumentException("shot hud must be true or false");
                if (shot.has("name") && !isString(shot.get("name"))) throw new IllegalArgumentException("shot name must be a string");
                if (shot.has("toggles")) {
                    if (!shot.get("toggles").isJsonObject()) throw new IllegalArgumentException("shot toggles must be an object");
                    for (var t : shot.getAsJsonObject("toggles").entrySet())
                        if (!isBoolean(t.getValue())) throw new IllegalArgumentException("shot toggle " + t.getKey() + " must be true or false");
                }
            }
        }
    }

    /** The newer step keys: shapes and ranges checked at arming time, like the rest. */
    private static void validateExtras(JsonObject s) {
        validateTypes(s);
        if (s.has("ground") && !java.util.Set.of("floor", "water", "cave").contains(s.get("ground").getAsString()))
            throw new IllegalArgumentException("ground is floor, water or cave");
        if (s.has("capture")) {
            String tag = s.get("capture").getAsString();
            if (!tag.matches("[A-Za-z0-9_.-]{1,64}") || tag.contains("..")) throw new IllegalArgumentException("capture tags use 1-64 letters, digits, '.', '-' or '_'");
        }
        if (s.has("render_distance")) {
            int rd = s.get("render_distance").getAsInt();
            if (rd < 2 || rd > 32) throw new IllegalArgumentException("render_distance must be 2..32");
        }
        if (s.has("until")) {
            JsonObject u = s.getAsJsonObject("until");
            for (String k : u.keySet()) if (!UNTIL_KEYS.contains(k)) throw new IllegalArgumentException("unknown until key \"" + k + "\"");
            if (!u.has("max_seconds")) throw new IllegalArgumentException("until needs max_seconds");
            double m = u.get("max_seconds").getAsDouble();
            if (!(m > 0 && m <= 600)) throw new IllegalArgumentException("until max_seconds must be 0..600");
            if (u.has("min_seconds")) {
                if (!isNumber(u.get("min_seconds"))) throw new IllegalArgumentException("until min_seconds must be a number");
                double min = u.get("min_seconds").getAsDouble();
                if (!(min >= 0 && min <= 60)) throw new IllegalArgumentException("until min_seconds must be 0..60");
            }
        }
        if (s.has("shots")) for (JsonElement e : s.getAsJsonArray("shots")) {
            JsonObject shot = e.getAsJsonObject();
            for (String k : shot.keySet()) if (!SHOT_KEYS.contains(k)) throw new IllegalArgumentException("unknown shot key \"" + k + "\"");
            if (!shot.has("at")) throw new IllegalArgumentException("a shot needs at");
            if (shot.has("toggles")) for (String k : shot.getAsJsonObject("toggles").keySet())
                if (!TOGGLES.containsKey(k)) throw new IllegalArgumentException("unknown shot toggle \"" + k + "\"");
        }
    }

    /** A misspelt key would silently do nothing in a measured leg: reject the plan instead (shown in chat). */
    private static void checkKeys(JsonObject o, java.util.Set<String> known, String what) {
        for (String key : o.keySet())
            if (!known.contains(key) && !TOGGLES.containsKey(key) && !NUMBERS.containsKey(key) && !CHOICES.containsKey(key))
                throw new IllegalArgumentException("unknown " + what + " key \"" + key + "\"");
    }

    /** A step's choice value, lower case, checked against the choice's values (at parse time). */
    private static String choice(JsonObject s, String name) {
        String value = s.get(name).getAsString().toLowerCase(Locale.ROOT);
        if (!CHOICES.get(name).values().contains(value))
            throw new IllegalArgumentException(name + " must be one of " + new java.util.TreeSet<>(CHOICES.get(name).values()) + ", not \"" + value + "\"");
        return value;
    }

    static Plan parse(JsonObject o) {
        checkKeys(o, PLAN_KEYS, "plan");
        for (String k : new String[]{"start_delay_seconds"})
            if (o.has(k) && !isNumber(o.get(k))) throw new IllegalArgumentException(k + " must be a number");
        if (o.has("quit_at_end") && !isBoolean(o.get("quit_at_end"))) throw new IllegalArgumentException("quit_at_end must be true or false");
        for (String k : new String[]{"name", "end"})
            if (o.has(k) && !isString(o.get(k))) throw new IllegalArgumentException(k + " must be a string");
        if (!o.has("steps") || !o.get("steps").isJsonArray()) throw new IllegalArgumentException("plan needs \"steps\"");
        var steps = new ArrayList<Step>();
        for (JsonElement e : o.getAsJsonArray("steps")) {
            JsonObject s = e.getAsJsonObject();
            checkKeys(s, STEP_KEYS, "step");
            int seconds = s.get("seconds").getAsInt();
            if (seconds < 3 || seconds > 600) throw new IllegalArgumentException("step seconds must be 3..600");
            OcclusionCulling.Mode occlusion = null;
            if (s.has("occlusion")) {
                occlusion = OcclusionCulling.parse(s.get("occlusion").getAsString());
                if (occlusion == null) throw new IllegalArgumentException("unknown occlusion mode " + s.get("occlusion"));
            }
            double[] teleport = null;
            if (s.has("teleport")) {
                var t = s.getAsJsonArray("teleport");
                if (t.size() != 3) throw new IllegalArgumentException("teleport needs [x, y, z]");
                teleport = new double[]{t.get(0).getAsDouble(), t.get(1).getAsDouble(), t.get(2).getAsDouble()};
            }
            Fly fly = null;
            if (s.has("fly")) {
                JsonObject f = s.getAsJsonObject("fly");
                double speed = f.has("speed") ? f.get("speed").getAsDouble() : 20.0;
                if (!(speed >= 0 && speed <= 200)) throw new IllegalArgumentException("fly speed must be 0..200 blocks/s (0 hovers)");
                fly = new Fly(f.has("yaw") ? f.get("yaw").getAsFloat() : -90f, f.has("pitch") ? f.get("pitch").getAsFloat() : 10f,
                        speed, !f.has("spectator") || f.get("spectator").getAsBoolean(),
                        f.has("yaw_rate") ? f.get("yaw_rate").getAsFloat() : 0f,
                        f.has("weave_deg") ? f.get("weave_deg").getAsFloat() : 0f,
                        f.has("weave_seconds") ? f.get("weave_seconds").getAsFloat() : 0f);
            }
            List<String> verify = null;
            if (s.has("verify")) {
                verify = new ArrayList<>();
                for (JsonElement f : s.getAsJsonArray("verify")) verify.add(f.getAsString());
            }
            var toggles = new java.util.LinkedHashMap<String, Boolean>();
            for (String name : TOGGLES.keySet()) if (s.has(name)) toggles.put(name, s.get(name).getAsBoolean());
            var numbers = new java.util.LinkedHashMap<String, Double>();
            for (String name : NUMBERS.keySet()) if (s.has(name)) numbers.put(name, s.get(name).getAsDouble());
            for (String name : CHOICES.keySet()) if (s.has(name)) choice(s, name);   // applied from the step's raw JSON
            var commands = new ArrayList<String>();
            if (s.has("commands")) for (JsonElement c : s.getAsJsonArray("commands")) commands.add(c.getAsString().replaceFirst("^/", ""));
            steps.add(new Step(text(s, "title", "Next step"), text(s, "say", "Play normally"), seconds,
                    s.has("fast") ? s.get("fast").getAsBoolean() : null,
                    text(s, "group", null), occlusion, verify, teleport, fly,
                    s.has("light_thread") ? s.get("light_thread").getAsBoolean() : null,
                    s.has("grid") ? s.get("grid").getAsBoolean() : null, toggles, commands, numbers,
                    s.has("screenshot_at") ? s.get("screenshot_at").getAsDouble() : -1,
                    s.has("screenshot_hud") && s.get("screenshot_hud").getAsBoolean(), s.deepCopy()));
            validateExtras(s);
        }
        if (steps.isEmpty() || steps.size() > 200) throw new IllegalArgumentException("a plan needs 1..200 steps");
        return withDelay(new Plan(text(o, "name", "custom test"), 10, steps, text(o, "end", "Test done. You can quit now.")), o);
    }

    private static Plan withDelay(Plan p, JsonObject o) {
        int delay = o.has("start_delay_seconds") ? clamp(o.get("start_delay_seconds").getAsInt(), 3, 120) : p.startDelaySeconds();
        String name = o.has("name") ? o.get("name").getAsString() : p.name();
        String end = o.has("end") ? o.get("end").getAsString() : p.end();
        boolean quit = o.has("quit_at_end") && o.get("quit_at_end").getAsBoolean();
        return new Plan(name, delay, p.steps(), end, quit);
    }

    // ---------------------------------------------------------------- arming and commands

    /** Client startup: arms {@value #FILE} if the game directory has one (deleted when the test begins). */
    public static void arm(Path gameDir) {
        try {
            Path file = gameDir.resolve(FILE);
            if (!Files.isRegularFile(file)) return;
            armedFile = file;
            try {
                String text = Files.readString(file);
                armedSha = Hashes.sha256(text);
                armed = parse(JsonParser.parseString(text).getAsJsonObject());
                AnnealClient.LOGGER.info("Anneal guided test armed from {}: {} ({} steps)", file, armed.name(), armed.steps().size());
            } catch (Exception e) {
                armed = null;
                armError = e.getMessage();
                AnnealClient.LOGGER.error("Anneal guided test file {} is invalid", file, e);
            }

        } finally {
            publishState();
        }
    }

    /** Plan files for {@code /anneal test <name>}: {@code anneal/plans/<name>.json} in the game directory. */
    public static Path plansDir() {
        return Minecraft.getInstance().gameDirectory.toPath().resolve("anneal/plans");
    }

    /** Names of the plan files, sorted. */
    public static List<String> planNames() {
        var names = new ArrayList<String>();
        try (var listing = Files.list(plansDir())) {
            listing.map(f -> f.getFileName().toString()).filter(n -> n.endsWith(".json")).map(n -> n.substring(0, n.length() - 5))
                    .filter(n -> n.matches("[A-Za-z0-9_-]{1,64}")).sorted().forEach(names::add);
        } catch (Exception ignored) {
            // no plans folder
        }
        return names;
    }

    /**
     * {@code /anneal test <name>}: arms {@code anneal/plans/<name>.json} without relaunching (the file is kept, so a plan
     * can be rerun). Validated like {@value #FILE}; starts after the plan's countdown.
     */
    public static String startNamed(String name) {
        try {
            if (active) return "The Anneal test is already running (step " + (index + 1) + "/" + plan.steps().size() + "). /anneal test stop ends it.";
            if (name == null || !name.matches("[A-Za-z0-9_-]{1,64}")) return "Plan names use 1-64 letters, digits, '-' or '_'.";
            Path file = plansDir().resolve(name + ".json");
            if (!Files.isRegularFile(file)) {
                var names = planNames();
                return "No plan " + file + (names.isEmpty() ? " (the folder has no plans)." : ". Plans: " + String.join(", ", names));
            }
            try {
                String text = Files.readString(file);
                Plan p = parse(JsonParser.parseString(text).getAsJsonObject());
                armed = p;
                armedSha = Hashes.sha256(text);
                armedFile = null;
                armError = null;
                countdownStart = -1;
                AnnealClient.LOGGER.info("Anneal guided test armed from {}: {} ({} steps)", file, p.name(), p.steps().size());
                return "Anneal test '" + p.name() + "' (" + p.steps().size() + " steps) starting in " + p.startDelaySeconds()
                        + " s. Close chat and follow the instructions on screen.";
            } catch (Exception e) {
                AnnealClient.LOGGER.error("Anneal plan {} is invalid", file, e);
                return "Plan " + name + " is invalid: " + e.getMessage();
            }

        } finally {
            publishState();
        }
    }

    public static String stop() {
        try {
            if (active) {
                finish("stopped", false);
                return "Anneal test stopped; settings restored.";
            }
            if (armed != null) {
                armed = null;
                return "Anneal test cancelled before it started.";
            }
            return "No Anneal test is running.";

        } finally {
            publishState();
        }
    }

    public static boolean active() {
        return active;
    }

    // ---------------------------------------------------------------- per tick

    /** End of every client tick. */
    public static void tick(Minecraft mc) {
        try {
            tickInner(mc);
        } catch (RuntimeException e) {
            // A failing step must not take vanilla's crash path (the world would be saved mid-test, e.g. in spectator).
            AnnealClient.LOGGER.error("Anneal guided test failed; ending it and restoring settings", e);
            armed = null;
            if (active) {
                try {
                    finish("error", false);
                } catch (RuntimeException again) {
                    active = false;
                    AnnealClient.LOGGER.error("Anneal guided test could not restore every setting", again);
                }
            }
            try {
                chat(mc, Component.literal("Anneal test stopped after an error (" + e + "). Check the log for details.").withStyle(ChatFormatting.RED));
            } catch (RuntimeException ignored) {
                // no chat (left the world)
            }
        } finally {
            publishState();
        }
    }

    private static void publishState() {
        TestState.publish(armed != null || active, active && frozenByTest);
    }

    private static void tickInner(Minecraft mc) {
        long now = System.nanoTime();
        if (quitAt > 0 && now >= quitAt) {
            quitAt = -1;
            AnnealClient.LOGGER.info("Anneal guided test: quitting as the plan requested");
            mc.stop();
            return;
        }
        boolean inWorld = mc.level != null && mc.player != null;
        if (!active) {
            if (!inWorld) {
                countdownStart = -1;
                return;
            }
            if (armError != null) {
                chat(mc, Component.literal("Anneal test file is invalid (" + armError + "). Check the log for details.").withStyle(ChatFormatting.RED));
                armError = null;
            }
            if (armed == null) return;
            if (ExactnessCheck.active()) {
                countdownStart = -1; // start counting once the pixel check has reported
                return;
            }
            if (countdownStart < 0) {
                countdownStart = now;
                nextHud = now;
            }
            long left = armed.startDelaySeconds() * SECOND - (now - countdownStart);
            if (left <= 0) {
                String problem = begin(mc, armed, now);
                if (problem != null) {
                    if (!warnedRecorder) chat(mc, Component.literal(problem).withStyle(ChatFormatting.RED));
                    warnedRecorder = true;
                    countdownStart = now; // try again in a while (for example once the recorder starts)
                }
                return;
            }
            if (now >= nextHud) {
                actionBar(mc, "Anneal test starts in " + (left + SECOND - 1) / SECOND + " s. Just play normally");
                nextHud = now + SECOND;
            }
            return;
        }
        if (!inWorld) {
            // A server moves the player between worlds (Hypixel: lobby to game, about 2-5 s): a server plan waits up to
            // a minute and restarts the current step in the next world. Singleplayer, or a longer absence, ends the plan.
            if (!serverPlan) { finish("left_world", false); return; }
            if (outOfWorldSince < 0) {
                outOfWorldSince = now;
                PlayRecorder.setting("test_paused", "world change");
            } else if (now - outOfWorldSince > WORLD_CHANGE_LIMIT) finish("left_world", false);
            return;
        }
        if (outOfWorldSince >= 0) {
            // Back in a world: the step starts over (a new block marked restart; the analysis drops the interrupted leg).
            outOfWorldSince = -1;
            restartedStep = true;
            try { apply(mc, now); } finally { restartedStep = false; }
            return;
        }
        // Vanilla's inactivity limit caps the game at 30 FPS after a minute without input; a guided
        // test is deliberate activity (auto-flight asks for hands off), so it counts as input.
        mc.getFramerateLimitTracker().onInputReceived();
        Step step = plan.steps().get(index);
        if (pendingRemesh) {
            pendingRemesh = false;
            if (mc.levelExtractor != null && mc.level != null) {
                mc.levelExtractor.allChanged();
                PlayRecorder.setting("remesh", "all");
                if (untilCondition != null) {   // the until (and its wait_ms) starts at the rebuild
                    untilStart = now;
                    untilDeadline = now + (long) (untilCondition.get("max_seconds").getAsDouble() * SECOND);
                }
            }
        }
        if (untilCondition != null) {
            // The step's timer starts once its condition holds (or its max_seconds pass).
            boolean met = untilMet(mc, untilCondition);
            if (!met && now < untilDeadline) {
                if (now >= nextHud) {
                    actionBar(mc, "Anneal test " + (index + 1) + "/" + plan.steps().size() + ". Waiting for loading to settle");
                    nextHud = now + SECOND;
                }
                return;
            }
            var e = new JsonObject();
            e.addProperty("met", met);
            e.addProperty("wait_ms", (now - untilStart) / 1_000_000);
            PlayRecorder.diagnostic("until_met", e);
            untilCondition = null;
            stepStart = now;
        }
        if (pendingGround != null) tryGround(mc);
        if (pendingCapture != null && now - stepStart >= SECOND && !ExactnessCheck.active()) {
            // One second after the step (or its until condition) starts, so a step's own freeze has reached the client.
            chat(mc, Component.literal(ExactnessCheck.capture(pendingCapture)).withStyle(ChatFormatting.GRAY));
            pendingCapture = null;
        }
        tickShots(mc, now, step);
        if (now - stepStart >= step.seconds() * SECOND && !ExactnessCheck.active() && activeShot == null && pendingCapture == null) {
            index++;
            if (index >= plan.steps().size()) {
                finish("done", true);
                return;
            }
            apply(mc, now);
            return;
        }
        if (step.fly() != null) fly(mc, step.fly(), step.fly().yawAt(++flyTicks));
        if (step.raw().has("screens")) screens(mc, step.raw().getAsJsonObject("screens"));
        if (step.screenshotAt() >= 0 && !shotTaken && now - stepStart >= (long) (step.screenshotAt() * SECOND)) {
            shotTaken = true;
            String name = String.format(Locale.ROOT, "%02d-%s", index + 1, (step.group() != null ? step.group() : "step").replaceAll("[^A-Za-z0-9._-]+", "_"));
            if (step.screenshotHud()) screenshot(mc, name);
            else {
                // Without the HUD (titles, action bar, overlay): hide it, let two ticks of frames render, capture, restore.
                shotHudWas = mc.gui.hud.isHidden();
                if (!shotHudWas) mc.gui.hud.toggle();
                shotName = name;
                shotTicks = 2;
            }
        } else if (shotTicks > 0 && --shotTicks == 0) {
            screenshot(mc, shotName);
            if (mc.gui.hud.isHidden() != shotHudWas) mc.gui.hud.toggle();
        }
        if (now >= nextHud) {
            long left = step.seconds() * SECOND - (now - stepStart);
            long s = (left + SECOND - 1) / SECOND;
            actionBar(mc, String.format(Locale.ROOT, "Anneal test %d/%d. %s. %d:%02d left", index + 1, plan.steps().size(), step.say(), s / 60, s % 60));
            nextHud = now + SECOND;
        }
    }

    private static String begin(Minecraft mc, Plan p, long now) {
        shotFolder = null;
        if (!PlayRecorder.recording()) return "The Anneal test needs the play recorder, which is not running.";
        metal = MetalPresent.active();
        if (!metal && needsMetal(p)) return "This Anneal test needs the Metal renderer, which is not running.";
        if (armedFile != null) {
            try {
                Files.deleteIfExists(armedFile);
            } catch (Exception e) {
                AnnealClient.LOGGER.warn("Could not delete {}", armedFile, e);
            }
            armedFile = null;
        }
        armed = null;
        plan = p;
        planSha = armedSha;
        savedRenderDistance = -1;
        frozenByTest = false;
        savedFast = FastPaths.states();
        savedOcclusion = OcclusionCulling.mode();
        savedLightThread = dev.anneal.client.flow.LightThread.enabled();
        savedGrid = dev.anneal.client.flow.SectionGrid.enabled();
        savedToggles.clear();
        TOGGLES.forEach((name, t) -> savedToggles.put(name, t.get().getAsBoolean()));
        savedNumbers.clear();
        NUMBERS.forEach((name, n) -> savedNumbers.put(name, n.get().getAsDouble()));
        savedChoices.clear();
        if (metal) CHOICES.forEach((name, c) -> savedChoices.put(name, c.get().get()));
        savedGameMode = mc.gameMode != null ? mc.gameMode.getPlayerMode().getName() : null;
        spectatorByTest = false;
        active = true;
        publishState();
        index = 0;
        serverPlan = mc.getSingleplayerServer() == null;
        outOfWorldSince = -1;
        apply(mc, now);
        return null;
    }

    /** Moves, titles and commands also work without Anneal's Metal backend. */
    private static boolean metal = true;

    private static boolean needsMetal(Plan p) {
        for (Step s : p.steps()) {
            if (s.occlusion() != null || s.fast() != null
                    || s.lightThread() != null || s.grid() != null || s.verify() != null)
                return true;
            if (!s.toggles().isEmpty() || !s.numbers().isEmpty()) return true;
            for (String k : CHOICES.keySet()) if (s.raw().has(k)) return true;
        }
        return false;
    }

    // Step state for the newer keys (render thread).
    private static int savedRenderDistance = -1;
    private static boolean frozenByTest;
    private static JsonObject untilCondition;
    private static long untilDeadline, untilStart;
    /** The step's remesh, run at the next tick (the switches are applied by then); its until then times the rebuild. */
    private static boolean pendingRemesh;
    private static final ArrayList<JsonObject> pendingShots = new ArrayList<>();
    private static JsonObject activeShot;
    private static int activeShotTicks;
    private static final Map<String, Boolean> shotSavedToggles = new java.util.LinkedHashMap<>();
    private static boolean shotSavedHud;
    /** The step's {@code capture} tag: an {@link ExactnessCheck#capture} once the step's until condition holds. */
    private static String pendingCapture;

    /** Render distance without switching the user's graphics preset to Custom (vanilla's callback would). */
    private static void setRenderDistance(Minecraft mc, int rd) {
        var flag = (dev.anneal.client.mixin.OptionsPresetAccessor) mc.options;
        boolean was = flag.anneal$applyingPreset();
        flag.anneal$setApplyingPreset(true);
        try {
            mc.options.renderDistance().set(rd);
        } finally {
            flag.anneal$setApplyingPreset(was);
        }
        mc.options.broadcastOptions();   // the integrated server follows
        PlayRecorder.setting("render_distance", String.valueOf(rd));
    }

    /** render_distance, freeze, until and shots of a step (any backend). */
    private static void applyExtras(Minecraft mc, Step step, long now) {
        JsonObject raw = step.raw();
        if (raw.has("render_distance")) {
            int rd = raw.get("render_distance").getAsInt();
            if (rd != mc.options.renderDistance().get()) {
                if (savedRenderDistance < 0) savedRenderDistance = mc.options.renderDistance().get();
                setRenderDistance(mc, rd);
            }
        } else if (savedRenderDistance >= 0 && mc.options.renderDistance().get() != savedRenderDistance) {
            setRenderDistance(mc, savedRenderDistance);   // a step without the key runs at the distance from before the test
        }
        boolean freeze = raw.has("freeze") && raw.get("freeze").getAsBoolean();
        if (freeze != frozenByTest && mc.player != null && mc.level != null && mc.hasSingleplayerServer()) {
            // Freeze only a running world, and unfreeze only what the test froze (the player may have frozen it).
            if (freeze && !mc.level.tickRateManager().isFrozen()) {
                mc.player.connection.sendCommand("tick freeze");
                frozenByTest = true;
                PlayRecorder.setting("tick_freeze", "on");
            } else if (!freeze) {
                mc.player.connection.sendCommand("tick unfreeze");
                frozenByTest = false;
                PlayRecorder.setting("tick_freeze", "off");
            }
        }
        untilCondition = raw.has("until") ? raw.getAsJsonObject("until") : null;
        if (untilCondition != null) {
            untilStart = now;
            untilDeadline = now + (long) (untilCondition.get("max_seconds").getAsDouble() * SECOND);
        }
        pendingShots.clear();
        if (raw.has("shots")) for (JsonElement e : raw.getAsJsonArray("shots")) pendingShots.add(e.getAsJsonObject());
        pendingCapture = raw.has("capture") ? raw.get("capture").getAsString() : null;
        pendingGround = raw.has("ground") ? raw.get("ground").getAsString() : null;
        // remesh: rebuilt on the next tick, after the step's switches are applied, so the rebuild uses the arm's settings.
        pendingRemesh = raw.has("remesh") && raw.get("remesh").getAsBoolean();
        groundTries = 0;
    }

    /** The step's {@code ground}: once the chunk under the player is loaded, moves them to the floor, under water or into a cave. */
    private static String pendingGround;
    private static int groundTries;

    private static void tryGround(Minecraft mc) {
        var p = mc.player;
        var level = mc.level;
        if (p == null || level == null) return;
        int bx = net.minecraft.util.Mth.floor(p.getX()), bz = net.minecraft.util.Mth.floor(p.getZ());
        if (level.getChunk(bx >> 4, bz >> 4, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, false) == null) {
            if (++groundTries > 300) {   // 15 s
                chat(mc, Component.literal("Anneal test: the chunk under the player never loaded; staying here.").withStyle(ChatFormatting.RED));
                PlayRecorder.setting("ground", pendingGround + ": chunk not loaded");
                pendingGround = null;
            }
            return;
        }
        String kind = pendingGround;
        pendingGround = null;
        double[] target = switch (kind) {
            case "floor" -> new double[]{p.getX(), level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, bx, bz), p.getZ()};
            case "water" -> waterSpot(level, bx, bz, p.getX(), p.getZ());
            case "cave" -> caveSpot(level, bx, bz);
            default -> null;
        };
        if (target == null) {
            chat(mc, Component.literal("Anneal test: no " + kind + " found near here; staying at this height.").withStyle(ChatFormatting.YELLOW));
            PlayRecorder.setting("ground", kind + ": none");
            return;
        }
        p.connection.sendCommand(String.format(Locale.ROOT, "tp @s %.2f %.2f %.2f %.1f %.1f", target[0], target[1], target[2], p.getYRot(), p.getXRot()));
        PlayRecorder.setting("ground", String.format(Locale.ROOT, "%s %.1f %.1f %.1f", kind, target[0], target[1], target[2]));
    }

    /** A few blocks above the sea floor under the water surface at the column, or null when it is not water. */
    private static double[] waterSpot(net.minecraft.client.multiplayer.ClientLevel level, int bx, int bz, double x, double z) {
        int surface = level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, bx, bz);   // first free block above water
        var pos = new net.minecraft.core.BlockPos.MutableBlockPos(bx, surface - 1, bz);
        if (level.getFluidState(pos).isEmpty()) return null;
        int y = surface - 1;
        while (y > level.getMinY() && !level.getFluidState(pos.setY(y)).isEmpty()) y--;
        int floor = y + 1;                           // first water block above the floor
        if (surface - floor < 4) return null;
        return new double[]{x, Math.max(floor + 1, Math.min(surface - 4, floor + 3)), z};
    }

    /** The largest air pocket (a run of air with a block under it, at least 3 high) below the surface within 8 blocks, or null. */
    private static double[] caveSpot(net.minecraft.client.multiplayer.ClientLevel level, int bx, int bz) {
        var pos = new net.minecraft.core.BlockPos.MutableBlockPos();
        double[] best = null;
        int bestRun = 0;
        for (int dx = -8; dx <= 8; dx += 2)
            for (int dz = -8; dz <= 8; dz += 2) {
                int x = bx + dx, z = bz + dz;
                if (level.getChunk(x >> 4, z >> 4, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, false) == null) continue;
                int top = level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z) - 6;
                int run = 0;
                for (int y = top; y >= level.getMinY() + 2; y--) {
                    boolean air = level.getBlockState(pos.set(x, y, z)).isAir();
                    if (air) { run++; continue; }
                    if (run >= 3 && run > bestRun) {
                        bestRun = run;
                        best = new double[]{x + 0.5, y + 1, z + 0.5};
                    }
                    run = 0;
                }
            }
        return best;
    }

    /** Whether a step's compile queue and elapsed-time conditions hold now. */
    private static boolean untilMet(Minecraft mc, JsonObject u) {
        // min_seconds: a rebuild has not queued anything on its first frame, so "queue below 1" must not hold that early.
        if (u.has("min_seconds") && System.nanoTime() - untilStart < (long) (u.get("min_seconds").getAsDouble() * SECOND)) return false;
        if (u.has("compile_queue_below")) {
            var dispatcher = mc.levelRenderer.sectionRenderDispatcher();
            if (dispatcher == null || dispatcher.getCompileQueueSize() >= u.get("compile_queue_below").getAsInt()) return false;
        }
        return true;
    }

    /** Every setting as applied for this step: the step's record carries it, so analysis need not replay events. */
    private static JsonObject effective(Minecraft mc) {
        var o = new JsonObject();
        TOGGLES.forEach((name, t) -> o.addProperty(name, t.get().getAsBoolean()));
        NUMBERS.forEach((name, n) -> o.addProperty(name, n.get().getAsDouble()));
        if (metal) {
            CHOICES.forEach((name, c) -> o.addProperty(name, c.get().get()));
            o.addProperty("present", MetalPresent.name(MetalPresent.mode()));
            o.addProperty("occlusion", OcclusionCulling.mode().name().toLowerCase(Locale.ROOT));
            o.addProperty("light_thread", dev.anneal.client.flow.LightThread.enabled());
            o.addProperty("incremental_sections", dev.anneal.client.flow.SectionGrid.enabled());
            FastPaths.states().forEach((name, on) -> o.addProperty("fast." + name, on));
        }
        o.addProperty("render_distance", mc.options.renderDistance().get());
        o.addProperty("tick_freeze", frozenByTest);
        return o;
    }

    /** The step's record extras (cycle_block) and the external status file anneal/test-status.json. */
    private static JsonObject stepRecord(Minecraft mc, Step step, String group, long now) {
        var extra = new JsonObject();
        extra.add("step", step.raw());
        extra.add("effective", effective(mc));
        extra.addProperty("measure", step.measure());
        if (restartedStep) extra.addProperty("restart", "world_change");
        extra.addProperty("plan_name", plan.name());
        extra.addProperty("plan_sha256", planSha);
        // Lifetime ring counters at the step start: consecutive steps' differences say whether a leg ever reset a set in use.
        if (metal) extra.add("icb_ring", dev.anneal.client.metal.IcbMode.ringStats());
        try {
            var status = new JsonObject();
            status.addProperty("plan", plan.name());
            status.addProperty("plan_sha256", planSha);
            status.addProperty("state", "running");
            status.addProperty("index", index + 1);
            status.addProperty("total", plan.steps().size());
            status.addProperty("group", group);
            status.addProperty("measure", step.measure());
            status.addProperty("step_start_ns", now);
            status.addProperty("epoch_ms", System.currentTimeMillis());
            status.addProperty("pid", ProcessHandle.current().pid());
            Path dir = mc.gameDirectory.toPath().resolve("anneal");
            Files.createDirectories(dir);
            Path tmp = dir.resolve("test-status.json.tmp");
            Files.writeString(tmp, status.toString());
            Files.move(tmp, dir.resolve("test-status.json"), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            AnnealClient.LOGGER.warn("Anneal test status file", e);
        }
        return extra;
    }

    /** anneal/test-status.json at the end of a test, so tools never see a finished test as still running. */
    private static void writeFinalStatus(String reason) {
        try {
            var status = new JsonObject();
            status.addProperty("plan", plan != null ? plan.name() : null);
            status.addProperty("plan_sha256", planSha);
            status.addProperty("state", reason);
            status.addProperty("index", index + 1);
            status.addProperty("total", plan != null ? plan.steps().size() : 0);
            status.addProperty("epoch_ms", System.currentTimeMillis());
            status.addProperty("pid", ProcessHandle.current().pid());
            Path dir = Minecraft.getInstance().gameDirectory.toPath().resolve("anneal");
            Files.createDirectories(dir);
            Path tmp = dir.resolve("test-status.json.tmp");
            Files.writeString(tmp, status.toString());
            Files.move(tmp, dir.resolve("test-status.json"), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            AnnealClient.LOGGER.warn("Anneal test status file", e);
        }
    }

    private static void apply(Minecraft mc, long now) {
        Step step = plan.steps().get(index);
        flyTicks = 0;
        if (screenByTest) {
            if (mc.gui.screen() != null) mc.gui.setScreen(null);   // a step never inherits the previous step's test screen
            screenByTest = false;
        }
        screenTicks = 0;
        shotTaken = false;
        stepStart = now;
        nextHud = now;
        applyExtras(mc, step, now);
        if (!metal) {
            applyPortable(mc, step);
            return;
        }
        boolean wantUncapped = step.toggles().getOrDefault("uncapped", Boolean.TRUE.equals(savedToggles.get("uncapped")));
        int mode = wantUncapped || MetalPresent.vsyncOff() ? MetalPresent.EARLY : MetalPresent.LATE;
        var before = FastPaths.states();
        savedFast.forEach(FastPaths::set);
        if (step.fast() != null) FastPaths.set("all", step.fast());
        logFastChanges(before);
        var occlusion = step.occlusion() != null ? step.occlusion() : savedOcclusion;
        if (occlusion != OcclusionCulling.mode()) {
            OcclusionCulling.setMode(occlusion);
            PlayRecorder.setting("occlusion", occlusion.name().toLowerCase(Locale.ROOT));
        }
        boolean lightThread = step.lightThread() != null ? step.lightThread() : savedLightThread;
        if (lightThread != dev.anneal.client.flow.LightThread.enabled()) {
            dev.anneal.client.flow.LightThread.setEnabled(lightThread);
            PlayRecorder.setting("light_thread", lightThread ? "on" : "off");
        }
        TOGGLES.forEach((name, t) -> {
            boolean want = step.toggles().containsKey(name) ? step.toggles().get(name)
                : Boolean.TRUE.equals(savedToggles.get(name));
            if (want != t.get().getAsBoolean()) {
                t.set().accept(want);
                PlayRecorder.setting(name, want ? "on" : "off");
            }
        });
        // Choices before numbers, so a step's numeric settings apply under its choices.
        CHOICES.forEach((name, c) -> {
            String want = step.raw().has(name) ? step.raw().get(name).getAsString().toLowerCase(Locale.ROOT)
                : savedChoices.get(name);
            if (want != null && !want.equals(c.get().get())) {
                c.set().accept(want);
                PlayRecorder.setting(name, want);
            }
        });
        NUMBERS.forEach((name, num) -> {
            double want = step.numbers().containsKey(name) ? step.numbers().get(name)
                : savedNumbers.get(name);
            if (want != num.get().getAsDouble()) {
                num.set().accept(want);
                PlayRecorder.setting(name, String.valueOf(want));
            }
        });
        boolean grid = step.grid() != null ? step.grid() : savedGrid;
        if (grid != dev.anneal.client.flow.SectionGrid.enabled()) {
            dev.anneal.client.flow.SectionGrid.setEnabled(grid);
            PlayRecorder.setting("incremental_sections", grid ? "on" : "off");
        }
        String group = step.group() != null ? step.group() : "step " + (index + 1);
        PlayRecorder.testStep(plan.name(), index + 1, plan.steps().size(), MetalPresent.name(mode), FastPaths.model,
                group, step.seconds(), stepRecord(mc, step, group, now));
        if (!step.quiet()) {
            title(mc, step.title(), step.say());
            sound(mc, 1.0F);
        }
        chat(mc, Component.literal("Anneal test " + (index + 1) + "/" + plan.steps().size() + ": " + step.title() + ". " + step.say()
                + " (" + step.seconds() + " s)").withStyle(ChatFormatting.GRAY));
        if (step.verify() != null) chat(mc, Component.literal(ExactnessCheck.start(step.verify())).withStyle(ChatFormatting.GRAY));
        moves(mc, step);
    }

    /**
     * The step's {@code shots}: at each {@code at} second, the shot's toggle overrides apply, the HUD
     * hides (unless {@code hud}), two ticks of frames render, the capture is taken, and everything is put back.
     */
    private static void tickShots(Minecraft mc, long now, Step step) {
        if (activeShot != null) {
            if (--activeShotTicks > 0) return;
            String name = String.format(Locale.ROOT, "%02d-%s", index + 1,
                    (activeShot.has("name") ? activeShot.get("name").getAsString() : (step.group() != null ? step.group() : "shot")).replaceAll("[^A-Za-z0-9._-]+", "_"));
            screenshot(mc, name);
            restoreShot(mc);
            return;
        }
        for (int i = 0; i < pendingShots.size(); i++) {
            JsonObject shot = pendingShots.get(i);
            if (now - stepStart < (long) (shot.get("at").getAsDouble() * SECOND)) continue;
            pendingShots.remove(i);
            activeShot = shot;
            activeShotTicks = 2;
            shotSavedToggles.clear();
            if (shot.has("toggles")) for (var entry : shot.getAsJsonObject("toggles").entrySet()) {
                var t = TOGGLES.get(entry.getKey());
                shotSavedToggles.put(entry.getKey(), t.get().getAsBoolean());
                t.set().accept(entry.getValue().getAsBoolean());
            }
            boolean hud = shot.has("hud") && shot.get("hud").getAsBoolean();
            shotSavedHud = mc.gui.hud.isHidden();
            if (!hud && !shotSavedHud) mc.gui.hud.toggle();
            return;
        }
    }

    private static void restoreShot(Minecraft mc) {
        shotSavedToggles.forEach((name, value) -> TOGGLES.get(name).set().accept(value));
        shotSavedToggles.clear();
        if (mc.gui.hud.isHidden() != shotSavedHud) mc.gui.hud.toggle();
        activeShot = null;
    }

    /** At the end of a test: render distance, tick freeze and shot overrides back as they were. */
    private static void restoreExtras(Minecraft mc) {
        if (activeShot != null) restoreShot(mc);
        pendingShots.clear();
        untilCondition = null;
        pendingCapture = null;
        pendingGround = null;
        if (frozenByTest && mc.player != null) {
            mc.player.connection.sendCommand("tick unfreeze");
            frozenByTest = false;
        }
        if (savedRenderDistance >= 0) {
            if (mc.options.renderDistance().get() != savedRenderDistance) setRenderDistance(mc, savedRenderDistance);
            savedRenderDistance = -1;
        }
    }

    /** The step's game mode for flight, teleport and commands. */
    private static void moves(Minecraft mc, Step step) {
        boolean wantSpectator = step.fly() != null && step.fly().spectator();
        if (wantSpectator && !spectatorByTest && mc.player != null) {
            mc.player.connection.sendCommand("gamemode spectator");
            spectatorByTest = true;
        } else if (!wantSpectator && spectatorByTest) restoreGameMode(mc);
        if (step.teleport() != null && mc.player != null) {
            double[] t = step.teleport();
            float yaw = step.fly() != null ? step.fly().yaw() : mc.player.getYRot(), pitch = step.fly() != null ? step.fly().pitch() : mc.player.getXRot();
            mc.player.connection.sendCommand(String.format(Locale.ROOT, "tp @s %.2f %.2f %.2f %.1f %.1f", t[0], t[1], t[2], yaw, pitch));
            PlayRecorder.setting("teleport", String.format(Locale.ROOT, "%.0f %.0f %.0f", t[0], t[1], t[2]));
        }
        if (mc.player != null) for (String command : step.commands()) {
            mc.player.connection.sendCommand(command);
            PlayRecorder.setting("command", command);
        }
    }

    /** A step without the Metal backend: the step's record, title, flight, teleport and commands. */
    private static void applyPortable(Minecraft mc, Step step) {
        String group = step.group() != null ? step.group() : "step " + (index + 1);
        PlayRecorder.testStep(plan.name(), index + 1, plan.steps().size(), "vanilla", false, group, step.seconds(),
                stepRecord(mc, step, group, System.nanoTime()));
        if (!step.quiet()) {
            title(mc, step.title(), step.say());
            sound(mc, 1.0F);
        }
        chat(mc, Component.literal("Anneal test " + (index + 1) + "/" + plan.steps().size() + ": " + step.title() + ". " + step.say()
                + " (" + step.seconds() + " s)").withStyle(ChatFormatting.GRAY));
        moves(mc, step);
    }

    private static void finish(String reason, boolean completed) {
        active = false;
        writeFinalStatus(reason);
        restoreExtras(Minecraft.getInstance());
        if (screenByTest) {   // a test screen never outlives the test
            screenByTest = false;
            if (Minecraft.getInstance().gui.screen() != null) Minecraft.getInstance().gui.setScreen(null);
        }
        if (shotTicks > 0) {   // a HUD-free screenshot was pending
            shotTicks = 0;
            var hud = Minecraft.getInstance().gui.hud;
            if (hud.isHidden() != shotHudWas) hud.toggle();
        }
        if (!metal) {
            finishPortable(reason, completed);
            return;
        }
        var before = FastPaths.states();
        savedFast.forEach(FastPaths::set);
        logFastChanges(before);
        if (spectatorByTest) restoreGameMode(Minecraft.getInstance());
        if (dev.anneal.client.flow.LightThread.enabled() != savedLightThread) dev.anneal.client.flow.LightThread.setEnabled(savedLightThread);
        if (dev.anneal.client.flow.SectionGrid.enabled() != savedGrid) dev.anneal.client.flow.SectionGrid.setEnabled(savedGrid);
        NUMBERS.forEach((name, num) -> {
            Double was = savedNumbers.get(name);
            if (was != null && was >= 0 && was != num.get().getAsDouble()) {   // negative: unknown when saved
                num.set().accept(was);
                PlayRecorder.setting(name, String.valueOf(was));
            }
        });
        TOGGLES.forEach((name, t) -> {
            Boolean was = savedToggles.get(name);
            if (was != null && was != t.get().getAsBoolean()) {
                t.set().accept(was);
                PlayRecorder.setting(name, was ? "on" : "off");
            }
        });
        CHOICES.forEach((name, c) -> {
            String was = savedChoices.get(name);
            if (was != null && !was.equals(c.get().get())) {
                c.set().accept(was);
                PlayRecorder.setting(name, was);
            }
        });
        if (savedOcclusion != null && OcclusionCulling.mode() != savedOcclusion) {
            OcclusionCulling.setMode(savedOcclusion);
            PlayRecorder.setting("occlusion", savedOcclusion.name().toLowerCase(Locale.ROOT));
        }
        PlayRecorder.cycleEnd(reason);
        var mc = Minecraft.getInstance();
        if (completed && plan.quitAtEnd()) quitAt = System.nanoTime() + 8 * SECOND;
        if (completed && mc.level != null) {
            title(mc, "Test done", plan.end());
            sound(mc, 2.0F);
            chat(mc, Component.literal("Anneal test done. " + plan.end()).withStyle(ChatFormatting.GREEN));
        }
    }

    private static void finishPortable(String reason, boolean completed) {
        var mc = Minecraft.getInstance();
        if (spectatorByTest) restoreGameMode(mc);
        PlayRecorder.cycleEnd(reason);
        if (completed && plan.quitAtEnd()) quitAt = System.nanoTime() + 8 * SECOND;
        if (completed && mc.level != null) {
            title(mc, "Test done", plan.end());
            sound(mc, 2.0F);
            chat(mc, Component.literal("Anneal test done. " + plan.end()).withStyle(ChatFormatting.GREEN));
        }
    }

    // ---------------------------------------------------------------- helpers

    /** One client tick of automatic flight: fixed view, constant horizontal velocity, constant height. */
    private static void fly(Minecraft mc, Fly f, float yaw) {
        var player = mc.player;
        if (player == null) return;
        float previous = player.getYRot();
        player.setYRot(yaw);
        player.setXRot(f.pitch());
        player.yRotO = f.yawRate() == 0f && f.weaveSeconds() == 0f ? yaw : previous;   // turning interpolates smoothly between ticks
        player.xRotO = f.pitch();
        player.setYHeadRot(yaw);
        double perTick = f.speed() / 20.0, radians = Math.toRadians(yaw);
        player.setDeltaMovement(-Math.sin(radians) * perTick, 0.0, Math.cos(radians) * perTick);
        player.getAbilities().flying = true;
    }

    /**
     * The step's screen toggling ({@code "screens": {"every_ticks": 50, "screen": "inventory"}}): every N client ticks the
     * step opens a screen (the player's inventory, or chat) through {@code Gui.setScreen}, as a key press does, or closes the
     * one it opened. Each open releases the mouse and each close grabs it (InputConstants' SDL warp and relative-mode
     * switch), the screen transitions used by this test. A screen the test did not open (a pause menu) is left alone.
     * Singleplayer only.
     */
    private static void screens(Minecraft mc, JsonObject e) {
        if (mc.player == null || !mc.hasSingleplayerServer()) return;
        int every = e.has("every_ticks") ? Math.max(5, Math.min(400, e.get("every_ticks").getAsInt())) : 50;
        if (++screenTicks % every != 0) return;
        var open = mc.gui.screen();
        if (open == null) {
            boolean chat = e.has("screen") && e.get("screen").getAsString().equals("chat");
            mc.gui.setScreen(chat ? new net.minecraft.client.gui.screens.ChatScreen("", false)
                : new net.minecraft.client.gui.screens.inventory.InventoryScreen(mc.player));
            screenByTest = true;
            screensOpened++;
        } else if (screenByTest) {
            mc.gui.setScreen(null);
            screenByTest = false;
            screensClosed++;
        }
    }

    private static void restoreGameMode(Minecraft mc) {
        spectatorByTest = false;
        if (mc.player != null && savedGameMode != null) mc.player.connection.sendCommand("gamemode " + savedGameMode);
    }

    private static void logFastChanges(Map<String, Boolean> before) {
        FastPaths.states().forEach((name, now) -> {
            if (!now.equals(before.get(name))) PlayRecorder.setting("fast." + name, now ? "on" : "off");
        });
    }

    private static void title(Minecraft mc, String title, String subtitle) {
        var hud = mc.gui.hud;
        hud.setTimes(5, 50, 10);
        hud.setSubtitle(Component.literal(subtitle).withStyle(ChatFormatting.YELLOW));
        hud.setTitle(Component.literal(title));
    }

    private static void actionBar(Minecraft mc, String text) {
        mc.gui.hud.setOverlayMessage(Component.literal(text).withStyle(ChatFormatting.AQUA), false);
    }

    private static void chat(Minecraft mc, Component message) {
        if (mc.level != null) mc.gui.hud.getChat().addClientSystemMessage(message);
    }

    private static void sound(Minecraft mc, float pitch) {
        try {
            mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.NOTE_BLOCK_PLING, pitch, 0.25F));
        } catch (RuntimeException e) {
            AnnealClient.LOGGER.debug("Anneal test sound unavailable", e);
        }
    }

    private static String text(JsonObject o, String key, String fallback) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : fallback;
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
