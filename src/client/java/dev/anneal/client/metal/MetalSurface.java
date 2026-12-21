package dev.anneal.client.metal;

import com.mojang.renderpearl.api.device.GpuSurface;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.api.*;
import org.lwjgl.sdl.SDLMetal;
import java.util.*;

final class MetalSurface implements GpuSurfaceBackend {
    final long view;
    MetalSurface(long window){view=SDLMetal.SDL_Metal_CreateView(window);if(view==0)throw new IllegalStateException("SDL Metal view failed");MetalNative.call(MetalNative.SURFACE,SDLMetal.SDL_Metal_GetLayer(view),view);}
    /** Vanilla's VSync option picks the mode: FIFO (on) or IMMEDIATE (off). */
    public void configure(GpuSurface.Configuration config){
        boolean requested=config.presentMode()==GpuSurface.PresentMode.FIFO;
        boolean off=MetalNative.call(MetalNative.CONFIGURE,config.width(),config.height(),requested?1:0,0,0,0)==1;
        VsyncPolicy.configured(requested,off);
    }
    public boolean isDXGI(){return false;}
    public boolean isSuboptimal(){return false;}
    public void acquireNextTexture(){MetalNative.call(MetalNative.ACQUIRE);}
    public void blitFromTexture(CommandEncoderBackend encoder,GpuTextureView view){
        if(encoder instanceof MetalEncoder metal)metal.flushClears();
        MetalNative.call(MetalNative.BLIT_SURFACE,((MetalView)view).handle);
    }
    public void present(){MetalNative.call(MetalNative.PRESENT);}
    public Collection<GpuSurface.PresentMode> supportedPresentModes(){return List.of(GpuSurface.PresentMode.FIFO,GpuSurface.PresentMode.IMMEDIATE);}
    public void close(){MetalNative.call(MetalNative.WAIT);SDLMetal.SDL_Metal_DestroyView(view);}
}
