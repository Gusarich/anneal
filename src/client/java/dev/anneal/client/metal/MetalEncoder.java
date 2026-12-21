package dev.anneal.client.metal;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.*;
import com.mojang.renderpearl.api.commands.*;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.textures.*;
import com.mojang.renderpearl.backend.api.*;
import org.lwjgl.system.*;
import org.joml.Vector4fc;
import java.nio.ByteBuffer;
import java.util.Arrays;

final class MetalEncoder implements CommandEncoderBackend {
    private static final boolean ARENA_DIAGNOSTIC=dev.anneal.BuildProfile.DEVELOPMENT&&System.getenv("ANNEAL_ARENA_KNOCKOUT")!=null;
    final MetalTransient memory=new MetalTransient();
    final PendingClears<MetalTexture> clears=new PendingClears<>();
    /** Render passes and deferred clears (fold_clears, elide_empty_passes); pure Java over {@link NativeSink}. */
    final PassRecorder<MetalTexture> passes=new PassRecorder<>(clears,new FilteringSink<>(NativeSink.INSTANCE));

    record SubpassSchedule(RenderPassDescriptor descriptor,int[] firstTouch,int[] lastTouch) {}

    public void submit(){passes.flushClears();MetalNative.call(MetalNative.SUBMIT);memory.retireSubmission();}
    public TransientMemory transientMemory(){return memory;}

    public RenderPassBackend createRenderPass(RenderPassDescriptor descriptor) {
        var layout=descriptor.layout();
        var attachments=descriptor.attachments();
        int attCount=attachments.size();
        int subpassCount=layout.subpasses().size();
        int[] firstTouch=new int[attCount];
        int[] lastTouch=new int[attCount];
        int[] firstAttach=new int[attCount];
        Arrays.fill(firstTouch,-1);
        Arrays.fill(lastTouch,-1);
        Arrays.fill(firstAttach,-1);
        for(int s=0;s<subpassCount;s++){
            var sp=layout.subpass(s);
            for(int i=0;i<sp.inputAttachments().size();i++){
                int idx=sp.inputAttachments().getByte(i);
                if(idx==RenderPassLayout.ATTACHMENT_UNUSED)continue;
                if(firstTouch[idx]==-1)firstTouch[idx]=s;
                lastTouch[idx]=s;
            }
            for(int i=0;i<sp.colorAttachments().size();i++){
                int idx=sp.colorAttachments().getByte(i);
                if(idx==RenderPassLayout.ATTACHMENT_UNUSED)continue;
                if(firstTouch[idx]==-1)firstTouch[idx]=s;
                if(firstAttach[idx]==-1)firstAttach[idx]=s;
                lastTouch[idx]=s;
            }
            int ds=sp.depthStencilAttachment();
            if(ds!=RenderPassLayout.ATTACHMENT_UNUSED){
                if(firstTouch[ds]==-1)firstTouch[ds]=s;
                if(firstAttach[ds]==-1)firstAttach[ds]=s;
                lastTouch[ds]=s;
            }
        }
        var area=descriptor.renderArea();
        // If an attachment requests Clear and is read as an input attachment before its first color/depth-stencil
        // attachment (or is only ever read as an input attachment), execute its scoped clear upfront.
        for(int a=0;a<attCount;a++){
            var att=attachments.get(a);
            if(needsUpfrontClear(att.clearValue()!=null,firstTouch[a],firstAttach[a])){
                var view=(MetalView)att.textureView();
                var fmt=view.texture.format;
                var cv=att.clearValue();
                if(fmt.hasColorAspect()){
                    var c=cv.color();
                    passes.color(0).clear(view.texture,view.base,view.handle,view.getWidth(0),view.getHeight(0),c.x(),c.y(),c.z(),c.w());
                    passes.color(0).setStore(true);
                    passes.open(1,false,area.x(),area.y(),area.width(),area.height(),false,true);
                    passes.close();
                }else if(fmt.hasDepthAspect()||fmt.hasStencilAspect()){
                    var slot=passes.depth();
                    if(fmt.hasDepthAspect())slot.clear(view.texture,view.base,view.handle,view.getWidth(0),view.getHeight(0),cv.depth());
                    else slot.load(view.texture,view.base,view.handle,view.getWidth(0),view.getHeight(0));
                    slot.setStore(true);
                    slot.setDepthStencil(fmt.hasDepthAspect(),fmt.hasStencilAspect(),
                        fmt.hasStencilAspect()?PassRecorder.LOAD_CLEAR:PassRecorder.LOAD_LOAD,true,cv.stencil()&0xFF);
                    passes.open(0,true,area.x(),area.y(),area.width(),area.height(),false,true);
                    passes.close();
                }
            }
        }
        var schedule=new SubpassSchedule(descriptor,firstTouch,lastTouch);
        openSubpass(schedule,0);
        if(ARENA_DIAGNOSTIC){
            String label=descriptor.label().get();
            int kind="Sky".equals(label)?1:"Item in hand".equals(label)?2:label!=null&&label.startsWith("GUI ")?3:0;
            MetalNative.call(MetalNative.ARENA_DIAGNOSTIC_PASS,kind);
        }
        return new MetalPass(this,passes,schedule,area.x(),area.y(),area.width(),area.height());
    }

    static boolean needsUpfrontClear(boolean hasClearValue,int firstTouch,int firstAttach){
        return hasClearValue&&firstTouch!=-1&&(firstAttach==-1||firstTouch<firstAttach);
    }

    static void requireTransferableFormat(GpuFormat format){
        if(format.hasDepthAspect()&&format.hasStencilAspect()){
            throw new UnsupportedOperationException("CPU/buffer transfers are not supported for combined depth-stencil format "+format);
        }
    }

