package dev.anneal.client.metal;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;

/**
 * Render-pass and clear encoding for {@link MetalEncoder}: deferred clears ({@code fold_clears}), render passes that
 * begin only at their first draw ({@code elide_empty_passes}).
 *
 * <p>A render pass without draws changes memory only through its load actions, and Load then Store is the
 * identity. So an eligible pass is opened <em>pending</em>: its native begin block is kept, and the state set
 * before its first draw is recorded, last write wins per binding. The first draw (or {@link #ensureBegun()})
 * runs the deferred clears this pass does not absorb, begins the pass and replays the state in the order
 * pipeline, vertex buffers, index buffer, uniforms (in last-write order), scissor, viewport, push constants. A pass that
 * ends while still pending issues nothing; the clears it carried (absorbed deferred clears and explicit clear
 * values with Store) are deferred again, under {@link PendingClears}' invariant: absorbed by the next full-area pass on
 * that attachment or executed before anything else can observe the texture.
 *
 * <p>Pure Java: every native effect goes through {@link Sink}, so {@code LazyPassContracts} checks the exact
 * operation stream. With elision off, passes begin immediately. Render thread only.
 */
final class PassRecorder<T> {
    /** The native operations of passes and clears, and the texture facts they need. */
    interface Sink<T> {
        /** BEGIN_PASS (op 13) with {@code block[0, length)}. */
        void begin(long[] block,int length);
        /** END_PASS (op 14). */
        void end();
        /** A state op inside a pass: PIPELINE, UNIFORM_BUFFER, UNIFORM_TEXTURE, VERTEX_BUFFER, INDEX_BUFFER, SCISSOR, VIEWPORT or TEXEL_BUFFER. */
        void state(int op,long a,long b,long c,long d,long e);
        /** PUSH_CONSTANTS (op 23) with {@code data}'s remaining bytes. */
        void pushConstants(ByteBuffer data);
        /** Clears {@code color} and/or {@code depth} (either may be null; same size and mip) now, in a pass of its own. */
        void clearPass(T color,float red,float green,float blue,float alpha,T depth,double depthValue,int mip);
        boolean closed(T texture);
        int width(T texture,int mip);
        int height(T texture,int mip);
        /** Single layer, not a cube: a full clear pass and a clear load action then touch the same texels. */
        boolean deferrable(T texture);
        /** Native code bound state on the open encoder outside this sink (encode_filter forgets what it issued). */
        default void external() {}
    }

    /** Native binds outside the sink on the open pass (MetalPass's live-vertex rebind and indirect draws, native draws). */
    void external(){sink.external();}

    static final int LOAD_LOAD=0,LOAD_CLEAR=1,LOAD_DONT_CARE=2;

    /** One attachment of the pass about to be opened; the encoder fills these before {@link #open}. */
    static final class Attachment<T> {
        T texture;int mip;long handle;int width,height;
        boolean clear;int loadAction;boolean store=true;
        float red,green,blue,alpha;double depth;
        boolean hasDepthAspect=true,hasStencilAspect;
        int stencilLoadAction;boolean stencilStore=true;int clearStencil;
        /** An unused color attachment slot. */
        void absent(){
            texture=null;clear=false;loadAction=LOAD_LOAD;store=true;
            hasDepthAspect=true;hasStencilAspect=false;stencilLoadAction=LOAD_LOAD;stencilStore=true;clearStencil=0;
        }
        void load(T texture,int mip,long handle,int width,int height){
            this.texture=texture;this.mip=mip;this.handle=handle;this.width=width;this.height=height;
            clear=false;loadAction=LOAD_LOAD;store=true;
            hasDepthAspect=true;hasStencilAspect=false;stencilLoadAction=LOAD_LOAD;stencilStore=true;clearStencil=0;
        }
        void dontCare(T texture,int mip,long handle,int width,int height){
            load(texture,mip,handle,width,height);loadAction=LOAD_DONT_CARE;
        }
        void clear(T texture,int mip,long handle,int width,int height,float red,float green,float blue,float alpha){
            load(texture,mip,handle,width,height);clearColor(red,green,blue,alpha);
        }
        void clear(T texture,int mip,long handle,int width,int height,double depth){
            load(texture,mip,handle,width,height);clearDepth(depth);
        }
        void clearColor(float red,float green,float blue,float alpha){clear=true;loadAction=LOAD_CLEAR;this.red=red;this.green=green;this.blue=blue;this.alpha=alpha;}
        void clearDepth(double depth){clear=true;loadAction=LOAD_CLEAR;this.depth=depth;}
        void setStore(boolean store){this.store=store;}
        void setDepthStencil(boolean hasDepthAspect,boolean hasStencilAspect,int stencilLoadAction,boolean stencilStore,int clearStencil){
            this.hasDepthAspect=hasDepthAspect;this.hasStencilAspect=hasStencilAspect;
            this.stencilLoadAction=stencilLoadAction;this.stencilStore=stencilStore;this.clearStencil=clearStencil&0xFF;
        }
    }

