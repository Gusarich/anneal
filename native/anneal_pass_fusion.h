#pragma once
#include "anneal_bundle.h"
#import <Metal/Metal.h>
#include "anneal_scoped_clear.h"
#include <cstring>

// Preserve an encoder between logical passes only when its
// attachments match exactly. GPU transfers/compute/fences that submit flush it.
namespace AnnealPassFusion {
static id<MTLRenderCommandEncoder> parked;
static MTLRenderPassDescriptor* previous;
static bool resumed=false;
static uint64_t parkedCount=0,reused=0,depthClears=0,flushed=0,hazards=0,retainedDepth=0;
static int mode(){
    static int value=[] {const char* p=annealBundleValue("ANNEAL_PASS_FUSION");
        return !p?0:!strcmp(p,"depth-bands")?4:!strcmp(p,"retain-depth")?3:!strcmp(p,"depth")?2:!strcmp(p,"load")?1:0;}();
    return value;
}
// Depth bands avoid the world, hand and HUD clears on compatible full passes.
// Before a caller needs ordinary depth, materialize the current logical range.
static id<MTLTexture> bandColor,bandDepth;
static unsigned bandPhase=0;
static bool bandPass=false;
static uint64_t bandClears=0,bandMaterializations=0;
static MTLViewport viewport(MTLViewport live){
    double low=mode()==4&&bandPass?.25*bandPhase:0.0;
    double high=mode()==4&&bandPass?.25*(bandPhase+1):1.0;
    return MTLViewport{live.originX,live.originY,live.width,live.height,low,high};
}
static MTLViewport viewport(NSUInteger w,NSUInteger h){
    return viewport(MTLViewport{0,0,double(w),double(h),0.0,1.0});
}
static void resetBands(){bandColor=nil;bandDepth=nil;bandPhase=0;bandPass=false;}
static void flush();
static id<MTLTexture> root(id<MTLTexture> t){while(t.parentTexture)t=t.parentTexture;return t;}
static bool same(id<MTLTexture> a,id<MTLTexture> b){
    if(a==b)return true;if(!a||!b)return false;
    NSUInteger al=0,bl=0,as=0,bs=0;
    id<MTLTexture> ar=a,br=b;
    while(ar.parentTexture){al+=ar.parentRelativeLevel;as+=ar.parentRelativeSlice;ar=ar.parentTexture;}
    while(br.parentTexture){bl+=br.parentRelativeLevel;bs+=br.parentRelativeSlice;br=br.parentTexture;}
    return ar==br&&al==bl&&as==bs&&a.pixelFormat==b.pixelFormat&&a.textureType==b.textureType&&
        a.width==b.width&&a.height==b.height&&a.sampleCount==b.sampleCount;
}
// A snapshot has its own storage. A shader never samples an attachment that
// the current encoder is writing, including an aliased texture view.
static id<MTLTexture> snapshot(id<MTLDevice> device,id<MTLCommandBuffer> command,id<MTLTexture> source){
    auto d=[MTLTextureDescriptor new];
    d.textureType=source.textureType;d.pixelFormat=source.pixelFormat;
    d.width=source.width;d.height=source.height;d.depth=source.depth;
    d.arrayLength=source.arrayLength;d.mipmapLevelCount=source.mipmapLevelCount;d.sampleCount=source.sampleCount;
    d.storageMode=MTLStorageModePrivate;d.usage=MTLTextureUsageShaderRead|MTLTextureUsageRenderTarget;
    auto copy=[device newTextureWithDescriptor:d];
    if(!copy)throw std::runtime_error("Attachment snapshot allocation failed");
    auto enc=AnnealGpuStages::blit(command,"attachment-snapshot");
    if(!enc)throw std::runtime_error("Attachment snapshot encoder failed");
    [enc copyFromTexture:source toTexture:copy];[enc endEncoding];
    return copy;
}
static id<MTLRenderPipelineState> bandDecodePipeline(id<MTLDevice> device){
    NSString* key=@"depth-band-decode";
    if(annealClearPipelines&&annealClearPipelines[key])return annealClearPipelines[key];
    NSString* source=@R"MSL(
        #include <metal_stdlib>
        using namespace metal;
        struct Depth {float value [[depth(any)]];};
        vertex float4 decode_vertex(uint i [[vertex_id]]){
            return float4(float2((i<<1)&2,i&2)*2-1,0,1);
        }
        fragment Depth decode_depth(float4 position [[position]],depth2d<float> source [[texture(0)]],
                                    constant uint& phase [[buffer(0)]]){
            return {clamp(source.read(uint2(position.xy))*4.0f-float(phase),0.0f,1.0f)};
        }
    )MSL";
    NSError* error=nil;auto lib=annealReferenceLibrary(device,source,&error);
    if(!lib)throw std::runtime_error(error.description.UTF8String);
    auto d=[MTLRenderPipelineDescriptor new];d.label=@"Anneal restore logical depth";
    d.vertexFunction=[lib newFunctionWithName:@"decode_vertex"];
    d.fragmentFunction=[lib newFunctionWithName:@"decode_depth"];
    d.depthAttachmentPixelFormat=MTLPixelFormatDepth32Float;
    auto pipeline=[device newRenderPipelineStateWithDescriptor:d error:&error];
    if(!pipeline)throw std::runtime_error(error.description.UTF8String);
    if(!annealClearPipelines)annealClearPipelines=[NSMutableDictionary new];
    annealClearPipelines[key]=pipeline;return pipeline;
}
// No active encoder may remain when this is called. Earlier ranges were
// logically cleared, so depths below the current band become the clear value.
static void materializeBands(id<MTLDevice> device,id<MTLCommandBuffer> command){
    if(!bandDepth)return;
    flush();
    auto source=snapshot(device,command,bandDepth);
    auto pass=[MTLRenderPassDescriptor renderPassDescriptor];
    pass.depthAttachment.texture=bandDepth;
    pass.depthAttachment.loadAction=MTLLoadActionDontCare;
    pass.depthAttachment.storeAction=MTLStoreActionStore;
    auto enc=AnnealGpuStages::render(command,pass,"restore-logical-depth");
    if(!enc)throw std::runtime_error("Depth restore encoder failed");
    [enc setRenderPipelineState:bandDecodePipeline(device)];
    [enc setDepthStencilState:annealClearDepth(device)];
    [enc setViewport:(MTLViewport){0,0,double(bandDepth.width),double(bandDepth.height),0,1}];
    [enc setFragmentTexture:source atIndex:0];
    [enc setFragmentBytes:&bandPhase length:sizeof(bandPhase) atIndex:0];
    [enc drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
    [enc endEncoding];++bandMaterializations;resetBands();
}
static bool bandsTexture(id<MTLTexture> texture){
    return texture&&bandDepth&&root(texture)==root(bandDepth);
}
static void prepareBands(id<MTLDevice> device,id<MTLCommandBuffer> command,
                         MTLRenderPassDescriptor* next,MTLScissorRect area){
    bandPass=false;if(mode()!=4)return;
    auto color=next.colorAttachments[0].texture,depth=next.depthAttachment.texture;
    bool full=color&&!area.x&&!area.y&&area.width==color.width&&area.height==color.height;
    bool single=color&&color.textureType==MTLTextureType2D&&color.sampleCount==1&&!next.stencilAttachment.texture;
    for(int i=1;i<8;i++)single&=next.colorAttachments[i].texture==nil;
    single&=!next.colorAttachments[0].resolveTexture&&!next.depthAttachment.resolveTexture;
    bool supported=full&&single&&next.colorAttachments[0].storeAction==MTLStoreActionStore&&
        (!depth||(depth.pixelFormat==MTLPixelFormatDepth32Float&&next.depthAttachment.storeAction==MTLStoreActionStore&&
        depth.textureType==MTLTextureType2D&&depth.sampleCount==1&&depth.width==color.width&&depth.height==color.height));
    bool clear=depth&&next.depthAttachment.loadAction==MTLLoadActionClear;
    bool initial=supported&&depth&&clear&&next.depthAttachment.clearDepth==0&&
        next.colorAttachments[0].loadAction==MTLLoadActionClear;
    if(initial){
        if(bandDepth&&!same(depth,bandDepth))materializeBands(device,command);
        else flush();
        bandColor=color;bandDepth=depth;bandPhase=0;bandPass=true;return;
    }
    bool match=supported&&same(color,bandColor)&&(!depth||same(depth,bandDepth));
    bool exhausted=clear&&(next.depthAttachment.clearDepth!=0||bandPhase>=2);
    if(bandDepth&&(!match||exhausted)){
        // A full replacement clear needs none of the old depth values.
        bool replaces=depth&&same(depth,bandDepth)&&clear&&area.x==0&&area.y==0&&
            area.width==depth.width&&area.height==depth.height;
        if(replaces){flush();resetBands();}
        else materializeBands(device,command);
    }
    bandPass=bandDepth&&match&&!exhausted;
    if(bandPass&&clear)++bandPhase;
}
static float worldDepthDecode(id<MTLTexture> color,id<MTLTexture> depth){
    return mode()==4&&bandPass&&bandPhase==0&&same(color,bandColor)&&same(depth,bandDepth)?4.0f:1.0f;
}
static void flush(){
    if(parked){[parked endEncoding];parked=nil;previous=nil;flushed++;}
}
static void park(id<MTLRenderCommandEncoder> encoder,MTLRenderPassDescriptor* descriptor){
    if(parked)throw std::runtime_error("Pass fusion already has a parked encoder");
    parked=encoder;previous=descriptor;parkedCount++;resumed=false;
}
static bool vertexDepthClear(){
    static bool value=[] {const char* p=annealBundleValue("ANNEAL_PASS_FUSION_CLEAR");return p&&!strcmp(p,"vertex");}();
    return value;
}
static id<MTLRenderPipelineState> depthPipeline(id<MTLDevice> device,MTLPixelFormat color,MTLPixelFormat depth,bool fixedDepth){
    NSString* key=[NSString stringWithFormat:@"inline-depth/%lu/%lu/%d",(unsigned long)color,(unsigned long)depth,int(fixedDepth)];
    if(annealClearPipelines&&annealClearPipelines[key])return annealClearPipelines[key];
    auto lib=annealClearShaders(device);auto p=[MTLRenderPipelineDescriptor new];
    p.label=fixedDepth?@"Anneal fixed-function depth clear":@"Anneal inline depth clear";
    p.vertexFunction=[lib newFunctionWithName:fixedDepth?@"clear_depth_vertex":@"clear_vertex"];
    p.fragmentFunction=fixedDepth?nil:[lib newFunctionWithName:@"clear_depth"];
    p.colorAttachments[0].pixelFormat=color;p.colorAttachments[0].writeMask=MTLColorWriteMaskNone;
    p.depthAttachmentPixelFormat=depth;
    NSError* error=nil;auto result=[device newRenderPipelineStateWithDescriptor:p error:&error];
    if(!result)throw std::runtime_error(error.description.UTF8String);
    if(!annealClearPipelines)annealClearPipelines=[NSMutableDictionary new];
    annealClearPipelines[key]=result;return result;
}
static id<MTLRenderCommandEncoder> begin(id<MTLDevice> device,MTLRenderPassDescriptor* next,MTLScissorRect area){
    resumed=false;if(!parked)return nil;
    bool match=mode()!=0;
    for(int i=0;i<8;i++){
        auto a=previous.colorAttachments[i],b=next.colorAttachments[i];
        match&=same(a.texture,b.texture)&&a.level==b.level&&a.slice==b.slice&&a.depthPlane==b.depthPlane&&
            !a.resolveTexture&&!b.resolveTexture&&
            (!a.texture||a.storeAction==MTLStoreActionStore)&&
            (!b.texture||(b.loadAction==MTLLoadActionLoad&&b.storeAction==MTLStoreActionStore));
    }
    auto a=previous.depthAttachment,b=next.depthAttachment;
    // A logical color-only pass can keep the physical depth attachment. Its
    // pipeline uses the matching attachment format, but comparison and writes
    // remain disabled. This avoids storing/reloading color for name tags.
    bool keepDepth=match&&(mode()==3||(mode()==4&&bandPass))&&a.texture&&a.texture.pixelFormat==MTLPixelFormatDepth32Float&&a.storeAction==MTLStoreActionStore&&!b.texture&&!a.resolveTexture;
    if(keepDepth){
        b.texture=a.texture;b.level=a.level;b.slice=a.slice;b.depthPlane=a.depthPlane;
        b.loadAction=MTLLoadActionLoad;b.storeAction=MTLStoreActionStore;
    }

    match&=same(a.texture,b.texture)&&a.level==b.level&&a.slice==b.slice&&!a.resolveTexture&&!b.resolveTexture&&
        (!a.texture||a.storeAction==MTLStoreActionStore)&&(!b.texture||b.storeAction==MTLStoreActionStore);
    bool clear=b.texture&&b.loadAction==MTLLoadActionClear;
    if(clear){
        match&=mode()>=2&&next.colorAttachments[0].texture!=nil;
        for(int i=1;i<8;i++)match&=next.colorAttachments[i].texture==nil;
    }else if(b.texture)match&=b.loadAction==MTLLoadActionLoad;
    match&=!previous.stencilAttachment.texture&&!next.stencilAttachment.texture;
    if(!match){if(keepDepth)b.texture=nil;flush();return nil;}
    auto result=parked;parked=nil;previous=nil;reused++;resumed=true;if(keepDepth)retainedDepth++;
    if(clear&&mode()==4&&bandPass){
        ++bandClears;
        [result setViewport:viewport(next.colorAttachments[0].texture.width,next.colorAttachments[0].texture.height)];
        return result;
    }
    if(clear){
        id<MTLTexture> color=next.colorAttachments[0].texture,depth=b.texture;
        // Constant clip-space depth can use the rasterizer without launching a
        // fragment shader. Invalid clip depths keep the original implementation.
        bool fixedDepth=vertexDepthClear()&&b.clearDepth>=0.0&&b.clearDepth<=1.0;
        [result setRenderPipelineState:depthPipeline(device,color.pixelFormat,depth.pixelFormat,fixedDepth)];
        [result setDepthStencilState:annealClearDepth(device)];
        [result setViewport:(MTLViewport){0,0,double(depth.width),double(depth.height),0,1}];
        [result setScissorRect:area];[result setCullMode:MTLCullModeNone];[result setTriangleFillMode:MTLTriangleFillModeFill];
        [result setDepthBias:0 slopeScale:0 clamp:0];
        AnnealClearValues values{{0,0,0,0},float(b.clearDepth)};
        if(fixedDepth)[result setVertexBytes:&values length:sizeof(values) atIndex:0];
        else [result setFragmentBytes:&values length:sizeof(values) atIndex:0];
        [result drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];depthClears++;
    }
    return result;
}
static bool attachmentRead(id<MTLTexture> texture,MTLRenderPassDescriptor* pass){
    if(!texture)return false;auto base=root(texture);
    if(pass.depthAttachment.texture&&root(pass.depthAttachment.texture)==base)return true;
    for(int i=0;i<8;i++)if(pass.colorAttachments[i].texture&&root(pass.colorAttachments[i].texture)==base)return true;
    return false;
}
static void report(){if(mode())fprintf(stderr,"ANNEAL_PASS_FUSION mode=%d parked=%llu reused=%llu inline_depth=%llu flushed=%llu hazard_splits=%llu retained_depth=%llu clear_vertex=%d band_clears=%llu materialized=%llu\n",
    mode(),(unsigned long long)parkedCount,(unsigned long long)reused,(unsigned long long)depthClears,(unsigned long long)flushed,(unsigned long long)hazards,(unsigned long long)retainedDepth,int(vertexDepthClear()),(unsigned long long)bandClears,(unsigned long long)bandMaterializations);}
}
