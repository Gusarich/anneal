package dev.anneal.client.metal;

import com.mojang.renderpearl.api.buffers.*;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.pipeline.*;
import com.mojang.renderpearl.backend.api.*;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import org.lwjgl.PointerBuffer;
import java.nio.*;
import java.util.function.Supplier;

final class MetalPass implements RenderPassBackend {
    private MetalPipeline pipeline;
    private final MetalEncoder encoder;
    private final MetalEncoder.SubpassSchedule schedule;
    private int subpassIndex;
    private final int x,y,width,height;
    private IndexType indexType;
    private boolean hasScissor;
    private int scissorX,scissorY,scissorW,scissorH;
    private boolean hasViewport;
    private int vpX,vpY,vpW,vpH;
    private int vbMask;
    private final long[] vbHandle=new long[16],vbOffset=new long[16];
    private long idxHandle;
    private int idxBytes;
    /**
     * The encoder's pass recorder: state goes through it, and every draw entry point first begins a pending pass
     * (PassRecorder.ensureBegun).
     */
    private final PassRecorder<MetalTexture> rec;
    MetalPass(MetalEncoder encoder,PassRecorder<MetalTexture> rec,MetalEncoder.SubpassSchedule schedule,int x,int y,int w,int h){
        this.encoder=encoder;this.rec=rec;this.schedule=schedule;this.x=x;this.y=y;width=w;height=h;
    }
    public void nextSubpass(){
        rec.close();
        pipeline=null;
        subpassIndex++;
        encoder.openSubpass(schedule,subpassIndex);
        if(hasViewport)rec.state(MetalNative.VIEWPORT,vpX,vpY,vpW,vpH,0);
        if(hasScissor)rec.state(MetalNative.SCISSOR,scissorX,scissorY,scissorW,scissorH,0);
        for(int slot=0;slot<16;slot++){
            if((vbMask&(1<<slot))!=0)rec.state(MetalNative.VERTEX_BUFFER,slot+16,vbHandle[slot],vbOffset[slot],0,0);
        }
        if(idxHandle!=0)rec.state(MetalNative.INDEX_BUFFER,idxHandle,idxBytes,0,0,0);
    }
    public void pushDebugGroup(Supplier<String> label){}public void popDebugGroup(){}
    public void setPipeline(BackendRenderPipeline p){pipeline=(MetalPipeline)p;rec.state(MetalNative.PIPELINE,pipeline.handle,0,0,0,0);}
    public void setUniform(int binding,Object value) {
        if(pipeline==null||binding<0||binding>=pipeline.uniformByBinding.length)return;
        var uniform=pipeline.uniformByBinding[binding];
        if(uniform==null)return;
        int slot=pipeline.mslSlot[binding];
        if(value instanceof TextureViewAndSampler t){
            var view=(MetalView)t.view();
            int sampSlot=pipeline.mslSamplerSlot[binding];
            rec.state(MetalNative.UNIFORM_TEXTURE,slot,view.handle,((MetalSampler)t.sampler()).handle,sampSlot+1L,0);
        }else if(value instanceof MetalView view){
            rec.state(MetalNative.UNIFORM_TEXTURE,slot,view.handle,0,0,0);
        }else if(value instanceof GpuBufferSlice b) {
            if(uniform.type()==UniformType.TEXEL_BUFFER)
                rec.state(MetalNative.TEXEL_BUFFER,slot,((MetalBuffer)b.buffer()).handle,b.offset(),b.length(),uniform.gpuFormat().ordinal());
            else rec.state(MetalNative.UNIFORM_BUFFER,slot,((MetalBuffer)b.buffer()).handle,b.offset(),0,0);
        } else if(value!=null)throw new IllegalArgumentException("Unexpected Metal uniform "+value.getClass());
    }
    public void pushConstants(ByteBuffer data){rec.pushConstants(data);}
    public void setViewport(int x,int y,int w,int h){
        hasViewport=true;vpX=x;vpY=y;vpW=w;vpH=h;
        rec.state(MetalNative.VIEWPORT,x,y,w,h,0);
    }
    public void enableScissor(int x,int y,int w,int h){
        hasScissor=true;scissorX=x;scissorY=y;scissorW=w;scissorH=h;
        rec.state(MetalNative.SCISSOR,x,y,w,h,0);
    }
    public void disableScissor(){enableScissor(x,y,width,height);}
    public void setVertexBuffer(int slot,GpuBufferSlice buffer){
        long h=buffer==null?0:((MetalBuffer)buffer.buffer()).handle;
        long off=buffer==null?0:buffer.offset();
        if(slot>=0&&slot<16){
            if(h!=0){vbMask|=1<<slot;vbHandle[slot]=h;vbOffset[slot]=off;}
            else{vbMask&=~(1<<slot);vbHandle[slot]=0;vbOffset[slot]=0;}
        }
        rec.state(MetalNative.VERTEX_BUFFER,slot+16,h,off,0,0);
    }
    public void setIndexBuffer(GpuBuffer buffer,IndexType type){
        indexType=type;
        idxHandle=((MetalBuffer)buffer).handle;idxBytes=type.bytes;
        rec.state(MetalNative.INDEX_BUFFER,idxHandle,idxBytes,0,0,0);
    }
    public void drawIndexed(int count,int instances,int first,int base,int firstInstance){
        rec.ensureBegun();
        MetalNative.call(MetalNative.DRAW_INDEXED,count,instances,first,base,firstInstance,0);
    }
    public void draw(int count,int instances,int first,int firstInstance){
        rec.ensureBegun();
        MetalNative.call(MetalNative.DRAW,count,instances,first,firstInstance,0,0);
    }
    public void multiDrawIndexed(IntBuffer p,int instances,int firstInstance,int count){throw new UnsupportedOperationException("Metal interleaved direct draws not advertised");}
    public void multiDrawIndexed(PointerBuffer offsets,IntBuffer counts,IntBuffer bases,int n){
        rec.ensureBegun();
        for(int i=0;i<n;i++)drawIndexed(counts.get(counts.position()+i),1,Math.toIntExact(offsets.get(offsets.position()+i)/indexType.bytes),bases.get(bases.position()+i),0);
    }
    public void multiDraw(IntBuffer p,int instances,int firstInstance,int count){throw new UnsupportedOperationException("Metal interleaved direct draws not advertised");}
    public void multiDraw(IntBuffer first,IntBuffer count,int n){
        rec.ensureBegun();
        for(int i=0;i<n;i++)draw(count.get(count.position()+i),1,first.get(first.position()+i),0);
    }
    public void drawIndirect(GpuBufferSlice commands,int count){
        rec.ensureBegun();
        MetalNative.call(MetalNative.DRAW_INDIRECT,((MetalBuffer)commands.buffer()).handle,commands.offset(),count,0,0,0);
    }
    public void drawIndexedIndirect(GpuBufferSlice commands,int count){
        rec.ensureBegun();
        try{
            MetalNative.call(MetalNative.DRAW_INDEXED_INDIRECT,((MetalBuffer)commands.buffer()).handle,commands.offset(),count,0,0,0);
        }finally{
            rec.external(); // Recovery also restores native state outside this recorder.
        }
    }
    public void writeTimestamp(GpuQueryPool pool,int index){}
}
