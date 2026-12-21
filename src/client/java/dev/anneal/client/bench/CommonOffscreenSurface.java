package dev.anneal.client.bench;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.*;
import com.mojang.renderpearl.api.device.*;
import com.mojang.renderpearl.api.textures.*;
import java.nio.file.*;
import java.util.*;

/** Identical final-frame sink for OpenGL, Vulkan and Metal throughput tests.
 * Configures the real surface with FIFO once, but never acquires/swaps/presents
 * its images. Full game frames are copied into three completion-owned textures.
 * This measures rendering, excluding the operating system's presentation path. */
public final class CommonOffscreenSurface implements GpuSurface {
    private static CommonOffscreenSurface active;
    private final GpuDevice device;
    private final GpuSurface real;
    private final GpuTexture[] targets=new GpuTexture[3];
    private final GpuFence[] fences=new GpuFence[3];
    private Configuration configuration;
    private GpuFormat format;
    private int slot;
    private boolean acquired,blitted,closed;
    private long submitted,completed,waitNanos,errors;

    public CommonOffscreenSurface(GpuDevice device,GpuSurface real){this.device=device;this.real=real;}
    public static GpuSurface wrap(GpuDevice device,GpuSurface real,Path game) {
        try {
            if(!Files.deleteIfExists(game.resolve("anneal-common-offscreen-once.txt")))return real;
            if(active!=null)throw new IllegalStateException("one offscreen surface per process");
            active=new CommonOffscreenSurface(device,real);return active;
        }catch(java.io.IOException error){throw new IllegalStateException("offscreen one-shot marker",error);}
    }
    public static boolean enabled(){return active!=null&&!active.closed;}
    public static void drainAll(){if(active!=null&&!active.closed)active.drain();}
    public static Map<String,Object> diagnostics(){return active==null?Map.of("enabled",false):active.snapshot();}
    public Map<String,Object> snapshot(){
        var data=new LinkedHashMap<String,Object>();data.put("enabled",!closed);data.put("sink","renderpearl-copy-ring-v1");
        data.put("target_count",(int)Arrays.stream(targets).filter(Objects::nonNull).count());
        data.put("submitted_frames",submitted);data.put("completed_frames",completed);data.put("gpu_errors",errors);
        data.put("inflight_frames",Arrays.stream(fences).filter(Objects::nonNull).count());data.put("fence_wait_ns",waitNanos);
        data.put("width",configuration==null?0:configuration.width());data.put("height",configuration==null?0:configuration.height());
        data.put("format",format==null?null:format.name());data.put("display_presentations",0);
        data.put("scope","Full rendering and final same-format texture copy; no surface acquire, swap or presentation; three target slots.");return data;
    }
    @Override public void configure(Configuration next)throws SurfaceException {
        if(acquired||closed)throw new IllegalStateException("offscreen configure lifecycle");
        if(next.presentMode()!=PresentMode.FIFO)throw new IllegalStateException("Keep the real display synchronized");
        releaseTargets();real.configure(next);configuration=next;
    }
    @Override public Optional<Configuration> currentConfiguration(){return Optional.ofNullable(configuration);}
    @Override public Collection<PresentMode> supportedPresentModes(){return List.of(PresentMode.FIFO);}
    @Override public boolean isDXGI(){return real.isDXGI();}
    @Override public boolean isSuboptimal(){return false;}
    @Override public boolean isAcquired(){return acquired;}
    @Override public void acquireNextTexture() {
        if(acquired||closed||configuration==null)throw new IllegalStateException("offscreen acquire lifecycle");
        finish(slot);acquired=true;blitted=false;
    }
    @Override public void blitFromTexture(CommandEncoder encoder,GpuTextureView source) {
        if(!acquired||blitted||closed)throw new IllegalStateException("offscreen final copy lifecycle");
        if(source.baseMipLevel()!=0||source.getWidth(0)!=configuration.width()||source.getHeight(0)!=configuration.height()
                ||source.texture().getDepthOrLayers()!=1)throw new IllegalArgumentException("offscreen framebuffer shape");
        GpuFormat nextFormat=source.texture().getFormat();
        if(!nextFormat.hasColorAspect())throw new IllegalArgumentException("offscreen color source required");
        if(format!=nextFormat){releaseTargets();format=nextFormat;}
        if(targets[0]==null)for(int i=0;i<3;i++)targets[i]=device.createTexture("Anneal common offscreen final frame",
                GpuTexture.USAGE_COPY_DST|GpuTexture.USAGE_COPY_SRC,format,configuration.width(),configuration.height(),1,1);
        encoder.copyTextureToTexture(source.texture(),targets[slot],0,0,0,0,0,configuration.width(),configuration.height());
        // Capture the current submission before Minecraft submits it. In Vulkan
        // and GL a fence created after submit belongs to the *next* submission.
        fences[slot]=encoder.createFence();blitted=true;
    }
    @Override public void present() {
        if(!acquired||!blitted||closed)throw new IllegalStateException("offscreen submit lifecycle");
        submitted++;acquired=false;blitted=false;slot=(slot+1)%3;
    }
    private void finish(int index) {
        if(fences[index]==null)return;
        long start=System.nanoTime();
        try {
            if(!fences[index].awaitCompletion(5_000_000_000L)){errors++;throw new IllegalStateException("offscreen GPU completion timeout");}
            fences[index].close();fences[index]=null;completed++;
        }catch(RuntimeException error){if(errors==0)errors++;throw error;}
        finally{waitNanos+=System.nanoTime()-start;}
    }
    public void drain(){for(int i=0;i<3;i++)finish(i);}
    private void releaseTargets(){drain();for(int i=0;i<3;i++)if(targets[i]!=null){targets[i].close();targets[i]=null;}format=null;}
    @Override public void close(){if(closed)return;if(acquired)throw new IllegalStateException("cannot close acquired offscreen surface");releaseTargets();real.close();closed=true;}
}
