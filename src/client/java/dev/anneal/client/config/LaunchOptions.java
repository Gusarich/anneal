package dev.anneal.client.config;

import com.google.gson.JsonObject;

/** Fixed defaults with platform/mod restrictions. Development builds may supply test overrides. */
public final class LaunchOptions {
    private LaunchOptions() {}

    public static JsonObject apply(JsonObject base) {
        var json = new JsonObject();
        FeatureCatalog.CORE.forEach((k, v) -> json.addProperty(k, (Boolean) v));
        for (var f : FeatureCatalog.all()) write(json, f, f.defaultOn());
        for (var e : base.entrySet()) json.add(e.getKey(), e.getValue());
        // Automatic keep-warm follows the power/display gate.
        json.addProperty("gpu_keep_warm_auto", true);
        return restrict(json);
    }

    /** Applies the same restrictions after the final override, before effective options are recorded. */
    public static JsonObject restrict(JsonObject json) {
        for (var f : FeatureCatalog.all()) {
            if (FeatureCatalog.unavailable(f) != null) write(json, f, false);
        }
        FeatureCatalog.reportUnavailable();
        return json;
    }

    static void write(JsonObject json, FeatureCatalog.Feature f, boolean on) {
        switch (f.encoding()) {
            case BOOLEAN -> json.addProperty(f.option(), on);
            case OCCLUSION -> json.addProperty("occlusion", on ? "cull" : "off");
        }
    }

}
