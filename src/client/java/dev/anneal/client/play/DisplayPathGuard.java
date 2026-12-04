package dev.anneal.client.play;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import java.util.function.Supplier;

/**
 * Watches the display path every 60 seconds while the game runs.
 *
 * <p>An overlapping window can make macOS composite the game instead of presenting it directly.
 * Each interval lists windows above the game without their titles, {@code WindowServer}'s CPU share
 * and known background apps. A change, or five minutes without a change, produces a diagnostic event.
 * The FPS overlay warns while an overlapping window is present.
 */
public final class DisplayPathGuard {
    private static final List<String> AGENTS = List.of("Wispr Flow", "SkyComputerUseClient", "screencaptureui", "Tunnel", "OBS", "obs",
            "ScreenFlow", "CleanShot", "Loom", "Rewind", "Raycast", "Bartender", "Rectangle", "Magnet", "Discord");
    private static final DisplayGuardLifecycle LIFECYCLE = new DisplayGuardLifecycle(DisplayPathGuard::check, DisplayPathGuard::failed, 10_000, 60_000);
    private static String lastKey = "";
    private static long lastEventNanos;

    private DisplayPathGuard() {}

    /** Text for the FPS overlay while a window overlaps the game, else null. */
    public static String warning() { return LIFECYCLE.warning(); }

    /** The ordinary HUD owns probing, including later off/on transitions. */
    public static void setEnabled(boolean enabled) { LIFECYCLE.setEnabled(enabled); }

    private static void failed(Throwable error) {
        dev.anneal.client.AnnealClient.LOGGER.error("Anneal display guard stopped after an error", error);
        dev.anneal.client.support.Notices.error("display-guard-failed", "Display checks stopped",
                "Turn the FPS overlay off and on to retry. " + error);
    }

    interface Processes { byte[] read() throws IOException,InterruptedException; }
    private static DisplayGuardLifecycle.Result check() throws InterruptedException {
        return check(dev.anneal.client.metal.MetalMetrics::overlayWindows,
                ()->OwnedProcessOutput.read(()->new ProcessBuilder("/bin/ps","-A","-o","pcpu=,comm=")
                        .redirectErrorStream(true).start(),2_000,1_048_576));
    }

    static DisplayGuardLifecycle.Result check(Supplier<String> windows,Processes processes) throws InterruptedException {
        long probeStart = System.nanoTime();
        JsonArray overlays = JsonParser.parseString(windows.get()).getAsJsonArray();
        long windowListEnd = System.nanoTime();
        var owners = new TreeSet<String>();
        for (var o : overlays) {
            JsonObject overlay=o.getAsJsonObject();
            if(!overlay.has("owner")||!overlay.get("owner").isJsonPrimitive()
                    ||!overlay.get("owner").getAsJsonPrimitive().isString()||overlay.get("owner").getAsString().isBlank())
                throw new IllegalStateException("Display window query returned an invalid owner");
            if(!number(overlay,"pid")||overlay.get("pid").getAsDouble()<1
                    ||overlay.get("pid").getAsDouble()>Integer.MAX_VALUE
                    ||Math.rint(overlay.get("pid").getAsDouble())!=overlay.get("pid").getAsDouble()
                    ||!number(overlay,"layer")||overlay.get("layer").getAsDouble()<Integer.MIN_VALUE
                    ||overlay.get("layer").getAsDouble()>Integer.MAX_VALUE
                    ||Math.rint(overlay.get("layer").getAsDouble())!=overlay.get("layer").getAsDouble()
                    ||!number(overlay,"alpha")||overlay.get("alpha").getAsDouble()<=0||overlay.get("alpha").getAsDouble()>1
                    ||!overlay.has("bounds")||!overlay.get("bounds").isJsonPrimitive()
                    ||!overlay.get("bounds").getAsJsonPrimitive().isString()||overlay.get("bounds").getAsString().isBlank())
                throw new IllegalStateException("Display window query returned invalid metadata");
            owners.add(overlay.get("owner").getAsString());
        }
        String warning = owners.isEmpty() ? null : "Overlapping windows may cause stutter: " + String.join(", ", owners);
        var agents = new JsonObject();
        double windowServer = -1;
        try {
            byte[] bytes=processes.read();
            if(bytes==null||bytes.length==0||bytes.length>1_048_576)throw new IOException("Display process query returned no bounded output");
            String text=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
            if(!text.endsWith("\n"))throw new IOException("Display process query ended inside a row");
            for(int start=0;start<text.length();) {
                int end=text.indexOf('\n',start);
                if(end-start>16_384)throw new IOException("Display process query row exceeded the length limit");
                String line=text.substring(start,end).trim();start=end+1;
                if(line.isEmpty())continue;
                int space=0;while(space<line.length()&&!Character.isWhitespace(line.charAt(space)))space++;
                if(space==0||space==line.length())throw new IOException("Display process query returned a malformed row");
                double cpu;
                try{cpu=Double.parseDouble(line.substring(0,space));}
                catch(NumberFormatException error){throw new IOException("Display process query returned an invalid CPU value",error);}
                if(!Double.isFinite(cpu)||cpu<0)throw new IOException("Display process query returned an invalid CPU value");
                String command=line.substring(space).trim();
                if(command.isEmpty())throw new IOException("Display process query returned an empty command");
                String name=command.substring(command.lastIndexOf('/')+1);
                if(name.equals("WindowServer"))windowServer=Math.max(windowServer,cpu);
                for(String agent:AGENTS)if(command.contains(agent)) {
                    double total=agents.has(agent)?agents.get(agent).getAsDouble()+cpu:cpu;
                    if(!Double.isFinite(total))throw new IOException("Display process query returned an invalid CPU total");
                    agents.addProperty(agent,total);
                }
            }
            if(windowServer<0)throw new IOException("Display process query did not identify WindowServer");
        } catch (IOException error) { throw new UncheckedIOException("Display process query is unavailable",error); }
        String key = owners + "|" + agents.keySet();
        long now = System.nanoTime();
        // Every probe, so held frames can be checked against probe times (window list query and ps).
        var probe = new JsonObject();
        probe.addProperty("start_ns", probeStart);
        probe.addProperty("window_list_us", (windowListEnd - probeStart) / 1000);
        probe.addProperty("total_us", (now - probeStart) / 1000);
        probe.addProperty("overlays", owners.size());
        JsonArray capturedOverlays = overlays;
        double capturedWindowServer = windowServer;
        return new DisplayGuardLifecycle.Result(warning, () -> {
            if(dev.anneal.BuildProfile.DEVELOPMENT)PlayRecorder.diagnostic("display_probe", probe);
            if (!key.equals(lastKey) || now - lastEventNanos > 300_000_000_000L) {
                lastKey = key;
                lastEventNanos = now;
                var event = new JsonObject();
                event.add("overlays", capturedOverlays);
                event.add("agents", agents);
                event.addProperty("windowserver_cpu", capturedWindowServer);
                if(dev.anneal.BuildProfile.DEVELOPMENT)PlayRecorder.diagnostic("display_path", event);
                if (!owners.isEmpty())
                    dev.anneal.client.AnnealClient.LOGGER.info(String.format(Locale.ROOT, "Anneal display guard: windows over the game: %s", owners));
            }
        });
    }

    private static boolean number(JsonObject object,String key) {
        return object.has(key)&&object.get(key).isJsonPrimitive()&&object.get(key).getAsJsonPrimitive().isNumber()
                &&Double.isFinite(object.get(key).getAsDouble());
    }
}
