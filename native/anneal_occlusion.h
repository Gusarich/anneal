#include "anneal_gpu_stages.h"
// Conservative depth-pyramid culling for the original terrain draw path.
//
// Before the main pass, the SOLID draws of nearby sections ("occluders") are rendered depth-only into
// a private texture. The pipeline is derived from vanilla's own SOLID terrain pipeline: the same
// translated vertex source, vertex descriptor, compile options, depth test, culling, winding and
// viewport, with no fragment stage. Its vertex positions are therefore the main pass's own, so every
// pixel and depth it writes is also written by the main pass. A min pyramid (reverse-Z: min = farthest)
// is built from that depth, eroded by one pixel so a coverage difference at an edge cannot matter.
// Every other section's SOLID/CUTOUT draw is then tested: its box (one block of slack for model
// elements outside the cell) is projected, and the draw is culled only when the box's nearest depth is
// strictly behind the farthest occluder depth over the whole covered rectangle (with a relative margin)
// and no box corner reaches the camera plane.
//
// Why the image is unchanged: with GREATER_EQUAL and no blending, a pixel's final colour and depth come
// from the last fragment with the maximum depth. A culled section's fragments are strictly behind depth
// that occluder fragments reach in the main pass, so they are never that fragment, whatever the draw
// order. Removing them changes no final colour or depth, and nothing drawn later sees a difference.
// Culling only zeroes the instance count of the section's existing indirect command, so every
// surviving draw keeps vanilla's order.
#pragma once
#include "anneal_compat.h"
#import <Foundation/Foundation.h>
#import <Metal/Metal.h>
#include <atomic>
#include <stdexcept>
#include <string>
#include <vector>

struct AnnealOcclusionRequest {
    int64_t reserved0, width, height;
    int64_t globals, globalsOffset, projection, projectionOffset, terrain, terrainOffset;
    int64_t sections, sectionsOffset, sectionCount, reserved12;
    int64_t indexBuffer, indexBytes;
    int64_t occluderCount, occluders;   // occluderCount x {vertexBuffer, baseVertex, indexCount, instance}
    int64_t groupCount, groups;         // groupCount x {commandsBuffer, offset, count}
    int64_t reserved19;                 // reserved request slots must be zero
};
static_assert(sizeof(AnnealOcclusionRequest)==20*8);