    static final int PIPELINE=MetalNative.PIPELINE,UNIFORM_BUFFER=MetalNative.UNIFORM_BUFFER,UNIFORM_TEXTURE=MetalNative.UNIFORM_TEXTURE,
        VERTEX_BUFFER=MetalNative.VERTEX_BUFFER,INDEX_BUFFER=MetalNative.INDEX_BUFFER,SCISSOR=MetalNative.SCISSOR,
        TEXEL_BUFFER=MetalNative.TEXEL_BUFFER,VIEWPORT=MetalNative.VIEWPORT;
    private static final int NONE=0,PENDING=1,BEGUN=2;
    /** Native buffer/vertex table size (16 UBOs, 16 vertex buffers) and texture table size (32 textures). */
    private static final int SLOTS=16,TEX_SLOTS=32,UNIFORM_KEYS=SLOTS+2*TEX_SLOTS;
    private final PendingClears<T> clears;
    private final Sink<T> sink;
    @SuppressWarnings("unchecked")
    private Attachment<T>[] colors=new Attachment[8];
    private final Attachment<T> depth=new Attachment<>();
    private int colorCount;private boolean hasDepth,noPark;
    private int state=NONE;
    private long[] block=new long[8+6*8];private int blockLength;

    // State, last write wins per binding, recorded while the pass is pending.
    private boolean hasPipeline;private long pipeline;
    private int vertexMask;private final long[] vertex=new long[2*SLOTS];
    private boolean hasIndex;private long indexHandle,indexBytes;
    private boolean hasScissor;private final long[] scissor=new long[4];
    private boolean hasViewport;private final long[] viewport=new long[4];
    private boolean hasConstants;private ByteBuffer constants;
    /** Uniform bindings in last-write order; keys 0..15 UBO, 16..47 texture, 48..79 texel buffer. */
    private final int[] order=new int[UNIFORM_KEYS];private int orderCount;
    private final long[] uniform=new long[4*UNIFORM_KEYS];
    private long opened,eager,begunAtDraw,elided,deferredAgain;

    PassRecorder(PendingClears<T> clears,Sink<T> sink){this.clears=clears;this.sink=sink;}

    Attachment<T> color(int index){
        if(index>=colors.length)colors=Arrays.copyOf(colors,Math.max(index+1,colors.length*2));
        var slot=colors[index];
        if(slot==null)colors[index]=slot=new Attachment<>();
        return slot;
    }
    Attachment<T> depth(){return depth;}
    boolean pending(){return state==PENDING;}

    /**
     * Opens a pass on the attachments filled through {@link #color} and {@link #depth}. Deferred clears become
     * this pass's load actions where it covers the whole attachment; the others run before the pass begins.
     */
    void open(int colorCount,boolean hasDepth,int x,int y,int width,int height,boolean elide){
        open(colorCount,hasDepth,x,y,width,height,elide,false);
    }

    void open(int colorCount,boolean hasDepth,int x,int y,int width,int height,boolean elide,boolean noPark){
        if(state!=NONE)throw new IllegalStateException("Render pass opened inside another");
        this.colorCount=colorCount;this.hasDepth=hasDepth;this.noPark=noPark;
        for(int i=0;i<colorCount;i++)color(i);
        if(!hasDepth)depth.absent();
        boolean full=coversAllAttachments(x,y,width,height);
        if(!clears.isEmpty()){
            for(int i=0;i<colorCount;i++){
                var a=colors[i];
                if(a.texture==null||!full)continue;
                if(a.loadAction==LOAD_CLEAR||a.loadAction==LOAD_DONT_CARE){clears.supersede(a.texture,a.mip,false);continue;}
                var entry=clears.absorb(a.texture,a.mip,false);
                if(entry!=null)a.clearColor(entry.red(),entry.green(),entry.blue(),entry.alpha());
            }
            if(hasDepth&&depth.hasDepthAspect&&full){
                if(depth.loadAction==LOAD_CLEAR||depth.loadAction==LOAD_DONT_CARE)clears.supersede(depth.texture,depth.mip,true);
                else{
                    var entry=clears.absorb(depth.texture,depth.mip,true);
                    if(entry!=null)depth.clearDepth(entry.depthValue());
                }
            }
        }
        boolean lazy=elide&&!noPark&&full&&(!hasDepth||!depth.hasStencilAspect)&&carriedClearsDeferrable();
        // Lazily, the remaining clears run at the first draw: until then nothing can observe a texture.
        if(!lazy)flushClears();
        writeBlock(x,y,width,height);
        opened++;
        if(lazy){state=PENDING;return;}
        sink.begin(block,blockLength);
        state=BEGUN;eager++;
    }

