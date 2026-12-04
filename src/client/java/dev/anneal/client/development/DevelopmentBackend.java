package dev.anneal.client.development;

/** Launch overrides are packaged only in development builds. */
public final class DevelopmentBackend {
    private DevelopmentBackend() {}
    public static boolean validation(java.nio.file.Path game) {
        return java.nio.file.Files.exists(game.resolve("anneal-metal-validation.txt"));
    }
    public static boolean suppressStartupDialog(java.nio.file.Path game) {
        return java.nio.file.Files.exists(game.resolve("anneal-ui-test-no-dialog.txt"));
    }
    public static String baseText(java.nio.file.Path game) throws java.io.IOException {
        var file=game.resolve("anneal-metal-options.json");
        return java.nio.file.Files.exists(file)?java.nio.file.Files.readString(file):"{}";
    }
    public static boolean useMetal(java.nio.file.Path game) {
        var file=game.resolve("anneal-backend.txt");
        try {
            if(java.nio.file.Files.exists(file)&&!java.nio.file.Files.readString(file).trim().equals("metal")) {
                dev.anneal.client.support.Notices.warn("backend-marker","Anneal's Metal renderer is off for this launch",
                    "anneal-backend.txt in the game folder selects another renderer. Delete the file to use Metal.");
                return false;
            }
        } catch(java.io.IOException failure) {
            dev.anneal.client.support.Notices.warn("backend-marker","Could not read anneal-backend.txt",failure.toString());
        }
        return true;
    }
    public static com.google.gson.JsonObject applyOnceOverlay(java.nio.file.Path game,com.google.gson.JsonObject base,String baseText)throws java.io.IOException {
        var merged=base.deepCopy();
        var overlayFile=game.resolve("anneal-metal-options-once.json");
        com.google.gson.JsonObject overlay=null;
        if(java.nio.file.Files.exists(overlayFile)){
            String text=java.nio.file.Files.readString(overlayFile);
            java.nio.file.Files.delete(overlayFile);
            overlay=com.google.gson.JsonParser.parseString(text).getAsJsonObject();
            for(String key:overlay.keySet())
                if(!dev.anneal.client.metal.MetalOptionKeys.KNOWN.contains(key))throw new IllegalArgumentException("Unknown option \""+key+"\" in anneal-metal-options-once.json");
            for(var entry:overlay.entrySet())merged.add(entry.getKey(),entry.getValue());
        }
        merged=dev.anneal.client.config.LaunchOptions.restrict(merged);
        var record=new com.google.gson.JsonObject();
        record.addProperty("base_sha256",dev.anneal.client.support.Hashes.sha256(baseText));
        record.add("overlay",overlay==null?com.google.gson.JsonNull.INSTANCE:overlay);
        record.add("merged",merged);
        try{
            var dir=game.resolve("anneal");java.nio.file.Files.createDirectories(dir);
            java.nio.file.Files.writeString(dir.resolve("last-effective-options.json"),record.toString());
        }catch(java.io.IOException e){dev.anneal.client.AnnealClient.LOGGER.warn("Anneal: last-effective-options.json",e);}
        dev.anneal.client.metal.MetalBackend.effectiveOptions=record;
        return merged;
    }
}
