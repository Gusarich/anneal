package dev.anneal.client.metal;

import com.google.gson.JsonObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import dev.anneal.client.support.Notices;

/** Session state for the native terrain engine; ordinary terrain remains available. */
public final class TerrainEngine {
    private static final boolean REQUESTED=ExperimentalBundle.ENABLED
        ||(dev.anneal.BuildProfile.DEVELOPMENT&&System.getenv("ANNEAL_TERRAIN_SCENE_RENDER")!=null);
    private static volatile boolean active=REQUESTED;
    private static Path failureFile;
    private static net.minecraft.client.renderer.LevelRenderer fallbackRenderer;
    private static final org.joml.Matrix4f fallbackView=new org.joml.Matrix4f();
    private static boolean fallbackOrdered;
    /** Capture only the frame pose. Original geometry stays in vanilla's arena. */
    public static void prepareFallback(net.minecraft.client.renderer.LevelRenderer renderer,org.joml.Matrix4fc view,boolean ordered){
        fallbackRenderer=renderer;fallbackView.set(view);fallbackOrdered=ordered;
    }
    public static void clearFallback(){fallbackRenderer=null;}
    public static net.minecraft.client.renderer.chunk.ChunkSectionsToRender recover(TerrainEncodingException failure){
        fail(failure);
        var renderer=fallbackRenderer;
        if(renderer==null)throw new IllegalStateException("Terrain fallback frame is unavailable",failure);
        return renderer.prepareChunkRendersIndirect(fallbackView,fallbackOrdered);
    }
    private TerrainEngine(){}
    public static boolean requested(){return REQUESTED;}
    public static boolean active(){return active;}

    /** A deliberate retry changes the next launch only. This session keeps its working fallback. */
    public static boolean hasRememberedFailure() {
        return failureFile != null && Files.exists(failureFile, java.nio.file.LinkOption.NOFOLLOW_LINKS);
    }

    public static void retryAfterRestart() throws java.io.IOException {
        if (failureFile == null) throw new java.io.IOException("The terrain engine has not been initialized.");
        if (Files.exists(failureFile, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                && !Files.isRegularFile(failureFile, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            throw new java.io.IOException("The terrain failure record is not a regular file.");
        Files.deleteIfExists(failureFile);
    }

    /** Runs before the first world, while all vanilla mesh uploads remain available. */
    public static void configure(Path game){
        if(!REQUESTED)return;
        failureFile=game.resolve("anneal").resolve("terrain-disabled.json");
        try{
            if(MetalNative.call(MetalNative.SCENE_CONTROL,2)!=1){
                incompatible("This GPU does not support the terrain engine's indirect mesh draws.");
                return;
            }
            if(Files.exists(failureFile)){
                active=false;
                MetalNative.call(MetalNative.SCENE_CONTROL,0);
                Notices.warn("terrain-engine", "Terrain engine is off",
                    "Anneal remembered a terrain failure from an earlier launch. Minecraft's terrain renderer is active. You can send a report from Anneal settings.");
                return;
            }
            if(MetalNative.call(MetalNative.SCENE_CONTROL,1)!=1)
                throw new IllegalStateException("Native terrain initialization did not finish");
        }catch(RuntimeException|java.io.IOError failure){fail(failure);}
    }

    public static void incompatible(String reason){
        if(!active)return;
        active=false;
        MetalNative.call(MetalNative.SCENE_CONTROL,0);
        Notices.warn("terrain-compatibility","Terrain engine is off for compatibility",
            reason+" Minecraft's terrain renderer is active for this session.");
    }

    /** Disable before preparing vanilla draws, or after native code restores a usable pass. */
    public static void fail(Throwable failure){
        if(!active)return;
        active=false;
        String reason=failure.getMessage()==null?failure.toString():failure.getMessage();
        try{MetalNative.call(MetalNative.SCENE_CONTROL,0);}
        catch(RuntimeException cleanup){failure.addSuppressed(cleanup);}
        dev.anneal.client.AnnealClient.LOGGER.error("Anneal terrain was disabled",failure);
        Notices.error("terrain-engine", "Terrain engine stopped",
            "Minecraft's terrain renderer is active for this session. Anneal will remember this on the next launch. You can send a report from Anneal settings.");
        try{
            var record=new JsonObject();record.addProperty("time",Instant.now().toString());
            record.addProperty("reason",reason);
            if(failureFile!=null){
                Files.createDirectories(failureFile.getParent());
                Files.writeString(failureFile,record.toString());
            }
        }catch(java.io.IOException write){
            Notices.warn("terrain-state","Could not save the terrain failure",
                "The terrain engine is off for this session, but Anneal could not save that choice for the next launch.");
        }
    }
}
