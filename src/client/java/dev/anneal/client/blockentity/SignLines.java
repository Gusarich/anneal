package dev.anneal.client.blockentity;

import com.google.gson.JsonObject;
import java.util.Locale;
import net.minecraft.util.FormattedCharSequence;

/**
 * A sign line that is vanilla's
 * {@link FormattedCharSequence#EMPTY} is neither measured nor submitted ({@code AbstractSignRenderer.submitSignText},
 * SignLinesMixin).
 *
 * <p>Why: every sign submits eight lines, four per side, and the back side is {@code SignText.EMPTY} unless someone
 * wrote on it. An empty message ({@code ""} or {@code Component.empty()}) splits into no lines ({@code StringSplitter}
 * emits nothing for text without characters), so the renderer's split function returns {@code FormattedCharSequence.EMPTY}
 * for it. A hub sign with two lines of front text therefore pays six width calls and six text submits (a pose copy, a
 * submit record, a layout and a visit later) that draw nothing.
 *
 * <p>Exactness (26.3 sources): skipping the submit removes only a record that contributes nothing.
 * <ul>
 * <li>An EMPTY line is laid out as a {@code PreparedTextBuilder} that accepted no character: no glyphs, no
 * strikethrough or underline effect, no empty areas, and no background (sign text has background colour 0). Its visit
 * calls the glyph visitor zero times, so {@code TextFeatureRenderer.GlyphRenderer} never fetches a vertex builder: no
 * draw is opened and the group's {@code lastRenderType} is unchanged, so the draws, consolidation and bytes of every
 * other text are unchanged. Outlined (glowing) lines are the same: {@code prepare8xTextOutline} of EMPTY visits nothing.
 * The parallel text runs flush at the end of each string, so an empty string never splits or joins a run.</li>
 * <li>Sign text has an opaque colour and no background, so during level rendering it goes to the order's {@code solid}
 * phase (otherwise {@code texts}, or {@code oitTranslucent} with improved transparency): all are
 * {@code SimpleFeatureRenderPhase}s, where a text submit (not a {@code BatchableSubmit}) joins its feature type's
 * unbatched list, which is handed over as one group. Without the empty submits that group holds the same submits minus
 * them; if none is left the group is not created ({@code acceptFeatureGroup} ignores an empty list). Groups of other
 * feature types never merge in its place: each feature type appears once per phase and a group only extends a group of
 * the same type. The skipped group had no draws, so the feature renderer's later group indices and the index-count
 * requests (a maximum) are consistent. Sign text uses POLYGON_OFFSET, never the distance-sorted see-through phase (whose
 * comparator would break ties by submit index anyway, keeping the remaining submits' order).</li>
 * <li>Nothing else reads the dropped records: the level frame never asks {@code PreparedFrame.isEmpty()} (only the
 * screen-effects frame does), sign text never enters the outline, water-mask or see-through phases, and an executed
 * empty group only pushes a debug group (a no-op in MetalPass).</li>
 * <li>The skipped width call returns vanilla's value for EMPTY (0) and its result fed only the skipped submit.</li>
 * </ul>
 * Only the identity {@code EMPTY} is skipped: a line of spaces, or an empty sequence of another class, is drawn as before.
 */
public final class SignLines {
    private SignLines() {}

    private static volatile boolean enabled = false;
    static long skipped, submitted;

    public static void configure(JsonObject json) {
        if (!dev.anneal.BuildProfile.DEVELOPMENT) return;
        if (!json.has("sign_lines")) { enabled = false; return; }
        var v = json.get("sign_lines");
        if (!v.isJsonPrimitive() || !v.getAsJsonPrimitive().isBoolean()) throw new IllegalArgumentException("sign_lines must be boolean");
        enabled = v.getAsBoolean();
    }

    public static boolean enabled() { return !dev.anneal.BuildProfile.DEVELOPMENT || enabled; }

    public static void setEnabled(boolean on) { if (dev.anneal.BuildProfile.DEVELOPMENT) enabled = on; }

    /** True for vanilla's EMPTY sequence. Development builds can disable the shortcut. */
    public static boolean skip(FormattedCharSequence line) {
        return enabled() && line == FormattedCharSequence.EMPTY;
    }

    /** Render thread: a line skipped. */
    public static void countSkipped() { if (dev.anneal.BuildProfile.DEVELOPMENT) skipped++; }

    /** Render thread: a line submitted while the switch is on. */
    public static void countSubmitted() { if (dev.anneal.BuildProfile.DEVELOPMENT) submitted++; }

    public static JsonObject diagnostics() {
        var o = new JsonObject();
        o.addProperty("enabled", enabled());
        if (dev.anneal.BuildProfile.DEVELOPMENT) {
            o.addProperty("lines_skipped", skipped);
            o.addProperty("lines_submitted", submitted);
        }
        return o;
    }

    public static String summary() {
        long all = skipped + submitted;
        return String.format(Locale.ROOT, "sign_lines %s: %d of %d sign lines skipped (empty)", enabled() ? "on" : "off", skipped, all);
    }
}