    /** Before every draw: begins a pending pass and replays its recorded state. */
    void ensureBegun(){
        if(state==PENDING){begunAtDraw++;begin();}
    }

    /** Ends the pass. A pending one issues nothing and defers the stored clears it carried again. */
    void close(){
        try{
            if(state==PENDING){
                elided++;
                for(int i=0;i<colorCount;i++){
                    var a=colors[i];
                    if(a.texture!=null&&a.clear&&a.store){clears.defer(new PendingClears.Entry<>(a.texture,a.mip,false,a.red,a.green,a.blue,a.alpha,0));deferredAgain++;}
                }
                if(hasDepth&&depth.hasDepthAspect&&depth.clear&&depth.store){clears.defer(new PendingClears.Entry<>(depth.texture,depth.mip,true,0,0,0,0,depth.depth));deferredAgain++;}
            }else{
                sink.end();
            }
        }finally{
            state=NONE;
            resetRecording();
            for(int i=0;i<colorCount;i++)colors[i].absent();
            depth.absent();colorCount=0;hasDepth=false;noPark=false;
        }
    }

    /** A state op of the open pass: recorded while the pass is pending, otherwise issued now. */
    void state(int op,long a,long b,long c,long d,long e){
        if(state==PENDING){
            if(!record(op,a,b,c,d,e))issueNow(op,a,b,c,d,e);
            return;
        }
        sink.state(op,a,b,c,d,e);
    }

    /** Push constants of the open pass; a pending pass keeps a copy, as Metal copies them at encoding. */
    void pushConstants(ByteBuffer data){
        if(state==PENDING){keepConstants(data);return;}
        sink.pushConstants(data);
    }

    /**
     * A full-texture clear: deferred when folding and both textures are deferrable, else run now after every pending clear.
     */
    void clear(T color,float red,float green,float blue,float alpha,T depth,double depthValue,int mip,boolean fold){
        if(fold&&(color==null||sink.deferrable(color))&&(depth==null||sink.deferrable(depth))){
            if(color!=null)clears.defer(new PendingClears.Entry<>(color,mip,false,red,green,blue,alpha,0));
            if(depth!=null)clears.defer(new PendingClears.Entry<>(depth,mip,true,0,0,0,0,depthValue));
            return;
        }
        flushClears();
        sink.clearPass(color,red,green,blue,alpha,depth,depthValue,mip);
    }

    /** With elision, fences leave deferred clears pending; otherwise run them first. */
    void beforeFence(boolean elide){if(!elide)flushClears();}

    /** Executes every deferred clear, pairing color and depth clears of the same size into one pass. */
    void flushClears(){execute(clears.drain());}

    /**
     * The begin block of one clear in a pass of its own: the color view (0 = none) as the only color attachment, the depth view (0 = none), Clear load
     * actions, and the default render area (the color view's size, else the depth view's) at the origin.
     */
    static long[] clearBlock(long colorView,float red,float green,float blue,float alpha,long depthView,double depthValue,int width,int height){
        var p=new long[colorView!=0?14:8];
        p[0]=colorView!=0?1:0;p[1]=width;p[2]=height;
        if(depthView!=0){p[5]=depthView;p[6]=1;p[7]=bits(depthValue);}
        if(colorView!=0){p[8]=colorView;p[9]=1;p[10]=bits(red);p[11]=bits(green);p[12]=bits(blue);p[13]=bits(alpha);}
        return p;
    }

