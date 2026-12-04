package dev.anneal.client.text;

import com.google.gson.JsonObject;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * Reuses a glowing sign line's eight-offset outline layout.
 *
 * The key contains its immutable sequence, font, reload epoch, position bits and colour.
 * Obfuscated text and live sprite fonts always use fresh layouts. Each sequence owns one
 * outline slot, so its layout is released with the sequence.
 */
public final class OutlineMemo {
    private OutlineMemo() {}

    static volatile boolean enabled = !dev.anneal.BuildProfile.DEVELOPMENT;
    static long hits, misses, stores, unclean;

    /** One remembered outline layout and the inputs it was built from (render thread). */
    static final class Slot {
        Object font, value;
        int epoch, x, y, color;
    }

    public static void configure(JsonObject json) {
        if (!dev.anneal.BuildProfile.DEVELOPMENT) return;
        if (!json.has("outline_memo")) { enabled = false; return; }
        var v = json.get("outline_memo");
        if (!v.isJsonPrimitive() || !v.getAsJsonPrimitive().isBoolean()) throw new IllegalArgumentException("outline_memo must be boolean");
        enabled = v.getAsBoolean();
    }

    public static boolean enabled() { return !dev.anneal.BuildProfile.DEVELOPMENT || enabled; }

    public static void setEnabled(boolean on) { if (dev.anneal.BuildProfile.DEVELOPMENT) enabled = on; }

    /** The layout kept for exactly these arguments, or null. */
    public static @Nullable Object lookup(TextSequence.Seq s, Object font, float x, float y, int color) {
        Slot t = s.outline;
        if (t != null && t.font == font && t.epoch == TextSequence.fontEpoch && t.x == Float.floatToRawIntBits(x)
            && t.y == Float.floatToRawIntBits(y) && t.color == color) {
            hits++;
            return t.value;
        }
        misses++;
        return null;
    }

    /** After a miss: keep what vanilla built, unless the sequence draws random glyphs or uses a non-resource font. */
    public static void store(TextSequence.Seq s, Object font, float x, float y, int color, Object value) {
        if (!TextSequence.clean(s)) { unclean++; return; }
        Slot t = s.outline;
        if (t == null) s.outline = t = new Slot();
        t.font = font;
        t.epoch = TextSequence.fontEpoch;
        t.x = Float.floatToRawIntBits(x);
        t.y = Float.floatToRawIntBits(y);
        t.color = color;
        t.value = value;
        stores++;
    }

    public static JsonObject diagnostics() {
        var o = new JsonObject();
        o.addProperty("enabled", enabled());
        o.addProperty("hits", hits);
        o.addProperty("misses", misses);
        o.addProperty("stored", stores);
        o.addProperty("not_cacheable", unclean);
        return o;
    }

    public static String summary() {
        return String.format(Locale.ROOT, "outline_memo %s: outline hits %d of %d, stored %d, not cacheable %d",
            enabled() ? "on" : "off", hits, hits + misses, stores, unclean);
    }
}
