package dev.anneal.client.metal;

import com.mojang.renderpearl.api.buffers.*;
import com.mojang.renderpearl.api.commands.*;
import com.mojang.renderpearl.api.textures.*;
import com.mojang.renderpearl.backend.api.*;
import org.lwjgl.system.*;
import org.joml.Vector4fc;
import java.nio.ByteBuffer;

final class MetalEncoder implements CommandEncoderBackend {
    private static final boolean ARENA_DIAGNOSTIC=dev.anneal.BuildProfile.DEVELOPMENT&&System.getenv("ANNEAL_ARENA_KNOCKOUT")!=null;
    final MetalTransient memory=new MetalTransient();
    final PendingClears<MetalTexture> clears=new PendingClears<>();
    /** Render passes and deferred clears (fold_clears, elide_empty_passes); pure Java over {@link NativeSink}. */
    final PassRecorder<MetalTexture> passes=new PassRecorder<>(clears,new FilteringSink<>(NativeSink.INSTANCE));
    public void submit(){passes.flushClears();MetalNative.call(MetalNative.SUBMIT);memory.retireSubmission();}
    public TransientMemory transientMemory(){return memory;}
    public RenderPassBackend createRenderPass(RenderPassDescriptor descriptor) {
        var area=descriptor.renderArea();
        int colors=descriptor.colorAttachments().size();
        // Deferred clears become this pass's load action where it covers the whole attachment; every other
        // deferred clear runs before this pass begins (PassRecorder.open).
        for(int i=0;i<colors;i++){
            var a=descriptor.colorAttachments().get(i);var slot=passes.color(i);
            if(a==null){slot.absent();continue;}
            var view=(MetalView)a.textureView();
            if(a.clearValue().isPresent()){var c=a.clearValue().get();slot.clear(view.texture,view.base,view.handle,view.getWidth(0),view.getHeight(0),c.x(),c.y(),c.z(),c.w());}
            else slot.load(view.texture,view.base,view.handle,view.getWidth(0),view.getHeight(0));
        }
        var depth=descriptor.depthAttachment();
        if(depth!=null){
            var view=(MetalView)depth.textureView();var slot=passes.depth();
            if(depth.clearValue().isPresent())slot.clear(view.texture,view.base,view.handle,view.getWidth(0),view.getHeight(0),depth.clearValue().getAsDouble());
            else slot.load(view.texture,view.base,view.handle,view.getWidth(0),view.getHeight(0));
        }
        boolean elide=MetalMetrics.elideEmptyPasses();
        passes.open(colors,depth!=null,area.x(),area.y(),area.width(),area.height(),elide);
        if(ARENA_DIAGNOSTIC){
            String label=descriptor.label().get();
            int kind="Sky".equals(label)?1:"Item in hand".equals(label)?2:label!=null&&label.startsWith("GUI ")?3:0;
            MetalNative.call(MetalNative.ARENA_DIAGNOSTIC_PASS,kind);
        }
        return new MetalPass(passes,area.x(),area.y(),area.width(),area.height());
    }
    static long bits(double x){return Double.doubleToRawLongBits(x);}
    public void submitRenderPass(){passes.close();}
    /** Executes every deferred clear, pairing color and depth clears of the same size into one pass. */
    void flushClears(){passes.flushClears();}
    private void clear(GpuTexture color,Vector4fc value,GpuTexture depth,double d,int mip) {
        passes.clear((MetalTexture)color,value==null?0:value.x(),value==null?0:value.y(),value==null?0:value.z(),value==null?0:value.w(),
            (MetalTexture)depth,d,mip,MetalMetrics.foldClears());
    }
    private static MetalView clearView(MetalTexture texture,int mip,boolean cached){
        return cached?texture.clearView(mip):new MetalView(texture,mip,1);
    }
    public void clearColorTexture(GpuTexture t,Vector4fc c){clear(t,c,null,0,0);}
    public void clearColorAndDepthTextures(GpuTexture c,Vector4fc v,GpuTexture d,double z){clear(c,v,d,z,0);}
    public void clearColorAndDepthTextures(GpuTexture c,Vector4fc v,GpuTexture d,double z,int x,int y,int w,int h,int mip) {
        if(x==0&&y==0&&w==c.getWidth(mip)&&h==c.getHeight(mip)){clear(c,v,d,z,mip);return;}
        passes.flushClears();
        boolean cached=MetalMetrics.cacheClearViews();
        var cv=clearView((MetalTexture)c,mip,cached);var dv=clearView((MetalTexture)d,mip,cached);
        try(var stack=MemoryStack.stackPush()){
            var p=stack.longs(cv.handle,dv.handle,x,y,w,h,bits(v.x()),bits(v.y()),bits(v.z()),bits(v.w()),bits(z));
            MetalNative.call(57,MemoryUtil.memAddress(p));
        }finally{if(!cached){cv.close();dv.close();}}
    }
    public void clearDepthTexture(GpuTexture d,double z){clear(null,null,d,z,0);}
    // Buffer-only transfers cannot observe texture contents, so they do not flush deferred clears. Texture
    // transfers flush every deferred clear.
    public void writeToBuffer(GpuBufferSlice dst,ByteBuffer data){if(dst.buffer() instanceof MetalBuffer buffer&&DirectUploads.write(buffer,dst.offset(),data))return;writePhysical(dst,data);}
    private void writePhysical(GpuBufferSlice dst,ByteBuffer data){
        var buffer=(MetalBuffer)dst.buffer();
        // A GPU blit into a buffer earlier commands read makes the next frame wait
        // for all of them. Small CPU-authoritative uniform buffers get a fresh backing.
        if(MetalMetrics.bufferRenaming()&&buffer.renamable()){if(buffer.isVertex())MetalMetrics.renamedVertexWrites++;buffer.renameWrite(dst.offset(),data);return;}
        buffer.gpuWritten=true;
        MetalNative.call(MetalNative.WRITE_BUFFER,buffer.handle,dst.offset(),MemoryUtil.memAddress(data),data.remaining(),0,0);
    }
    private static void markGpuWritten(GpuBuffer buffer){if(buffer instanceof MetalBuffer metal)metal.gpuWritten=true;}
    public void copyToBuffer(GpuBufferSlice src,GpuBufferSlice dst){copyPhysical(src,dst);}
    private void copyPhysical(GpuBufferSlice src,GpuBufferSlice dst){markGpuWritten(dst.buffer());MetalNative.call(MetalNative.COPY_BUFFER,((MetalBuffer)src.buffer()).handle,src.offset(),((MetalBuffer)dst.buffer()).handle,dst.offset(),src.length(),0);}
    public void writeToTexture(GpuTexture dst,ByteBuffer src,int mip,int layer,int x,int y,int w,int h) {
        textureUpload(dst,mip,layer,x,y,w,h,MemoryUtil.memAddress(src),w*dst.getFormat().blockSize(),0,0);
    }
    private void textureUpload(GpuTexture dst,int mip,int layer,int x,int y,int w,int h,long pointer,long row,long buffer,long offset) {
        passes.flushClears();
        try(var s=MemoryStack.stackPush()){var p=s.longs(((MetalTexture)dst).handle,pointer,mip,layer,x,y,w,h,row,buffer,offset);MetalNative.call(MetalNative.WRITE_TEXTURE,MemoryUtil.memAddress(p));}
    }
    public void copyBufferToTexture(GpuBufferSlice src,int sx,int sy,int sw,int sh,GpuTexture dst,int dx,int dy,int w,int h,int mip,int layer) {
        int bpp=dst.getFormat().blockSize();textureUpload(dst,mip,layer,dx,dy,w,h,0,(long)sw*bpp,((MetalBuffer)src.buffer()).handle,src.offset()+((long)sy*sw+sx)*bpp);
    }
    public void copyTextureToBuffer(GpuTexture src,GpuBuffer dst,long offset,Runnable callback,int mip){copyTextureToBuffer(src,dst,offset,callback,mip,0,0,src.getWidth(mip),src.getHeight(mip));}
    public void copyTextureToBuffer(GpuTexture src,GpuBuffer dst,long offset,Runnable callback,int mip,int x,int y,int w,int h) {
        passes.flushClears();
        markGpuWritten(dst);
        try(var s=MemoryStack.stackPush()){var p=s.longs(((MetalTexture)src).handle,((MetalBuffer)dst).handle,offset,mip,x,y,w,h,src.getFormat().blockSize());MetalNative.call(MetalNative.READ_TEXTURE,MemoryUtil.memAddress(p));}
        // Native readback waits for completion. The callback sees completed bytes.
        callback.run();
    }
    public void copyTextureToTexture(GpuTexture src,GpuTexture dst,int mip,int dx,int dy,int sx,int sy,int w,int h) {
        passes.flushClears();
        try(var s=MemoryStack.stackPush()){var p=s.longs(((MetalTexture)src).handle,((MetalTexture)dst).handle,mip,dx,dy,sx,sy,w,h);MetalNative.call(MetalNative.COPY_TEXTURE,MemoryUtil.memAddress(p));}
    }
    /** With elide_empty_passes a fence leaves deferred clears pending (see PassRecorder.beforeFence). */
    public GpuFence createFence(){passes.beforeFence(MetalMetrics.elideEmptyPasses());return new MetalFence(MetalNative.call(MetalNative.FENCE));}
    public void writeTimestamp(GpuQueryPool pool,int index){}