    /** Begin block for clearing a stencil (or depth-stencil) texture's stencil aspect only. */
    static long[] stencilClearBlock(long stencilView,byte stencilValue,int width,int height){
        var p=new long[8];
        p[0]=0;p[1]=width;p[2]=height;
        p[5]=stencilView;
        p[6]=(1L<<16)|8L|(1L<<4)|((long)(stencilValue&0xFF)<<8)|(1L<<17);
        return p;
    }

    long openedCount(){return opened;}
    long eagerCount(){return eager;}
    long begunAtDrawCount(){return begunAtDraw;}
    long elidedCount(){return elided;}
    long deferredAgainCount(){return deferredAgain;}
    // ------------------------------------------------------------------ private

    /** Runs deferred clears, begins the pending pass, then replays its recorded state. */
    private void begin(){
        state=BEGUN;
        flushClears();
        sink.begin(block,blockLength);
        replay();
        resetRecording();
    }

    /** Records a state op; false for one outside the native tables (issued as it comes, as before). */
    private boolean record(int op,long a,long b,long c,long d,long e){
        switch(op){
            case PIPELINE->{pipeline=a;hasPipeline=true;}
            case INDEX_BUFFER->{indexHandle=a;indexBytes=b;hasIndex=true;}
            case SCISSOR->{scissor[0]=a;scissor[1]=b;scissor[2]=c;scissor[3]=d;hasScissor=true;}
            case VIEWPORT->{viewport[0]=a;viewport[1]=b;viewport[2]=c;viewport[3]=d;hasViewport=true;}
            case VERTEX_BUFFER->{
                if(a<SLOTS||a>=2*SLOTS)return false;   // outside the native table: native rejects it as before
                int slot=(int)a-SLOTS;
                vertex[2*slot]=b;vertex[2*slot+1]=c;vertexMask|=1<<slot;
            }
            case UNIFORM_BUFFER->{
                if(a<0||a>=SLOTS)return false;
                int key=(int)a;
                forget(key);
                order[orderCount++]=key;
                uniform[4*key]=b;uniform[4*key+1]=c;uniform[4*key+2]=d;uniform[4*key+3]=e;
            }
            case UNIFORM_TEXTURE,TEXEL_BUFFER->{
                if(a<0||a>=TEX_SLOTS)return false;
                int index=(int)a;
                int key=(op==UNIFORM_TEXTURE?SLOTS:SLOTS+TEX_SLOTS)+index;
                forget(key);
                // A texture binding replaces all a texel buffer did at that index; a texel buffer replaces
                // only the texture of an earlier texture binding (its sampler and native shadow remain).
                if(op==UNIFORM_TEXTURE)forget(SLOTS+TEX_SLOTS+index);
                order[orderCount++]=key;
                uniform[4*key]=b;uniform[4*key+1]=c;uniform[4*key+2]=d;uniform[4*key+3]=e;
            }
            default->{return false;}
        }
        return true;
    }
    private void keepConstants(ByteBuffer data){
        int bytes=data.remaining();
        if(constants==null||constants.capacity()<bytes)constants=ByteBuffer.allocateDirect(Math.max(256,bytes));
        constants.clear();constants.put(data.duplicate()).flip();
        hasConstants=true;
    }
    /** Executes {@code pending} in order, pairing color and depth clears of the same size into one pass. */
    private void execute(List<PendingClears.Entry<T>> pending){
        if(pending.isEmpty())return;
        var used=new boolean[pending.size()];
        for(int i=0;i<pending.size();i++){
            if(used[i])continue;
            var first=pending.get(i);used[i]=true;
            if(sink.closed(first.texture()))continue;
            PendingClears.Entry<T> color=first.depth()?null:first,depth=first.depth()?first:null;
            for(int k=i+1;k<pending.size();k++){
                var other=pending.get(k);
                if(used[k]||other.depth()==first.depth()||other.mip()!=first.mip()||sink.closed(other.texture()))continue;
                if(sink.width(other.texture(),other.mip())!=sink.width(first.texture(),first.mip())
                    ||sink.height(other.texture(),other.mip())!=sink.height(first.texture(),first.mip()))continue;
                used[k]=true;
                if(other.depth())depth=other;else color=other;
                break;
            }
            sink.clearPass(color==null?null:color.texture(),color==null?0:color.red(),color==null?0:color.green(),
                color==null?0:color.blue(),color==null?0:color.alpha(),depth==null?null:depth.texture(),depth==null?0:depth.depthValue(),first.mip());
        }
    }