// The conservative box-behind-pyramid test used by occlusion_cull (section boxes). `lo`/`hi` bound terrain.vsh's `pos` (Position + (ChunkPosition - CameraBlockPos)
// + CameraOffset), `m` is ProjMat * ModelViewMat, params = {pyramid width, height, mip levels, mode}, minLevel the finest
// level built. True only when no box corner reaches the camera plane, the box's screen rectangle (one pixel of slack each
// side, clamped to the screen) is on screen, and the box's nearest depth is strictly behind the farthest occluder depth
// over that rectangle with a relative margin. The level is chosen so that at most ~10x10 texels are read.
static const char* const AnnealOcclusionTestMSL=R"MSL(
            #include <metal_stdlib>
            using namespace metal;
            bool anneal_occlusion_hidden(float3 lo,float3 hi,float4x4 m,uint4 params,uint minLevel,texture2d<float,access::read> hiz);
            inline bool anneal_occlusion_hidden(float3 lo,float3 hi,float4x4 m,uint4 params,uint minLevel,
                    texture2d<float,access::read> hiz){
                float minX=INFINITY,minY=INFINITY,maxX=-INFINITY,maxY=-INFINITY,maxZ=-INFINITY;
                for(uint c=0;c<8;c++){
                    float3 p=float3((c&1)?hi.x:lo.x,(c&2)?hi.y:lo.y,(c&4)?hi.z:lo.z);
                    float4 clip=m*float4(p,1.0);
                    if(!(clip.w>1e-3))return false;          // reaches the camera plane: keep
                    float3 ndc=clip.xyz/clip.w;
                    float y=-ndc.y;                          // the vertex shader flips Y for Metal
                    minX=min(minX,ndc.x);maxX=max(maxX,ndc.x);minY=min(minY,y);maxY=max(maxY,y);maxZ=max(maxZ,ndc.z);
                }
                float W=float(params.x),H=float(params.y);
                // Metal viewport: x = (ndc.x + 1) / 2 * W, y = (1 - ndc.y) / 2 * H (row 0 at the top).
                float px0=(minX*0.5+0.5)*W,px1=(maxX*0.5+0.5)*W,py0=(0.5-maxY*0.5)*H,py1=(0.5-minY*0.5)*H;
                if(px1<0.0||py1<0.0||px0>W||py0>H)return false; // off screen: vanilla's frustum decides
                int x0=max(int(floor(px0))-1,0),y0=max(int(floor(py0))-1,0);
                int x1=min(int(ceil(px1))+1,int(params.x)-1),y1=min(int(ceil(py1))+1,int(params.y)-1);
                if(x1<x0||y1<y0)return false;
                uint span=uint(max(x1-x0,y1-y0))+1,level=0;
                while((span>>level)>8&&level+1<params.z)level++;   // at most ~10x10 texel reads
                level=max(level,minLevel);                        // clamp to the finest available level
                uint lw=max(1u,params.x>>level),lh=max(1u,params.y>>level);
                uint tx0=min(uint(x0)>>level,lw-1),tx1=min(uint(x1)>>level,lw-1),ty0=min(uint(y0)>>level,lh-1),ty1=min(uint(y1)>>level,lh-1);
                float occ=INFINITY;
                for(uint y=ty0;y<=ty1;y++)for(uint x=tx0;x<=tx1;x++)occ=min(occ,hiz.read(uint2(x,y),level).r);
                // Reverse-Z: larger is nearer. Hidden only if the box's nearest point is strictly behind
                // the farthest occluder depth of the rectangle, with a relative margin.
                return occ>0.0&&maxZ<occ-(occ*1e-3+1e-7);
            }
)MSL";

/** The compile options of the occlusion kernels. */
static MTLCompileOptions* annealOcclusionCompileOptions(){
    MTLCompileOptions* options=[MTLCompileOptions new];
    annealSetMath(options,0,false);
    return options;
}

class AnnealOcclusion {
    id<MTLComputePipelineState> level0,down,cull;
    id<MTLTexture> depth,hiz,dummyTexture;
    id<MTLSamplerState> dummySampler;
    std::vector<id<MTLTexture>> hizLevels;
    static constexpr int RING=8;
    id<MTLBuffer> counters[RING];
    std::atomic<uint64_t> owner[RING];   // encode serial of the in-flight frame using the slot, or 0
    uint64_t serial=0;
    int ring=0;
    NSUInteger width=0,height=0;
    static id<MTLBuffer> buffer(int64_t handle){return (__bridge id<MTLBuffer>)(void*)handle;}
public:
    // Lifetime totals and the most recently completed frame (draws/quads tested and culled).
    std::atomic<uint64_t> frames{0},tested{0},culled{0},testedQuads{0},culledQuads{0},occluderDraws{0},occluderQuads{0};
    std::atomic<uint32_t> lastTested{0},lastCulled{0},lastTestedQuads{0},lastCulledQuads{0},lastOccluderDraws{0},lastOccluderQuads{0};

    AnnealOcclusion(){for(auto& o:owner)o=0;}

