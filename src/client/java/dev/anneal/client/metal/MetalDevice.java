package dev.anneal.client.metal;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.*;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.device.*;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.textures.*;
import com.mojang.renderpearl.backend.api.*;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.function.*;

final class MetalDevice implements GpuDeviceBackend {
    MetalDevice(){MetalMetrics.available=true;MetalMetrics.activeEncoder=encoder;}
    final MetalEncoder encoder=new MetalEncoder();
    final DeviceInfo info=new DeviceInfo(MetalNative.deviceName(),"Apple",driverInfo(),true,"Metal",1,
        new DeviceLimits(16,256,16384,1L<<34,65535,65535,1<<28),
        new DeviceFeatures(false,true,false,false,true,true,true,true,true),Set.of("MSL 3.1","Native Metal"),
        new HintsAndWorkarounds(false,false,true,false),DeviceType.INTEGRATED);
    /**
     * The F3 screen shows the backend name and this text's first line: "Metal 4 (Anneal 0.1.0)", like vanilla's "OpenGL 4.1
     * ..." and "Vulkan 1.4 ...". The number is the Metal version macOS offers every Apple silicon Mac: 4 from macOS 26, 3
     * before. Crash reports show it as the graphics driver.
     */
    static String driverInfo(){
        return (dev.anneal.client.support.Platform.info().osMajor()>=26?"4":"3")+" (Anneal "+dev.anneal.client.support.AnnealVersion.display()+")";
    }
    public GpuSurfaceBackend createSurface(long window,BooleanSupplier iconified,boolean useDxgi){
        if(useDxgi)throw new IllegalArgumentException("DXGI surface is not supported on Metal");
        return new MetalSurface(window);
    }
    public CommandEncoderBackend createCommandEncoder(){return encoder;}
    public GpuSampler createSampler(AddressMode u,AddressMode v,FilterMode min,FilterMode mag,int anisotropy,OptionalDouble lod){return new MetalSampler(u,v,min,mag,anisotropy,lod);}
    public GpuTexture createTexture(String label,int usage,GpuFormat f,int w,int h,int d,int m){return new MetalTexture(label,usage,f,w,h,d,m);}
    public GpuTextureView createTextureView(GpuTexture t,int base,int count){return new MetalView((MetalTexture)t,base,count);}
    public GpuBuffer createBuffer(Supplier<String> label,int usage,long size){return new MetalBuffer(size,usage);}
    public GpuBuffer createBuffer(Supplier<String> label,int usage,ByteBuffer data){
        var b=new MetalBuffer(data.remaining(),usage);
        try{
            b.initialize(data);
            return b;
        }catch(Throwable error){b.close();throw error;}
    }
    public List<String> getLastDebugMessages(){return List.of();}public boolean isDebuggingEnabled(){return false;}
    public BackendRenderPipeline.Pending compilePipeline(CompiledRenderPipeline.CreateInfo info){var pipeline=new MetalPipeline(info);return ()->pipeline;}
    public void close(){if(dev.anneal.BuildProfile.DEVELOPMENT){NoopVignette.report();StagedDirectUploads.report();}encoder.submit();encoder.memory.close();MetalNative.call(MetalNative.SHUTDOWN);MetalMetrics.available=false;}
    public GpuQueryPool createTimestampQueryPool(int size){return new UnavailableQueries(size);}
    public long getTimestampCalibrationOffset(){return 0;}public DeviceInfo getDeviceInfo(){return info;}
    /** Explicitly unavailable until GPU counter sampling is implemented; never fabricates CPU timestamps. */
    private record UnavailableQueries(int size) implements GpuQueryPool {
        public OptionalLong getValue(int index){return OptionalLong.empty();}
        public OptionalLong[] getValues(int index,int count){var result=new OptionalLong[count];Arrays.fill(result,OptionalLong.empty());return result;}
        public void close(){}
    }
}
