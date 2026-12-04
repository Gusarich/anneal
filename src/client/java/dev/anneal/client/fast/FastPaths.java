package dev.anneal.client.fast;

import com.google.gson.JsonObject;
import java.nio.ByteOrder;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Byte-exact CPU writers. Each path writes the same vertex or index bytes as
 * vanilla and uses vanilla whenever its preconditions do not hold. Player builds always use these
 * paths on supported byte orders. Development builds can switch them for comparisons.
 */
public final class FastPaths {
    /** Entity models: {@code ModelPart.Cube.compile}. */
    public static boolean model = initial("model");
    /** Item and block-item quads: {@code VertexConsumer.putBakedQuad} from the item feature renderer. */
    public static boolean item = initial("item");
    /** Text glyph quads: {@code BakedSheetGlyph.render}. */
    public static boolean text = initial("text");
    /** Sorted translucent index buffers: {@code MeshData.SortState.writeSortedIndexBuffer}. */
    public static boolean index = initial("index");
    /** The fast writers store little-endian values directly; vanilla does the same on this platform. */
    public static final boolean SUPPORTED = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;

    private FastPaths() {}

    private static boolean initial(String name) {
        return ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN
                && (!dev.anneal.BuildProfile.DEVELOPMENT || !"false".equalsIgnoreCase(System.getProperty("anneal.fast." + name)));
    }

    public static boolean model() { return dev.anneal.BuildProfile.DEVELOPMENT ? model : SUPPORTED; }
    public static boolean item() { return dev.anneal.BuildProfile.DEVELOPMENT ? item : SUPPORTED; }
    public static boolean text() { return dev.anneal.BuildProfile.DEVELOPMENT ? text : SUPPORTED; }
    public static boolean index() { return dev.anneal.BuildProfile.DEVELOPMENT ? index : SUPPORTED; }

    public static Map<String, Boolean> states() {
        var states = new LinkedHashMap<String, Boolean>();
        states.put("model", model());
        states.put("item", item());
        states.put("text", text());
        states.put("index", index());
        return states;
    }

    /** Development control. Returns false in player builds or for an unknown name. */
    public static boolean set(String name, boolean on) {
        if (!dev.anneal.BuildProfile.DEVELOPMENT) return false;
        boolean value = on && SUPPORTED;
        switch (name) {
            case "model" -> model = value;
            case "item" -> item = value;
            case "text" -> text = value;
            case "index" -> index = value;
            case "all" -> {
                model = value;
                item = value;
                text = value;
                index = value;
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    public static JsonObject snapshot() {
        var out = new JsonObject();
        states().forEach(out::addProperty);
        return out;
    }
}
