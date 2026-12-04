package dev.anneal.client.bench;

import com.google.gson.JsonObject;
import net.minecraft.client.renderer.state.level.CameraRenderState;

/** Deterministic, request-only camera stress input, shared by all tested backends. */
public final class CameraScenario {
    private static float bob=Float.NaN,phase;

    private static boolean fixedCamera;
    private static double fixedX,fixedY,fixedZ;
    private static float fixedYaw,fixedPitch;
    private static double number(JsonObject j,String key,double fallback){return j.has(key)?j.get(key).getAsDouble():fallback;}
    public static void beforeFrame(){
        if(!fixedCamera)return;
        var mc=net.minecraft.client.Minecraft.getInstance();
        if(mc.player==null||mc.level==null)return;
        // Scripted captures own their pose. Clear interpolation history so input
        // received between client ticks cannot tilt a nominally stationary view.
        mc.player.snapTo(fixedX,fixedY,fixedZ,fixedYaw,fixedPitch);
        mc.player.setDeltaMovement(net.minecraft.world.phys.Vec3.ZERO);
        if(mc.mouseHandler.isMouseGrabbed())mc.mouseHandler.releaseMouse();
    }
    static void configure(JsonObject settings){

        fixedCamera=settings.has("fixed_camera")&&settings.get("fixed_camera").getAsBoolean();
        if(fixedCamera&&(settings.has("camera_route")||settings.has("yaw_rate_degrees_per_second")))
            throw new IllegalArgumentException("Fixed camera cannot be combined with a moving route");
        if(fixedCamera&&settings.has("gamemode")&&!settings.get("gamemode").getAsString().equals("spectator"))
            throw new IllegalArgumentException("Fixed camera currently supports spectator captures only");
        fixedX=number(settings,"x",4.5);fixedY=number(settings,"y",118);fixedZ=number(settings,"z",5.5);
        fixedYaw=(float)number(settings,"yaw",0);fixedPitch=(float)number(settings,"pitch",15);

        bob=settings.has("test_bob_amplitude")?settings.get("test_bob_amplitude").getAsFloat():Float.NaN;
        phase=settings.has("test_bob_phase")?settings.get("test_bob_phase").getAsFloat():0;
    }
    static void clear(){bob=Float.NaN;fixedCamera=false;}
    public static void apply(CameraRenderState state){
        if(Float.isFinite(bob)){
            state.entityRenderState.isPlayer=true;
            state.entityRenderState.bob=bob;
            state.entityRenderState.backwardsInterpolatedWalkDistance=phase;
        }
    }
}
