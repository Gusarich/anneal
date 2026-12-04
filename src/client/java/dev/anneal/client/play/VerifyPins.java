package dev.anneal.client.play;

import com.google.gson.JsonObject;

/** Stable visual inputs for pixel checks and benchmark fixtures. */
public final class VerifyPins {
    private static volatile boolean fixedLightFlicker, fixedAtlasAnimation;
    private static long pinnedAtlasTicks, resetAtlasPhases, atlasResetPasses, atlasStatesReset;

    private VerifyPins() {}

    public interface AtlasPhaseControl { void anneal$resetAtlasPhase(); }

    public static void configure(boolean light, boolean atlas) {
        fixedLightFlicker = light;
        fixedAtlasAnimation = atlas;
        pinnedAtlasTicks = resetAtlasPhases = atlasResetPasses = atlasStatesReset = 0;
    }

    public static void clear() {
        fixedLightFlicker = false;
        fixedAtlasAnimation = false;
    }

    public static boolean fixedLightFlicker(){return fixedLightFlicker;}
    /** What /anneal verify pinned, and how to put it back. */
    public record Pin(boolean light,boolean atlas,boolean glint,Runnable restore){}
    /** Enchantment glint at one fixed time (wall-clock driven in vanilla, so it moves under /tick freeze); -1 = live. */
    private static volatile long fixedGlintMillis=-1L;
    public static long glintMillis(long live){long fixed=fixedGlintMillis;return fixed>=0L?fixed:live;}
    /** Pins light, atlas animation and glint until the returned restorer runs. Render thread. */
    public static Pin pin(net.minecraft.client.Minecraft mc){
        boolean light=fixedLightFlicker,atlas=fixedAtlasAnimation;
        long glint=fixedGlintMillis;
        fixedLightFlicker=true;fixedAtlasAnimation=true;
        fixedGlintMillis=net.minecraft.util.Util.getMillis();
        boolean atlasPinned=true;
        try{resetAtlases(mc);}catch(RuntimeException e){atlasPinned=false;}
        return new Pin(true,atlasPinned,true,()->{fixedLightFlicker=light;fixedAtlasAnimation=atlas;fixedGlintMillis=glint;});
    }
    public static boolean fixedAtlasAnimation(){return fixedAtlasAnimation;}
    public static void pinnedAtlasTick(boolean reset){pinnedAtlasTicks++;if(reset)resetAtlasPhases++;}
    public static void resetAtlasState(boolean changed){atlasStatesReset++;if(changed)resetAtlasPhases++;}
    public static void resetAtlases(net.minecraft.client.Minecraft mc){
        if(!fixedAtlasAnimation)return;
        mc.getAtlasManager().forEach((id,atlas)->{
            var access=(dev.anneal.client.mixin.VerifyAtlasAccessor)atlas;
            var states=access.anneal$animationStates();
            for(var state:states)((AtlasPhaseControl)state).anneal$resetAtlasPhase();
            if(!states.isEmpty())access.anneal$uploadAnimationFrames();
        });
        atlasResetPasses++;
        if(atlasStatesReset==0)throw new IllegalStateException("Fixed atlas phase requested but no animated states were reset");
    }
    public static void addDiagnostics(JsonObject out) {
        out.addProperty("fixed_light_flicker", fixedLightFlicker);
        out.addProperty("fixed_atlas_animation", fixedAtlasAnimation);
        out.addProperty("pinned_atlas_ticks", pinnedAtlasTicks);
        out.addProperty("reset_atlas_phases", resetAtlasPhases);
        out.addProperty("explicit_atlas_reset_passes", atlasResetPasses);
        out.addProperty("explicit_atlas_states_reset", atlasStatesReset);
    }
}
