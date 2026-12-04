package dev.anneal.client.text;

import com.google.gson.JsonObject;
import java.util.Locale;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.PlainTextContents;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.scores.PlayerTeam;
import org.jspecify.annotations.Nullable;

/**
 * Reuses stable name-tag components, measured widths and upside-down-name tests.
 * Vanilla otherwise rebuilds the component, team formatting and hover event on
 * every frame, preventing its per-component visual-order memo from hitting.
 *
 * <ul>
 * <li>Display name: per entity, the component vanilla built and the inputs it was built from, by identity: custom name,
 * team, the team's prefix, suffix and colour (every {@code PlayerTeam} setter replaces the reference), the UUID string.
 * All equal: the same instance is returned, so vanilla's own per-instance visual-order memo hits.</li>
 * <li>Only for entity classes that do not override {@code getName}, {@code getTypeName}, {@code getDisplayName},
 * {@code createHoverEvent} or {@code getCustomName} (Player's own name methods depend on its fixed profile), and only for
 * text made of plain and translatable contents (keybind, score, selector, NBT and object contents can resolve
 * differently later).</li>
 * <li>Width: the memoized components' {@code Font.width} by (component, font, font epoch, language).</li>
 * <li>Upside-down: the custom name's string by (component, language).</li>
 * </ul>
 */
public final class NameTagMemo {
    private NameTagMemo() {}

    static volatile boolean enabled = true;
    static long hits, misses, missName, missTeam, missStyle, missUuid, missFirst, ineligible, unstable, widthHits, widthMisses, upsideHits, upsideMisses;
    /** Bumped by FontSet.resetTextures (every font reload). */
    public static volatile int fontEpoch;

    public static void configure(JsonObject json) {
        if (!dev.anneal.BuildProfile.DEVELOPMENT) return;
        if (!json.has("nametag_memo")) { enabled = true; return; }
        var v = json.get("nametag_memo");
        if (!v.isJsonPrimitive() || !v.getAsJsonPrimitive().isBoolean()) throw new IllegalArgumentException("nametag_memo must be boolean");
        enabled = v.getAsBoolean();
    }
    public static boolean enabled() { return !dev.anneal.BuildProfile.DEVELOPMENT || enabled; }
    public static void setEnabled(boolean on) { if (dev.anneal.BuildProfile.DEVELOPMENT) enabled = on; }

    /** An entity carrying its memo (NameTagEntityMixin adds the fields). */
    public interface Holder {
        @Nullable Entry anneal$nameTag();
        void anneal$nameTag(Entry entry);
        @Nullable Upside anneal$upside();
        void anneal$upside(Upside upside);
    }

    /** A memoized display name and its inputs. Immutable: a change replaces the entry. */
    public static final class Entry {
        final Object customName, team, prefix, suffix, colour, uuid;
        final Component value;
        Entry(@Nullable Object customName, @Nullable Object team, @Nullable Object prefix, @Nullable Object suffix, @Nullable Object colour,
              @Nullable Object uuid, Component value) {
            this.customName = customName; this.team = team; this.prefix = prefix; this.suffix = suffix; this.colour = colour; this.uuid = uuid; this.value = value;
        }
        /** 0 when every input is the same object, else which one differs (1 name, 2 team, 3 prefix/suffix/colour, 4 UUID). */
        int differs(@Nullable Object customName, @Nullable Object team, @Nullable Object prefix, @Nullable Object suffix, @Nullable Object colour, @Nullable Object uuid) {
            if (this.customName != customName) return 1;
            if (this.team != team) return 2;
            if (this.prefix != prefix || this.suffix != suffix || this.colour != colour) return 3;
            if (this.uuid != uuid) return 4;
            return 0;
        }
    }

    /** The upside-down check's string for one custom-name component under one language. */
    public static final class Upside { Object name, language; String string; }

    // ------------------------------------------------------------------ eligibility

