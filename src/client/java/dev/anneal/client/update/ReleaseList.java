package dev.anneal.client.update;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;

/**
 * The release list the updater reads from {@code https://annealmc.com/updates/v1/<minecraft version>.json}, written by
 * tools/release_list.py (its docstring is the format's reference). Format 1:
 * <pre>
 * {"format": 1, "minecraft": "26.3", "releases": [
 *   {"version": "0.2.0+mc26.3", "channel": "stable", "published": "2026-11-02T12:00:00Z",
 *    "url": "https://...", "file": "anneal-0.2.0+mc26.3.jar", "size": 1234567, "sha256": "...",
 *    "signature": "...", "notes": "https://..."}]}
 * </pre>
 * Unknown fields are ignored, so later lists can add some. A release with a missing or malformed field is skipped (and
 * named in {@link #skipped}), not fatal; a list whose format is not 1 is not read at all.
 */
public record ReleaseList(String minecraft, List<Entry> releases, List<String> skipped) {
    public static final int FORMAT = 1;
    /** Larger lists are refused: a list holds one entry per release. */
    public static final int MAX_BYTES = 1 << 20;
    private static final int MAX_RELEASES = 2000;

    /** One release; {@link #fields} gives what its signature covers. */
    public record Entry(ReleaseVersion version, String channel, String published, URI url, String file, long size,
                        String sha256, String signature, URI notes) {
        public ReleaseSignature.Fields fields(String minecraft) {
            return new ReleaseSignature.Fields(version.text(), minecraft, channel, file, size, sha256);
        }
    }

    /** Thrown for a list that is not format 1 or not a list at all. */
    public static final class Unreadable extends Exception {
        public Unreadable(String message) { super(message); }
    }

    public static ReleaseList parse(String json) throws Unreadable {
        JsonObject root;
        try {
            root = JsonParser.parseString(json).getAsJsonObject();
        } catch (RuntimeException e) {
            throw new Unreadable("not a JSON object");
        }
        return parse(root);
    }

    public static ReleaseList parse(JsonObject root) throws Unreadable {
        Long format = integer(root.get("format"));
        if (format == null || format != FORMAT) throw new Unreadable("format " + root.get("format") + " is not " + FORMAT);
        String minecraft = string(root.get("minecraft"));
        if (minecraft == null || !ReleaseSignature.MINECRAFT.matcher(minecraft).matches()) throw new Unreadable("no Minecraft version");
        if (root.get("releases") == null || !root.get("releases").isJsonArray()) throw new Unreadable("no releases array");
        var entries = new ArrayList<Entry>();
        var skipped = new ArrayList<String>();
        int index = 0;
        for (JsonElement e : root.getAsJsonArray("releases")) {
            if (index++ >= MAX_RELEASES) {
                skipped.add("releases after the first " + MAX_RELEASES);
                break;
            }
            try {
                entries.add(entry(e));
            } catch (IllegalArgumentException x) {
                skipped.add("release " + (index - 1) + ": " + x.getMessage());
            }
        }
        return new ReleaseList(minecraft, List.copyOf(entries), List.copyOf(skipped));
    }

    private static Entry entry(JsonElement e) {
        if (e == null || !e.isJsonObject()) throw new IllegalArgumentException("not an object");
        JsonObject o = e.getAsJsonObject();
        String versionText = require(o, "version");
        ReleaseVersion version = ReleaseVersion.parse(versionText);
        if (version == null) throw new IllegalArgumentException("version \"" + versionText + "\" is not an Anneal version");
        String channel = require(o, "channel");
        String file = require(o, "file");
        Long size = integer(o.get("size"));
        if (size == null) throw new IllegalArgumentException("size is not a whole number");
        String sha256 = require(o, "sha256");
        String signature = require(o, "signature");
        URI url = uri(require(o, "url"));
        URI notes = notes(string(o.get("notes")));
        String published = string(o.get("published"));
        var entry = new Entry(version, channel, published == null ? "" : published, url, file, size, sha256, signature, notes);
        // The signature's own field rules, with a stand-in Minecraft version (the list's is checked once, above).
        String problem = ReleaseSignature.problem(entry.fields("0"));
        if (problem != null) throw new IllegalArgumentException(problem);
        return entry;
    }

    private static String require(JsonObject o, String key) {
        String s = string(o.get(key));
        if (s == null || s.isEmpty()) throw new IllegalArgumentException("no " + key);
        return s;
    }

    private static String string(JsonElement e) {
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() ? e.getAsString() : null;
    }

    private static Long integer(JsonElement e) {
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) return null;
        try {
            return e.getAsBigDecimal().longValueExact();
        } catch (ArithmeticException | NumberFormatException x) {
            return null;
        }
    }

    /** The release notes link: optional and unsigned, so anything but an HTTPS URL counts as none. */
    private static URI notes(String s) {
        if (s == null || s.isEmpty()) return null;
        try {
            URI u = new URI(s);
            return "https".equalsIgnoreCase(u.getScheme()) && u.getHost() != null ? u : null;
        } catch (java.net.URISyntaxException x) {
            return null;
        }
    }

    private static URI uri(String s) {
        try {
            URI u = new URI(s);
            if (u.getScheme() == null || u.getHost() == null) throw new IllegalArgumentException("\"" + s + "\" is not an absolute URL");
            return u;
        } catch (java.net.URISyntaxException x) {
            throw new IllegalArgumentException("\"" + s + "\" is not a URL");
        }
    }
}
