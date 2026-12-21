#include "anneal_gpu_stages.h"
#pragma once
#import <Metal/Metal.h>
#include <simd/simd.h>
#include <algorithm>
#include <stdexcept>
#include "anneal_shader_policy.h"

struct AnnealClearValues {simd_float4 color;float depth;};
static NSMutableDictionary<NSString*,id<MTLRenderPipelineState>>* annealClearPipelines;
static id<MTLDepthStencilState> annealClearDepthState;
static id<MTLDepthStencilState> annealClearStencilState;
static id<MTLLibrary> annealClearLibrary;   // compiled once (it used to compile again for every format pair)
static MTLScissorRect annealClipRect(int64_t x,int64_t y,int64_t width,int64_t height,NSUInteger targetWidth,NSUInteger targetHeight){
    int64_t x0=std::clamp<int64_t>(x,0,targetWidth),y0=std::clamp<int64_t>(y,0,targetHeight);
    int64_t x1=std::clamp<int64_t>(x+std::max<int64_t>(0,width),0,targetWidth),y1=std::clamp<int64_t>(y+std::max<int64_t>(0,height),0,targetHeight);
    return MTLScissorRect{(NSUInteger)x0,(NSUInteger)y0,(NSUInteger)std::max<int64_t>(0,x1-x0),(NSUInteger)std::max<int64_t>(0,y1-y0)};
}
static id<MTLLibrary> annealClearShaders(id<MTLDevice> device){
    if(annealClearLibrary)return annealClearLibrary;
    NSString* source=@R"MSL(
        #include <metal_stdlib>
        using namespace metal;
        struct Values {float4 color;float depth;};
        struct Both {float4 color [[color(0)]];float depth [[depth(any)]];};
        struct Depth {float depth [[depth(any)]];};
        vertex float4 clear_vertex(uint i [[vertex_id]]){return float4(float2((i<<1)&2,i&2)*2-1,0,1);}
        vertex float4 clear_depth_vertex(uint i [[vertex_id]],constant Values& v [[buffer(0)]]){
            return float4(float2((i<<1)&2,i&2)*2-1,v.depth,1);
        }
        fragment float4 clear_color(constant Values& v [[buffer(0)]]){return v.color;}
        fragment Depth clear_depth(constant Values& v [[buffer(0)]]){return {v.depth};}
        fragment Both clear_both(constant Values& v [[buffer(0)]]){return {v.color,v.depth};}
    )MSL";
    NSError* error=nil;annealClearLibrary=annealReferenceLibrary(device,source,&error);
    if(!annealClearLibrary)throw std::runtime_error(error.description.UTF8String);
    return annealClearLibrary;
}
/** The scoped clear pipeline for one colour attachment and/or depth. */
static id<MTLRenderPipelineState> annealClearPipeline(id<MTLDevice> device,MTLPixelFormat color,MTLPixelFormat depth,NSString* key){
    id<MTLLibrary> library=annealClearShaders(device);
    bool hasColor=color!=MTLPixelFormatInvalid,hasDepth=depth!=MTLPixelFormatInvalid;
    auto descriptor=[MTLRenderPipelineDescriptor new];descriptor.label=@"Anneal scoped clear";
    descriptor.vertexFunction=[library newFunctionWithName:@"clear_vertex"];
    descriptor.fragmentFunction=[library newFunctionWithName:hasColor?(hasDepth?@"clear_both":@"clear_color"):@"clear_depth"];
    if(hasColor)descriptor.colorAttachments[0].pixelFormat=color;
    if(hasDepth)descriptor.depthAttachmentPixelFormat=depth;
    NSError* error=nil;
    id<MTLRenderPipelineState> pipeline=[device newRenderPipelineStateWithDescriptor:descriptor error:&error];
    if(!pipeline)throw std::runtime_error(error.description.UTF8String);
    if(!annealClearPipelines)annealClearPipelines=[NSMutableDictionary new];
    annealClearPipelines[key]=pipeline;
    return pipeline;
}
static id<MTLDepthStencilState> annealClearDepth(id<MTLDevice> device){
    if(!annealClearDepthState){
        auto state=[MTLDepthStencilDescriptor new];state.depthCompareFunction=MTLCompareFunctionAlways;state.depthWriteEnabled=YES;
        annealClearDepthState=[device newDepthStencilStateWithDescriptor:state];
        if(!annealClearDepthState)throw std::runtime_error("Clear depth state creation failed");
    }
    return annealClearDepthState;
}
static id<MTLDepthStencilState> annealClearStencil(id<MTLDevice> device){
    if(!annealClearStencilState){
        auto stencil=[MTLStencilDescriptor new];
        stencil.stencilCompareFunction=MTLCompareFunctionAlways;
        stencil.stencilFailureOperation=MTLStencilOperationReplace;
        stencil.depthFailureOperation=MTLStencilOperationReplace;
        stencil.depthStencilPassOperation=MTLStencilOperationReplace;
        stencil.readMask=0xFF;stencil.writeMask=0xFF;
        auto state=[MTLDepthStencilDescriptor new];
        state.depthCompareFunction=MTLCompareFunctionAlways;
        state.depthWriteEnabled=NO;
        state.frontFaceStencil=stencil;
        state.backFaceStencil=stencil;
        annealClearStencilState=[device newDepthStencilStateWithDescriptor:state];
        if(!annealClearStencilState)throw std::runtime_error("Clear stencil state creation failed");
    }
    return annealClearStencilState;
}
static id<MTLRenderPipelineState> annealClearStencilPipeline(id<MTLDevice> device,MTLPixelFormat stencil,NSString* key){
    id<MTLLibrary> library=annealClearShaders(device);
    auto descriptor=[MTLRenderPipelineDescriptor new];descriptor.label=@"Anneal scoped stencil clear";
    descriptor.vertexFunction=[library newFunctionWithName:@"clear_vertex"];
    descriptor.fragmentFunction=nil;
    descriptor.stencilAttachmentPixelFormat=stencil;
    NSError* error=nil;
    id<MTLRenderPipelineState> pipeline=[device newRenderPipelineStateWithDescriptor:descriptor error:&error];
    if(!pipeline)throw std::runtime_error(error.description.UTF8String);
    if(!annealClearPipelines)annealClearPipelines=[NSMutableDictionary new];
    annealClearPipelines[key]=pipeline;
    return pipeline;
}
static void annealScopedClearStencil(id<MTLDevice> device,id<MTLCommandBuffer> command,id<MTLTexture> stencil,
        MTLScissorRect rect,uint32_t value){
    if(!stencil)throw std::runtime_error("No stencil clear target");
    if(rect.width==0||rect.height==0)return;
    NSString* key=[NSString stringWithFormat:@"stencil/%lu",(unsigned long)stencil.pixelFormat];
    if(!annealClearPipelines)annealClearPipelines=[NSMutableDictionary new];
    id<MTLRenderPipelineState> pipeline=annealClearPipelines[key];
    if(!pipeline)pipeline=annealClearStencilPipeline(device,stencil.pixelFormat,key);
    auto pass=[MTLRenderPassDescriptor renderPassDescriptor];
    pass.stencilAttachment.texture=stencil;
    pass.stencilAttachment.loadAction=MTLLoadActionLoad;
    pass.stencilAttachment.storeAction=MTLStoreActionStore;
    auto encoder=AnnealGpuStages::render(command,pass,"scoped-stencil-clear");
    [encoder setRenderPipelineState:pipeline];
    [encoder setDepthStencilState:annealClearStencil(device)];
    [encoder setStencilReferenceValue:value&0xFFu];
    [encoder setViewport:(MTLViewport){0,0,(double)stencil.width,(double)stencil.height,0,1}];
    [encoder setScissorRect:rect];
    [encoder drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];
    [encoder endEncoding];
}
/** Startup: the clear shaders and the pipelines for the game's usual target formats. */
static void annealScopedClearPrewarm(id<MTLDevice> device){
    MTLPixelFormat colors[]={MTLPixelFormatInvalid,MTLPixelFormatRGBA8Unorm,MTLPixelFormatBGRA8Unorm,MTLPixelFormatRGBA16Float};
    MTLPixelFormat depths[]={MTLPixelFormatInvalid,MTLPixelFormatDepth32Float};
    for(MTLPixelFormat c:colors)for(MTLPixelFormat d:depths){
        if(c==MTLPixelFormatInvalid&&d==MTLPixelFormatInvalid)continue;
        NSString* key=[NSString stringWithFormat:@"%lu/%lu",(unsigned long)c,(unsigned long)d];
        if(!(annealClearPipelines&&annealClearPipelines[key]))annealClearPipeline(device,c,d,key);
    }
    annealClearDepth(device);
}
static void annealScopedClear(id<MTLDevice> device,id<MTLCommandBuffer> command,id<MTLTexture> color,id<MTLTexture> depth,
        MTLScissorRect rect,simd_float4 rgba,float z){
    if(!color&&!depth)throw std::runtime_error("No clear target");
    if(rect.width==0||rect.height==0)return;
    if(color&&depth&&(color.width!=depth.width||color.height!=depth.height))throw std::runtime_error("Clear target size mismatch");
    NSString* key=[NSString stringWithFormat:@"%lu/%lu",(unsigned long)(color?color.pixelFormat:MTLPixelFormatInvalid),(unsigned long)(depth?depth.pixelFormat:MTLPixelFormatInvalid)];
    if(!annealClearPipelines)annealClearPipelines=[NSMutableDictionary new];
    id<MTLRenderPipelineState> pipeline=annealClearPipelines[key];
    if(!pipeline)pipeline=annealClearPipeline(device,color?color.pixelFormat:MTLPixelFormatInvalid,depth?depth.pixelFormat:MTLPixelFormatInvalid,key);
    auto pass=[MTLRenderPassDescriptor renderPassDescriptor];
    if(color){pass.colorAttachments[0].texture=color;pass.colorAttachments[0].loadAction=MTLLoadActionLoad;pass.colorAttachments[0].storeAction=MTLStoreActionStore;}
    if(depth){pass.depthAttachment.texture=depth;pass.depthAttachment.loadAction=MTLLoadActionLoad;pass.depthAttachment.storeAction=MTLStoreActionStore;}
    auto encoder=AnnealGpuStages::render(command,pass,"scoped-clear");
    [encoder setRenderPipelineState:pipeline];id<MTLTexture> target=color?:depth;
    [encoder setViewport:(MTLViewport){0,0,(double)target.width,(double)target.height,0,1}];[encoder setScissorRect:rect];
    if(depth)[encoder setDepthStencilState:annealClearDepth(device)];
    AnnealClearValues values{rgba,z};[encoder setFragmentBytes:&values length:sizeof(values) atIndex:0];
    [encoder drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];[encoder endEncoding];
}