    static final String[] NAME_METHODS = {"getName", "getTypeName", "getDisplayName", "createHoverEvent", "getCustomName"};

    /** True when no class from {@code type} up to Entity (exclusive) declares a name method, Player's own excepted. */
    static boolean eligibleClass(Class<?> type, Class<?> stop, @Nullable Class<?> player) {
        for (Class<?> c = type; c != null && c != stop; c = c.getSuperclass()) {
            for (String m : NAME_METHODS) {
                boolean declared;
                try { c.getDeclaredMethod(m); declared = true; } catch (NoSuchMethodException e) { declared = false; }
                if (!declared) continue;
                if (c == player && (m.equals("getName") || m.equals("getDisplayName"))) continue;
                return false;
            }
        }
        return true;
    }

    private static final ClassValue<Boolean> ELIGIBLE = new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) { return eligibleClass(type, Entity.class, Player.class); }
    };

    /** Plain and translatable contents only (with their arguments and siblings): text that resolves the same later. */
    static boolean stableText(Component c) {
        var contents = c.getContents();
        if (contents instanceof TranslatableContents t) {
            for (Object arg : t.getArgs()) if (arg instanceof Component a && !stableText(a)) return false;
        } else if (!(contents instanceof PlainTextContents)) return false;
        for (Component s : c.getSiblings()) if (!stableText(s)) return false;
        return true;
    }

    // ------------------------------------------------------------------ display name

    /** EntityRenderer.getNameTag, before {@code getDisplayName()}: the memoized component, or null (the caller builds and stores). */
    public static @Nullable Component cached(Entity entity) {
        if (!enabled()) return null;
        if (!ELIGIBLE.get(entity.getClass())) { ineligible++; return null; }
        return cachedFor((Holder) entity, entity.getCustomName(), entity.getTeam(), entity.getStringUUID());
    }

    /** {@link #cached}'s comparison for given inputs. */
    static @Nullable Component cachedFor(Holder holder, @Nullable Object customName, @Nullable PlayerTeam team, @Nullable Object uuid) {
        Entry m = holder.anneal$nameTag();
        if (m == null) { missFirst++; misses++; return null; }
        int d = team == null
            ? m.differs(customName, null, null, null, null, uuid)
            : m.differs(customName, team, team.getPlayerPrefix(), team.getPlayerSuffix(), team.getColor(), uuid);
        if (d == 0) { hits++; return m.value; }
        misses++;
        switch (d) { case 1 -> missName++; case 2 -> missTeam++; case 3 -> missStyle++; default -> missUuid++; }
        return null;
    }

    /** After a miss: remember what {@code getDisplayName()} returned (the same thread, nothing ran in between). */
    public static Component store(Entity entity, Component fresh) {
        if (!enabled() || fresh == null || !ELIGIBLE.get(entity.getClass())) return fresh;
        return storeFor((Holder) entity, entity.getCustomName(), entity.getTeam(), entity.getStringUUID(), fresh);
    }

    /** {@link #store} for given inputs. */
    static Component storeFor(Holder holder, @Nullable Object customName, @Nullable PlayerTeam team, @Nullable Object uuid, Component fresh) {
        if (!stableText(fresh)) { unstable++; return fresh; }
        var entry = team == null
            ? new Entry(customName, null, null, null, null, uuid, fresh)
            : new Entry(customName, team, team.getPlayerPrefix(), team.getPlayerSuffix(), team.getColor(), uuid, fresh);
        holder.anneal$nameTag(entry);
        WIDTHS.register(fresh);
        return fresh;
    }

    // ------------------------------------------------------------------ widths

    /** Direct-mapped identity table of memoized components and their widths. Render thread. */
    static final class Widths {
        static final int SIZE = 1024;
        final Object[] key = new Object[SIZE], font = new Object[SIZE], language = new Object[SIZE];
        final int[] width = new int[SIZE], epoch = new int[SIZE];
        final boolean[] known = new boolean[SIZE];
        static int slot(Object o) { int h = System.identityHashCode(o); return (h ^ (h >>> 10)) & (SIZE - 1); }
        void register(Object component) { int s = slot(component); key[s] = component; known[s] = false; font[s] = null; language[s] = null; }
        /** The width, or Integer.MIN_VALUE when not registered or computed under other inputs. */
        int lookup(Object component, Object f, Object lang, int ep) {
            int s = slot(component);
            if (key[s] != component || !known[s] || font[s] != f || language[s] != lang || epoch[s] != ep) return Integer.MIN_VALUE;
            return width[s];
        }
        /** Remembers a computed width for a registered component. */
        void computed(Object component, Object f, Object lang, int ep, int w) {
            int s = slot(component);
            if (key[s] != component) return;
            font[s] = f; language[s] = lang; epoch[s] = ep; width[s] = w; known[s] = true;
        }
        boolean registered(Object component) { return key[slot(component)] == component; }
    }
    static final Widths WIDTHS = new Widths();

    /** SubmitNodeCollection.submitNameTag's width: the memoized value, or Integer.MIN_VALUE (the caller measures, then {@link #widthComputed}). */
    public static int width(Object font, Object text) {
        if (!enabled()) return Integer.MIN_VALUE;
        int w = WIDTHS.lookup(text, font, net.minecraft.locale.Language.getInstance(), fontEpoch);
        if (w != Integer.MIN_VALUE) widthHits++;
        return w;
    }
    public static void widthComputed(Object font, Object text, int w) {
        if (!enabled() || !WIDTHS.registered(text)) return;
        widthMisses++;
        WIDTHS.computed(text, font, net.minecraft.locale.Language.getInstance(), fontEpoch, w);
    }

    // ------------------------------------------------------------------ upside-down names

    /** LivingEntityRenderer.isEntityUpsideDown's {@code customName.getString()}: the remembered string, or null. */
    public static @Nullable String upside(Entity entity, Component name) {
        if (!enabled()) return null;
        return upsideFor((Holder) entity, name, net.minecraft.locale.Language.getInstance());
    }
    public static void upsideComputed(Entity entity, Component name, String s) {
        if (!enabled()) return;
        upsideStore((Holder) entity, name, net.minecraft.locale.Language.getInstance(), s);
    }
    static @Nullable String upsideFor(Holder h, Component name, Object language) {
        Upside u = h.anneal$upside();
        if (u != null && u.name == name && u.language == language) { upsideHits++; return u.string; }
        return null;
    }
    static void upsideStore(Holder h, Component name, Object language, String s) {
        if (!stableText(name)) return;
        upsideMisses++;
        Upside u = h.anneal$upside();
        if (u == null) { u = new Upside(); h.anneal$upside(u); }
        u.name = name; u.language = language; u.string = s;
    }

    public static JsonObject diagnostics() {
        var o = new JsonObject();
        o.addProperty("enabled", enabled());
        o.addProperty("hits", hits);
        o.addProperty("misses", misses);
        o.addProperty("miss_first", missFirst);
        o.addProperty("miss_name", missName);
        o.addProperty("miss_team", missTeam);
        o.addProperty("miss_style", missStyle);
        o.addProperty("miss_uuid", missUuid);
        o.addProperty("ineligible", ineligible);
        o.addProperty("unstable_text", unstable);
        o.addProperty("width_hits", widthHits);
        o.addProperty("width_misses", widthMisses);
        o.addProperty("upside_hits", upsideHits);
        o.addProperty("upside_misses", upsideMisses);
        return o;
    }

    public static String summary() {
        return String.format(Locale.ROOT, "nametag_memo %s: hits %d, misses %d, width hits %d, upside hits %d",
            enabled() ? "on" : "off", hits, misses, widthHits, upsideHits);
    }
}
