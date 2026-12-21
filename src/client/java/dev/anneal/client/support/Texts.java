package dev.anneal.client.support;

import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import net.fabricmc.loader.api.FabricLoader;

/**
 * Anneal's English texts (assets/anneal/lang/en_us.json) for strings built outside a screen: notices raised while the
 * renderer starts, before the game has loaded its language. Anneal ships English only, so this is the same text the
 * settings screens show.
 */
public final class Texts {
    private static volatile Map<String, String> texts;

    private Texts() {}

    /** The text for {@code key}, or the key itself when the language file lacks it. */
    public static String get(String key) {
        Map<String, String> t = texts;
        if (t == null) texts = t = load();
        return t.getOrDefault(key, key);
    }

    private static Map<String, String> load() {
        var out = new HashMap<String, String>();
        String json = readFromFabric();
        if (json == null) json = readFromClasspath();
        if (json != null) {
            try {
                for (var e : JsonParser.parseString(json).getAsJsonObject().entrySet())
                    out.put(e.getKey(), e.getValue().getAsString());
            } catch (RuntimeException e) {
                // keys stand in for the texts; the settings screens use the game's own copy of the same file
            }
        }
        return out;
    }

    private static String readFromFabric() {
        try {
            var path = FabricLoader.getInstance().getModContainer("anneal")
                .flatMap(m -> m.findPath("assets/anneal/lang/en_us.json"));
            return path.isPresent() ? Files.readString(path.get(), StandardCharsets.UTF_8) : null;
        } catch (IOException | RuntimeException | LinkageError e) {
            return null;
        }
    }

    private static String readFromClasspath() {
        try (var stream = Texts.class.getResourceAsStream("/assets/anneal/lang/en_us.json")) {
            return stream == null ? null : new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }
}