    void initialize(id<MTLDevice> device){
        if(cull)return;
        // Standalone-compilable (scripts/check_shaders.py): the shared test is declared here, defined in AnnealOcclusionTestMSL,
        // which goes first in the library source.
        NSString* kernels=@R"MSL(
            #include <metal_stdlib>
            using namespace metal;
            struct Globals { packed_int3 cameraBlockPos; float glintAlpha; packed_float3 cameraOffset; float gameTime; float2 screenSize; int blur; int rgss; };
            struct Terrain { float4x4 modelView; int2 textureSize; };
            struct Section { packed_int3 pos; float visibility; };
            struct Draw { uint indexCount, instanceCount, firstIndex; int baseVertex; uint baseInstance; };
            bool anneal_occlusion_hidden(float3 lo,float3 hi,float4x4 m,uint4 params,uint minLevel,texture2d<float,access::read> hiz);

            // Level 0: each texel is the farthest (minimum, reverse-Z) depth of its 3x3 neighbourhood.
            kernel void hiz_level0(depth2d<float,access::read> depth [[texture(0)]], texture2d<float,access::write> out [[texture(1)]],
                    uint2 gid [[thread_position_in_grid]]){
                uint w=depth.get_width(),h=depth.get_height();
                if(gid.x>=w||gid.y>=h)return;
                float m=INFINITY;
                for(int dy=-1;dy<=1;dy++)for(int dx=-1;dx<=1;dx++){
                    int2 c=clamp(int2(gid)+int2(dx,dy),int2(0),int2(int(w)-1,int(h)-1));
                    m=min(m,depth.read(uint2(c)));
                }
                out.write(float4(m),gid);
            }
            // Coarser levels: minimum over the 2x2 texels below (3 wide at an odd edge, so nothing is skipped).
            kernel void hiz_down(texture2d<float,access::read> src [[texture(0)]], texture2d<float,access::write> dst [[texture(1)]],
                    uint2 gid [[thread_position_in_grid]]){
                uint dw=dst.get_width(),dh=dst.get_height();
                if(gid.x>=dw||gid.y>=dh)return;
                uint sw=src.get_width(),sh=src.get_height();
                uint x0=gid.x*2,y0=gid.y*2;
                uint x1=min(x0+((gid.x==dw-1&&(sw&1))?2u:1u),sw-1),y1=min(y0+((gid.y==dh-1&&(sh&1))?2u:1u),sh-1);
                float m=INFINITY;
                for(uint y=y0;y<=y1;y++)for(uint x=x0;x<=x1;x++)m=min(m,src.read(uint2(x,y)).r);
                dst.write(float4(m),gid);
            }

            // params: width, height, mip levels, padding.
            // counters: draws tested, draws culled, quads tested, quads culled.
            kernel void occlusion_cull(device Draw* draws [[buffer(0)]], constant uint& count [[buffer(1)]],
                    device const Section* sections [[buffer(2)]],
                    constant Globals& g [[buffer(4)]], constant float4x4& proj [[buffer(5)]], constant Terrain& t [[buffer(6)]],
                    constant uint4& params [[buffer(7)]], device atomic_uint* counters [[buffer(8)]],
                    constant uint& sectionCount [[buffer(9)]],
                    texture2d<float,access::read> hiz [[texture(0)]], uint i [[thread_position_in_grid]]){
                if(i>=count)return;
                Draw d=draws[i];
                if(d.indexCount==0||d.instanceCount==0)return;
                uint inst=d.baseInstance;
                if(inst>=sectionCount)return;
                atomic_fetch_add_explicit(&counters[0],1u,memory_order_relaxed);
                atomic_fetch_add_explicit(&counters[2],d.indexCount/6u,memory_order_relaxed);
                Section s=sections[inst];
                // terrain.vsh: pos = Position + (ChunkPosition - CameraBlockPos) + CameraOffset, clip = (ProjMat * ModelViewMat) * pos
                float3 base=float3(int3(s.pos)-int3(g.cameraBlockPos))+float3(g.cameraOffset);
                // The shared test (AnnealOcclusionTestMSL): one block of slack around the 16-block cell.
                if(!anneal_occlusion_hidden(base-1.0,base+17.0,proj*t.modelView,params,0,hiz))return;
                atomic_fetch_add_explicit(&counters[1],1u,memory_order_relaxed);
                atomic_fetch_add_explicit(&counters[3],d.indexCount/6u,memory_order_relaxed);
                draws[i].instanceCount=0;
            }
        )MSL";
        NSString* source=[@(AnnealOcclusionTestMSL) stringByAppendingString:kernels];
        NSError* error=nil;
        MTLCompileOptions* options=annealOcclusionCompileOptions();
        id<MTLLibrary> library=[device newLibraryWithSource:source options:options error:&error];
        if(!library)throw std::runtime_error(std::string("Occlusion shaders: ")+(error.localizedDescription.UTF8String?:"unknown"));
        level0=[device newComputePipelineStateWithFunction:[library newFunctionWithName:@"hiz_level0"] error:&error];
        down=[device newComputePipelineStateWithFunction:[library newFunctionWithName:@"hiz_down"] error:&error];
        id<MTLComputePipelineState> cullState=[device newComputePipelineStateWithFunction:[library newFunctionWithName:@"occlusion_cull"] error:&error];
        if(!level0||!down||!cullState)throw std::runtime_error("Occlusion compute pipelines");
        for(int i=0;i<RING;i++)counters[i]=[device newBufferWithLength:16 options:MTLResourceStorageModeShared];
        // The derived vertex stage still declares vanilla's lightmap; its colour output is unused.
        MTLTextureDescriptor* t=[MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatRGBA8Unorm width:1 height:1 mipmapped:NO];
        t.usage=MTLTextureUsageShaderRead;t.storageMode=MTLStorageModeShared;
        dummyTexture=[device newTextureWithDescriptor:t];
        uint32_t white=0xFFFFFFFFu;[dummyTexture replaceRegion:MTLRegionMake2D(0,0,1,1) mipmapLevel:0 withBytes:&white bytesPerRow:4];
        dummySampler=[device newSamplerStateWithDescriptor:[MTLSamplerDescriptor new]];
        cull=cullState;
    }

    void ensureTargets(id<MTLDevice> device,NSUInteger w,NSUInteger h){
        if(depth&&w==width&&h==height)return;
        width=w;height=h;hizLevels.clear();
        MTLTextureDescriptor* d=[MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatDepth32Float width:w height:h mipmapped:NO];
        d.storageMode=MTLStorageModePrivate;d.usage=MTLTextureUsageRenderTarget|MTLTextureUsageShaderRead;
        depth=[device newTextureWithDescriptor:d];depth.label=@"Anneal occluder depth";
        MTLTextureDescriptor* z=[MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatR32Float width:w height:h mipmapped:YES];
        z.storageMode=MTLStorageModePrivate;z.usage=MTLTextureUsageShaderRead|MTLTextureUsageShaderWrite;
        hiz=[device newTextureWithDescriptor:z];hiz.label=@"Anneal occlusion pyramid";
        if(!depth||!hiz)throw std::runtime_error("Occlusion target allocation failed");
        for(NSUInteger level=0;level<hiz.mipmapLevelCount;level++)
            hizLevels.push_back([hiz newTextureViewWithPixelFormat:MTLPixelFormatR32Float textureType:MTLTextureType2D levels:NSMakeRange(level,1) slices:NSMakeRange(0,1)]);
    }

    /** The occluder depth target and the pyramid (for GPU contract probes; nil before ensureTargets). */
    id<MTLTexture> occluderDepthTexture() const {return depth;}
    id<MTLTexture> pyramidTexture() const {return hiz;}

    /** Builds every pyramid level from the occluder depth (after initialize and ensureTargets). */
    void encodePyramid(id<MTLComputeCommandEncoder> compute){
        [compute setComputePipelineState:level0];[compute setTexture:depth atIndex:0];[compute setTexture:hizLevels[0] atIndex:1];
        [compute dispatchThreads:MTLSizeMake(hizLevels[0].width,hizLevels[0].height,1) threadsPerThreadgroup:MTLSizeMake(16,16,1)];
        [compute setComputePipelineState:down];
        for(size_t level=1;level<hizLevels.size();level++){
            [compute memoryBarrierWithScope:MTLBarrierScopeTextures];
            [compute setTexture:hizLevels[level-1] atIndex:0];[compute setTexture:hizLevels[level] atIndex:1];
            [compute dispatchThreads:MTLSizeMake(hizLevels[level].width,hizLevels[level].height,1) threadsPerThreadgroup:MTLSizeMake(16,16,1)];
        }
    }

    /** Encodes the occluder pass, pyramid and culling into `command` (outside any render pass). */
    void run(id<MTLDevice> device,id<MTLCommandBuffer> command,const AnnealOcclusionRequest& r,
            id<MTLRenderPipelineState> occluderPipeline,id<MTLDepthStencilState> depthState,MTLCullMode cullMode){
        initialize(device);
        if(r.reserved0||r.reserved12||r.reserved19)throw std::runtime_error("Occlusion reserved request fields must be zero");
        if(r.width<=0||r.height<=0||r.sectionCount<=0||!occluderPipeline||!depthState)return;
        if(r.indexBytes!=2&&r.indexBytes!=4)throw std::runtime_error("Occlusion index type");
        id<MTLBuffer> globals=buffer(r.globals),projection=buffer(r.projection),terrain=buffer(r.terrain),sections=buffer(r.sections),indices=buffer(r.indexBuffer);
        if(!globals||!projection||!terrain||!sections||!indices)throw std::runtime_error("Occlusion request buffers");
        ensureTargets(device,(NSUInteger)r.width,(NSUInteger)r.height);
        int slot=ring;ring=(ring+1)%RING;
        if(owner[slot].load()!=0){
            // Older work still owns this slot (more frames in flight than the ring). Its completion
            // block keeps its own buffers alive; give this frame fresh ones.
            counters[slot]=[device newBufferWithLength:16 options:MTLResourceStorageModeShared];
        }
        id<MTLBuffer> counter=counters[slot];
        if(!counter)throw std::runtime_error("Occlusion buffer allocation failed");
        memset(counter.contents,0,16);
        uint64_t mine=++serial;owner[slot]=mine;
        MTLIndexType indexType=r.indexBytes==2?MTLIndexTypeUInt16:MTLIndexTypeUInt32;
        // 1. Occluder depth: vanilla's SOLID vertex stage and bindings (Globals 0, Projection 1,
        // TerrainUniform 2, vertices 16, sections 17, lightmap 4).
        MTLRenderPassDescriptor* pass=[MTLRenderPassDescriptor renderPassDescriptor];
        pass.depthAttachment.texture=depth;pass.depthAttachment.loadAction=MTLLoadActionClear;
        pass.depthAttachment.storeAction=MTLStoreActionStore;pass.depthAttachment.clearDepth=0.0;
        id<MTLRenderCommandEncoder> render=AnnealGpuStages::render(command,pass,"section-occlusion");
        render.label=@"Anneal occluder depth";
        [render setRenderPipelineState:occluderPipeline];[render setDepthStencilState:depthState];
        [render setCullMode:cullMode];[render setFrontFacingWinding:MTLWindingClockwise];
        [render setViewport:(MTLViewport){0,0,(double)r.width,(double)r.height,0,1}];
        [render setVertexBuffer:globals offset:(NSUInteger)r.globalsOffset atIndex:0];
        [render setVertexBuffer:projection offset:(NSUInteger)r.projectionOffset atIndex:1];
        [render setVertexBuffer:terrain offset:(NSUInteger)r.terrainOffset atIndex:2];
        [render setVertexBuffer:sections offset:(NSUInteger)r.sectionsOffset atIndex:17];
        [render setVertexTexture:dummyTexture atIndex:4];[render setVertexSamplerState:dummySampler atIndex:4];
        const int64_t* o=(const int64_t*)r.occluders;id<MTLBuffer> bound=nil;uint64_t quads=0;uint32_t draws=0;
        for(int64_t k=0;k<r.occluderCount;k++,o+=4){
            if(o[2]<=0)continue;
            id<MTLBuffer> vertices=buffer(o[0]);
            if(!vertices)throw std::runtime_error("Occluder vertex buffer");
            if(vertices!=bound){[render setVertexBuffer:vertices offset:0 atIndex:16];bound=vertices;}
            [render drawIndexedPrimitives:MTLPrimitiveTypeTriangle indexCount:(NSUInteger)o[2] indexType:indexType indexBuffer:indices
                indexBufferOffset:0 instanceCount:1 baseVertex:(NSInteger)o[1] baseInstance:(NSUInteger)o[3]];
            quads+=(uint64_t)o[2]/6;draws++;
        }
        [render endEncoding];
        // 2. Pyramid, 3. culling.
        id<MTLComputeCommandEncoder> compute=AnnealGpuStages::compute(command,"section-occlusion");
        compute.label=@"Anneal occlusion";
        encodePyramid(compute);
        [compute memoryBarrierWithScope:MTLBarrierScopeTextures];
        [compute setComputePipelineState:cull];
        [compute setBuffer:sections offset:(NSUInteger)r.sectionsOffset atIndex:2];
        [compute setBuffer:globals offset:(NSUInteger)r.globalsOffset atIndex:4];[compute setBuffer:projection offset:(NSUInteger)r.projectionOffset atIndex:5];
        [compute setBuffer:terrain offset:(NSUInteger)r.terrainOffset atIndex:6];[compute setBuffer:counter offset:0 atIndex:8];
        uint32_t params[4]={(uint32_t)r.width,(uint32_t)r.height,(uint32_t)hizLevels.size(),0};
        [compute setBytes:params length:16 atIndex:7];
        uint32_t sectionCount=(uint32_t)r.sectionCount;[compute setBytes:&sectionCount length:4 atIndex:9];
        [compute setTexture:hiz atIndex:0];
        const int64_t* gp=(const int64_t*)r.groups;
        for(int64_t k=0;k<r.groupCount;k++,gp+=3){
            uint32_t count=(uint32_t)gp[2];if(!count)continue;
            id<MTLBuffer> commands=buffer(gp[0]);
            if(!commands||gp[1]<0||(NSUInteger)gp[1]>commands.length||(NSUInteger)count>(commands.length-(NSUInteger)gp[1])/20)
                throw std::runtime_error("Occlusion command range");
            [compute setBuffer:commands offset:(NSUInteger)gp[1] atIndex:0];[compute setBytes:&count length:4 atIndex:1];
            [compute dispatchThreads:MTLSizeMake(count,1,1) threadsPerThreadgroup:MTLSizeMake(64,1,1)];
        }
        [compute endEncoding];
        AnnealOcclusion* self=this;uint64_t occluderQuadCount=quads;uint32_t occluderDrawCount=draws;
        [command addCompletedHandler:^(id<MTLCommandBuffer> done){
            (void)done;
            const uint32_t* c=(const uint32_t*)counter.contents;
            self->lastTested=c[0];self->lastCulled=c[1];self->lastTestedQuads=c[2];self->lastCulledQuads=c[3];
            self->lastOccluderDraws=occluderDrawCount;self->lastOccluderQuads=(uint32_t)occluderQuadCount;
            self->tested+=c[0];self->culled+=c[1];self->testedQuads+=c[2];self->culledQuads+=c[3];
            self->occluderDraws+=occluderDrawCount;self->occluderQuads+=occluderQuadCount;self->frames++;
            uint64_t expected=mine;self->owner[slot].compare_exchange_strong(expected,0);
        }];
    }

    void clear(){depth=nil;hiz=nil;hizLevels.clear();width=height=0;}
};
