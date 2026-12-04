package dev.anneal.client.bench;

import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;

/** Wall-clock route applied once per client tick; render interpolation stays enabled. */
final class CameraRoute {
    private static double n(JsonObject node,String key){return node.get(key).getAsDouble();}
    static void apply(Minecraft mc,JsonObject settings,double elapsed){
        if(settings.has("yaw_rate_degrees_per_second")){
            double base=settings.has("yaw")?n(settings,"yaw"):0;
            mc.player.setYRot((float)(base+n(settings,"yaw_rate_degrees_per_second")*elapsed));
        }
        if(!settings.has("camera_route"))return;
        var route=settings.getAsJsonArray("camera_route");
        if(route.size()<2)throw new IllegalArgumentException("A camera route requires at least two points");
        double period=n(route.get(route.size()-1).getAsJsonObject(),"seconds");
        if(period<=0)throw new IllegalArgumentException("Camera route period must be positive");
        double phase=elapsed%period;
        for(int i=0;i<route.size()-1;i++){
            var a=route.get(i).getAsJsonObject();var b=route.get(i+1).getAsJsonObject();
            double begin=n(a,"seconds"),end=n(b,"seconds");
            if(end<=begin)throw new IllegalArgumentException("Camera route points must increase in time");
            if(phase<begin||phase>end)continue;
            double t=(phase-begin)/(end-begin);
            mc.player.setPos(mix(a,b,"x",t),mix(a,b,"y",t),mix(a,b,"z",t));
            double cycleYaw=n(route.get(route.size()-1).getAsJsonObject(),"yaw")-n(route.get(0).getAsJsonObject(),"yaw");
            mc.player.setYRot((float)(mix(a,b,"yaw",t)+Math.floor(elapsed/period)*cycleYaw));mc.player.setXRot((float)mix(a,b,"pitch",t));
            return;
        }
    }
    private static double mix(JsonObject a,JsonObject b,String key,double t){return n(a,key)+(n(b,key)-n(a,key))*t;}
}