    /** The native side of {@link PassRecorder}: the same calls, with the same arguments, the encoder made before it. */
    private static final class NativeSink implements PassRecorder.Sink<MetalTexture> {
        static final NativeSink INSTANCE=new NativeSink();
        public void begin(long[] block,int length){
            try(var stack=MemoryStack.stackPush()){
                var p=stack.mallocLong(length);
                for(int i=0;i<length;i++)p.put(i,block[i]);
                MetalNative.call(MetalNative.BEGIN_PASS,MemoryUtil.memAddress(p));
            }
        }
        public void end(){MetalNative.call(MetalNative.END_PASS);}
        public void state(int op,long a,long b,long c,long d,long e){MetalNative.call(op,a,b,c,d,e,0);}
        public void pushConstants(ByteBuffer data){MetalNative.call(MetalNative.PUSH_CONSTANTS,MemoryUtil.memAddress(data),data.remaining());}
        /** One clear in a pass of its own, with the begin block the descriptor-built "Anneal clear" pass had (PassRecorder.clearBlock). */
        public void clearPass(MetalTexture color,float red,float green,float blue,float alpha,MetalTexture depth,double z,int mip){
            boolean cached=MetalMetrics.cacheClearViews();
            MetalView cv=color==null?null:clearView(color,mip,cached),dv=depth==null?null:clearView(depth,mip,cached);
            try{
                var area=cv!=null?cv:dv;
                var block=PassRecorder.clearBlock(cv==null?0:cv.handle,red,green,blue,alpha,dv==null?0:dv.handle,z,area.getWidth(0),area.getHeight(0));
                begin(block,block.length);
                end();
            }finally{if(!cached){if(cv!=null)cv.close();if(dv!=null)dv.close();}}
        }
        public boolean closed(MetalTexture texture){return texture.isClosed();}
        public int width(MetalTexture texture,int mip){return texture.getWidth(mip);}
        public int height(MetalTexture texture,int mip){return texture.getHeight(mip);}
        public boolean deferrable(MetalTexture texture){return texture.layers==1&&(texture.usage&16)==0;}
    }
}

final class MetalFence implements GpuFence {
    private long handle;
    MetalFence(long handle){this.handle=handle;}
    public boolean awaitCompletion(long timeout){return handle==0||MetalNative.call(MetalNative.FENCE_WAIT,handle,timeout)!=0;}
    public void close(){if(handle!=0){MetalNative.call(MetalNative.RELEASE,handle);handle=0;}}
}
