package dev.anneal.client.metal;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.*;
import com.mojang.renderpearl.api.textures.*;
import java.nio.ByteBuffer;
import java.util.OptionalDouble;
import org.lwjgl.system.MemoryUtil;

final class MetalBuffer extends com.mojang.renderpearl.backend.common.BaseGpuBuffer {
    long handle;
    /** Set once any GPU operation writes this buffer; its CPU-visible bytes are then no longer authoritative. */
    boolean gpuWritten;
    private static final int UNIFORM_USAGE=128;
    private static final int VERTEX_USAGE=32;
    /** Copy source, index, uniform texel and indirect buffers are never renamed. */
    private static final int NEVER_RENAMABLE=16|64|256|512;
    private static final long MAX_RENAMED_BYTES=64*1024;
    /**
     * Small uniform buffers written only by the CPU may receive a fresh native backing
     * per write. Commands already encoded keep the old backing, so the write needs no
     * GPU blit and therefore no wait for earlier readers.
     */
    boolean renamable(){return handle!=0&&renamable(usage(),size(),gpuWritten,MetalMetrics.vertexRenaming());}
    /** As with vertex_renaming off. */
    static boolean renamable(int usage,long size,boolean gpuWritten){return renamable(usage,size,gpuWritten,false);}
    /**
     * Uniform buffers (buffer_renaming), and with vertex_renaming small CPU-written vertex buffers too (weather and
     * world-border meshes, rebuilt every rain frame: their blit serialized frames on the GPU).
     */
    static boolean renamable(int usage,long size,boolean gpuWritten,boolean vertexRenaming){
        if(gpuWritten||size>MAX_RENAMED_BYTES||(usage&NEVER_RENAMABLE)!=0)return false;
        if((usage&VERTEX_USAGE)!=0)return vertexRenaming;
        return (usage&UNIFORM_USAGE)!=0;
    }
    boolean isVertex(){return (usage()&VERTEX_USAGE)!=0;}
    void renameWrite(long offset,ByteBuffer data){
        long next=MetalNative.call(MetalNative.RENAME_WRITE,handle,offset,MemoryUtil.memAddress(data),data.remaining(),0,0);
        if(next==0)throw new IllegalStateException("Metal buffer rename failed");
        handle=next;
    }
    /** Fills a newly created buffer that no command can reference yet; no GPU copy is needed. */
    void initialize(ByteBuffer data){
        MemoryUtil.memCopy(MemoryUtil.memAddress(data),MetalNative.call(MetalNative.BUFFER_ADDRESS,handle),data.remaining());
    }
    MetalBuffer(long size,int usage) {
        super(usage,size);handle=MetalNative.call(MetalNative.BUFFER,Math.max(1,size),usage);
        if(handle==0)throw new IllegalStateException("Metal buffer allocation failed for "+size+" bytes");
    }
    public boolean isClosed(){return handle==0;}
    public void checkCanBeUsed(){if(isClosed())throw new IllegalStateException("Metal buffer is closed");}
    public GpuBufferSlice.MappedView map(long offset,long length,boolean read,boolean write) {
        if(read)MetalNative.call(MetalNative.WAIT);
        var slice=slice(offset,length);
        return new GpuBufferSlice.MappedView(slice,MemoryUtil.memByteBuffer(MetalNative.call(MetalNative.BUFFER_ADDRESS,handle)+offset,Math.toIntExact(length)),()->{});
    }
    public void close(){if(handle!=0){MetalNative.call(MetalNative.RELEASE,handle);handle=0;}}
}

final class MetalTexture implements GpuTexture {
    long handle; final int width,height,layers,mips,usage; final GpuFormat format;final String label;
    MetalTexture(String label,int usage,GpuFormat format,int width,int height,int layers,int mips) {
        this.label=label==null?"Anneal texture":label;this.usage=usage;this.format=format;this.width=width;this.height=height;this.layers=layers;this.mips=mips;
        handle=MetalNative.call(MetalNative.TEXTURE,format.ordinal(),width,height,layers,mips,usage);
    }
    public int getWidth(int mip){return Math.max(1,width>>mip);} public int getHeight(int mip){return Math.max(1,height>>mip);}
    public int getDepthOrLayers(){return layers;}public int getMipLevels(){return mips;}public GpuFormat getFormat(){return format;}
    public int usage(){return usage;}public String getLabel(){return label;}public boolean isClosed(){return handle==0;}
    /**
     * Single-level view of {@code mip} kept for clears. Reuse avoids texture-view creation and
     * retirement in the render loop.
     */
    MetalView clearView(int mip){
        if(clearViews==null)clearViews=new MetalView[mips];
        MetalView view=clearViews[mip];
        if(view==null||view.isClosed())clearViews[mip]=view=new MetalView(this,mip,1);
        return view;
    }
    private MetalView[] clearViews;
    public void close(){
        if(clearViews!=null){for(MetalView view:clearViews)if(view!=null)view.close();clearViews=null;}
        if(handle!=0){MetalNative.call(MetalNative.RELEASE,handle);handle=0;}
    }
}

final class MetalView implements GpuTextureView {
    long handle; final MetalTexture texture; final int base,count;
    MetalView(MetalTexture texture,int base,int count){
        this.texture=texture;this.base=base;this.count=count;
        handle=MetalNative.call(MetalNative.VIEW,texture.handle,base,count,0,0,0);
        if(handle==0)throw new IllegalStateException("Metal texture view creation failed");
    }
    public GpuTexture texture(){return texture;}public int baseMipLevel(){return base;}public int mipLevels(){return count;}
    public int getWidth(int mip){return texture.getWidth(base+mip);}public int getHeight(int mip){return texture.getHeight(base+mip);}
    public boolean isClosed(){return handle==0;}
    public void close(){
        if(handle==0)return;
        MetalNative.call(MetalNative.RELEASE,handle);
        handle=0;
    }
}

final class MetalSampler implements GpuSampler {
    long handle;final AddressMode u,v;final FilterMode min,mag;final int anisotropy;final OptionalDouble lod;
    MetalSampler(AddressMode u,AddressMode v,FilterMode min,FilterMode mag,int aniso,OptionalDouble lod) {
        this.u=u;this.v=v;this.min=min;this.mag=mag;this.anisotropy=aniso;this.lod=lod;
        handle=MetalNative.call(MetalNative.SAMPLER,u.ordinal(),v.ordinal(),min.ordinal(),mag.ordinal(),aniso,Double.doubleToRawLongBits(lod.orElse(1000)));
    }
    public AddressMode getAddressModeU(){return u;}public AddressMode getAddressModeV(){return v;}
    public FilterMode getMinFilter(){return min;}public FilterMode getMagFilter(){return mag;}
    public int getMaxAnisotropy(){return anisotropy;}public OptionalDouble getMaxLod(){return lod;}
    public boolean isClosed(){return handle==0;}public void close(){if(handle!=0){MetalNative.call(MetalNative.RELEASE,handle);handle=0;}}
}
