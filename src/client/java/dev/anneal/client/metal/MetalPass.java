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
    private MetalPipeline pipeline;private final int x,y,width,height;private IndexType indexType;
    /**
     * The encoder's pass recorder: state goes through it, and every draw entry point first begins a pending pass
     * (PassRecorder.ensureBegun).
     */
    private final PassRecorder<MetalTexture> rec;
    MetalPass(PassRecorder<MetalTexture> rec,int x,int y,int w,int h){this.rec=rec;this.x=x;this.y=y;width=w;height=h;}
    public void pushDebugGroup(Supplier<String> label){}public void popDebugGroup(){}
    public void setPipeline(BackendRenderPipeline p){pipeline=(MetalPipeline)p;rec.state(MetalNative.PIPELINE,pipeline.handle,0,0,0,0);}
    public void setUniform(int index,Object value) {
        if(value instanceof TextureViewAndSampler t){
            var view=(MetalView)t.view();
            rec.state(MetalNative.UNIFORM_TEXTURE,index,view.handle,((MetalSampler)t.sampler()).handle,0,0);
        }
        else if(value instanceof GpuBufferSlice b) {
            var uniform=pipeline.info.uniforms().get(index);
            if(uniform.type()==UniformType.TEXEL_BUFFER)rec.state(MetalNative.TEXEL_BUFFER,index,((MetalBuffer)b.buffer()).handle,b.offset(),b.length(),uniform.gpuFormat().ordinal());
            else rec.state(MetalNative.UNIFORM_BUFFER,index,((MetalBuffer)b.buffer()).handle,b.offset(),0,0);
        } else if(value!=null)throw new IllegalArgumentException("Unexpected Metal uniform "+value.getClass());
    }
    public void pushConstants(ByteBuffer data){rec.pushConstants(data);}
    public void enableScissor(int x,int y,int w,int h){rec.state(MetalNative.SCISSOR,x,y,w,h,0);}
    public void disableScissor(){enableScissor(x,y,width,height);}
    public void setVertexBuffer(int slot,GpuBufferSlice buffer){
        rec.state(MetalNative.VERTEX_BUFFER,slot+16,buffer==null?0:((MetalBuffer)buffer.buffer()).handle,buffer==null?0:buffer.offset(),0,0);
    }
    public void setIndexBuffer(GpuBuffer buffer,IndexType type){indexType=type;rec.state(MetalNative.INDEX_BUFFER,((MetalBuffer)buffer).handle,type.bytes,0,0,0);}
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