    void openSubpass(SubpassSchedule schedule,int subpassIndex) {
        var descriptor=schedule.descriptor();
        var layout=descriptor.layout();
        var attachments=descriptor.attachments();
        var area=descriptor.renderArea();
        var sp=layout.subpass(subpassIndex);
        boolean multiSubpass=layout.subpasses().size()>1;
        var colorIndices=sp.colorAttachments();
        int colors=colorIndices.size();
        for(int i=0;i<colors;i++){
            int attIdx=colorIndices.getByte(i);
            var slot=passes.color(i);
            if(attIdx==RenderPassLayout.ATTACHMENT_UNUSED){slot.absent();continue;}
            var att=attachments.get(attIdx);
            var view=(MetalView)att.textureView();
            boolean first=subpassIndex==schedule.firstTouch()[attIdx];
            if(first&&att.clearValue()!=null){
                var c=att.clearValue().color();
                slot.clear(view.texture,view.base,view.handle,view.getWidth(0),view.getHeight(0),c.x(),c.y(),c.z(),c.w());
            }else if(first&&!att.load()){
                slot.dontCare(view.texture,view.base,view.handle,view.getWidth(0),view.getHeight(0));
            }else{
                slot.load(view.texture,view.base,view.handle,view.getWidth(0),view.getHeight(0));
            }
            boolean store=subpassIndex<schedule.lastTouch()[attIdx]||att.store();
            slot.setStore(store);
        }
        int dsIdx=sp.depthStencilAttachment();
        boolean hasDepthSlot=dsIdx!=RenderPassLayout.ATTACHMENT_UNUSED;
        if(hasDepthSlot){
            var att=attachments.get(dsIdx);
            var view=(MetalView)att.textureView();
            var fmt=view.texture.format;
            boolean hasDepthAspect=fmt.hasDepthAspect();
            boolean hasStencilAspect=fmt.hasStencilAspect();
            boolean first=subpassIndex==schedule.firstTouch()[dsIdx];
            var slot=passes.depth();
            int effectiveLoad;
            if(first&&att.clearValue()!=null){
                slot.clear(view.texture,view.base,view.handle,view.getWidth(0),view.getHeight(0),att.clearValue().depth());
                effectiveLoad=PassRecorder.LOAD_CLEAR;
            }else if(first&&!att.load()){
                slot.dontCare(view.texture,view.base,view.handle,view.getWidth(0),view.getHeight(0));
                effectiveLoad=PassRecorder.LOAD_DONT_CARE;
            }else{
                slot.load(view.texture,view.base,view.handle,view.getWidth(0),view.getHeight(0));
                effectiveLoad=PassRecorder.LOAD_LOAD;
            }
            boolean store=subpassIndex<schedule.lastTouch()[dsIdx]||att.store();
            slot.setStore(store);
            int clearStencil=att.clearValue()!=null?(att.clearValue().stencil()&0xFF):0;
            slot.setDepthStencil(hasDepthAspect,hasStencilAspect,effectiveLoad,store,clearStencil);
        }
        boolean elide=!multiSubpass&&MetalMetrics.elideEmptyPasses();
        passes.open(colors,hasDepthSlot,area.x(),area.y(),area.width(),area.height(),elide,multiSubpass);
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
    public void clearDepthTexture(GpuTexture d,double z){clear(null,null,d,z,0);}
    public void clearStencilTexture(GpuTexture t,byte value){
        passes.flushClears();
        boolean cached=MetalMetrics.cacheClearViews();
        var view=clearView((MetalTexture)t,0,cached);
        try{
            var block=PassRecorder.stencilClearBlock(view.handle,value,view.getWidth(0),view.getHeight(0));
            NativeSink.INSTANCE.begin(block,block.length);
            NativeSink.INSTANCE.end();
        }finally{if(!cached)view.close();}
    }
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
        requireTransferableFormat(dst.getFormat());
        textureUpload(dst,mip,layer,x,y,w,h,MemoryUtil.memAddress(src),w*dst.getFormat().blockSize(),0,0);
    }
    private void textureUpload(GpuTexture dst,int mip,int layer,int x,int y,int w,int h,long pointer,long row,long buffer,long offset) {
        passes.flushClears();
        try(var s=MemoryStack.stackPush()){var p=s.longs(((MetalTexture)dst).handle,pointer,mip,layer,x,y,w,h,row,buffer,offset);MetalNative.call(MetalNative.WRITE_TEXTURE,MemoryUtil.memAddress(p));}
    }
    public void copyBufferToTexture(GpuBufferSlice src,int sx,int sy,int sw,int sh,GpuTexture dst,int dx,int dy,int w,int h,int mip,int layer) {
        requireTransferableFormat(dst.getFormat());
        int bpp=dst.getFormat().blockSize();textureUpload(dst,mip,layer,dx,dy,w,h,0,(long)sw*bpp,((MetalBuffer)src.buffer()).handle,src.offset()+((long)sy*sw+sx)*bpp);
    }
    public void copyTextureToBuffer(GpuTexture src,GpuBuffer dst,long offset,int mip,int x,int y,int w,int h) {
        requireTransferableFormat(src.getFormat());
        passes.flushClears();
        markGpuWritten(dst);
        try(var s=MemoryStack.stackPush()){var p=s.longs(((MetalTexture)src).handle,((MetalBuffer)dst).handle,offset,mip,x,y,w,h,src.getFormat().blockSize());MetalNative.call(MetalNative.READ_TEXTURE,MemoryUtil.memAddress(p));}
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