    /** True when the render area starts at the origin and every attachment has exactly the area's size. */
    private boolean coversAllAttachments(int x,int y,int width,int height){
        if(x!=0||y!=0)return false;
        for(int i=0;i<colorCount;i++){
            var a=colors[i];
            if(a.texture!=null&&(a.width!=width||a.height!=height))return false;
        }
        return !hasDepth||depth.width==width&&depth.height==height;
    }
    private boolean carriedClearsDeferrable(){
        for(int i=0;i<colorCount;i++){
            var a=colors[i];
            if(a.texture!=null&&a.clear&&a.store&&!sink.deferrable(a.texture))return false;
        }
        return !hasDepth||!depth.hasDepthAspect||!depth.clear||!depth.store||sink.deferrable(depth.texture);
    }
    /** The native begin block: color count, area, depth/stencil (view, flags, value), then 6 per color (view, flags, RGBA). */
    private void writeBlock(int x,int y,int width,int height){
        blockLength=8+6*colorCount;
        if(block.length<blockLength)block=new long[blockLength];
        Arrays.fill(block,0,blockLength,0L);
        block[0]=colorCount;block[1]=width;block[2]=height;block[3]=x;block[4]=y;
        long depthFlags=noPark?(1L<<17):0L;
        if(hasDepth){
            block[5]=depth.handle;
            if(depth.hasDepthAspect){
                depthFlags|=(depth.loadAction&3L);
                if(!depth.store)depthFlags|=4L;
                if(depth.loadAction==LOAD_CLEAR)block[7]=Double.doubleToRawLongBits(depth.depth);
            }else{
                depthFlags|=(1L<<16);
            }
            if(depth.hasStencilAspect){
                depthFlags|=8L;
                depthFlags|=((long)(depth.stencilLoadAction&3)<<4);
                if(!depth.stencilStore)depthFlags|=64L;
                depthFlags|=((long)(depth.clearStencil&0xFF)<<8);
            }
        }
        block[6]=depthFlags;
        for(int k=0,i=8;k<colorCount;k++,i+=6){
            var a=colors[k];
            if(a.texture==null)continue;
            block[i]=a.handle;
            block[i+1]=(a.loadAction&3L)|(a.store?0L:4L);
            if(a.loadAction==LOAD_CLEAR){block[i+2]=bits(a.red);block[i+3]=bits(a.green);block[i+4]=bits(a.blue);block[i+5]=bits(a.alpha);}
        }
    }
    private static long bits(double x){return Double.doubleToRawLongBits(x);}
    private void issueNow(int op,long a,long b,long c,long d,long e){ensureBegun();state(op,a,b,c,d,e);}
    private void forget(int key){
        for(int i=0;i<orderCount;i++)if(order[i]==key){
            System.arraycopy(order,i+1,order,i,orderCount-i-1);orderCount--;return;
        }
    }
    /** Issues the recorded state: pipeline, vertex buffers by slot, index buffer, uniforms in last-write order, scissor, viewport, push constants. */
    private void replay(){
        if(hasPipeline)sink.state(PIPELINE,pipeline,0,0,0,0);
        for(int slot=0;slot<SLOTS;slot++)if((vertexMask&1<<slot)!=0)sink.state(VERTEX_BUFFER,slot+SLOTS,vertex[2*slot],vertex[2*slot+1],0,0);
        if(hasIndex)sink.state(INDEX_BUFFER,indexHandle,indexBytes,0,0,0);
        for(int i=0;i<orderCount;i++){
            int key=order[i];
            int op,index;
            if(key<SLOTS){op=UNIFORM_BUFFER;index=key;}
            else if(key<SLOTS+TEX_SLOTS){op=UNIFORM_TEXTURE;index=key-SLOTS;}
            else{op=TEXEL_BUFFER;index=key-SLOTS-TEX_SLOTS;}
            sink.state(op,index,uniform[4*key],uniform[4*key+1],uniform[4*key+2],uniform[4*key+3]);
        }
        if(hasScissor)sink.state(SCISSOR,scissor[0],scissor[1],scissor[2],scissor[3],0);
        if(hasViewport)sink.state(VIEWPORT,viewport[0],viewport[1],viewport[2],viewport[3],0);
        if(hasConstants)sink.pushConstants(constants.duplicate());
    }
    private void resetRecording(){
        hasPipeline=hasIndex=hasScissor=hasViewport=hasConstants=false;vertexMask=0;orderCount=0;
    }
}
