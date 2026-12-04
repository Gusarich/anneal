#pragma once
#include "anneal_bundle.h"
#include <memory>
static inline void annealLiveRequire(bool ok,const char* text){if(!ok)throw std::runtime_error(text);}
struct AnnealLivePyramid {
 struct Programs {
  id<MTLDevice> device=nil;
  unsigned key=0;
  id<MTLComputePipelineState> first=nil,down=nil,fusedBase=nil,fusedSimd=nil,compare=nil;
 };
 // Only the render thread uses this cache. Size and scale affect textures,
 // not shader code. Keep the two depth-decode variants warm across worlds.
 static std::vector<Programs>& programs(){static std::vector<Programs> values;return values;}
 static void clearPrograms(){programs().clear();}
 static void prewarm(id<MTLDevice> device){
  AnnealLivePyramid ordinary(device,2,2,2,1.0f);
  AnnealLivePyramid bands(device,2,2,2,4.0f);
 }
 id<MTLDevice> dev;id<MTLTexture> texture;std::vector<id<MTLTexture>> levels;id<MTLComputePipelineState> first,down,fusedBase,fusedSimd,compare;uint32_t width,height,scale,fusedLevels=0;float depthDecode=1.0f;bool useFused=false,useSimd=false;
 AnnealLivePyramid(id<MTLDevice> d,uint32_t w,uint32_t h,uint32_t step,float decode=1.0f):dev(d),width(w/step),height(h/step),scale(step),depthDecode(decode){
  useSimd=annealBundleValue("ANNEAL_TERRAIN_SCENE_PYRAMID_SIMD")!=nullptr;
  annealLiveRequire(decode==1.0f||decode==4.0f,"pyramid depth decode");
  annealLiveRequire(w%step==0&&h%step==0,"pyramid dimensions");if(step==2)for(uint32_t k=1;k<=4;k++){uint32_t n=1u<<k;if(width%n||height%n)break;fusedLevels=k;}auto td=[MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatR32Float width:width height:height mipmapped:YES];td.storageMode=MTLStorageModePrivate;td.usage=MTLTextureUsageShaderRead|MTLTextureUsageShaderWrite;texture=[dev newTextureWithDescriptor:td];annealLiveRequire(texture!=nil,"pyramid allocation");for(NSUInteger k=0;k<texture.mipmapLevelCount;k++)levels.push_back([texture newTextureViewWithPixelFormat:MTLPixelFormatR32Float textureType:MTLTextureType2D levels:NSMakeRange(k,1) slices:NSMakeRange(0,1)]);
  unsigned key=(depthDecode==4.0f?4u:0u)|(useSimd?2u:0u);
  for(const auto& p:programs())if(p.device==dev&&p.key==key){
   first=p.first;down=p.down;fusedBase=p.fusedBase;fusedSimd=p.fusedSimd;compare=p.compare;
   return;
  }
  NSString* src=@R"MSL(
#include <metal_stdlib>
using namespace metal;
kernel void base(depth2d<float,access::read> src [[texture(0)]],texture2d<float,access::write> dst [[texture(1)]],constant uint& scale [[buffer(0)]],uint2 p [[thread_position_in_grid]]){
 if(p.x>=dst.get_width()||p.y>=dst.get_height())return;float z=INFINITY;int2 last=int2(src.get_width()-1,src.get_height()-1);
 // Full: the existing one-pixel erosion. Half: farthest of each 2x2 source block;
 // the AABB query separately expands by one base texel (two full-resolution pixels).
 int start=scale==1?-1:0,end=1;for(int y=start;y<=end;y++)for(int x=start;x<=end;x++)z=min(z,src.read(uint2(clamp(int2(p*scale)+int2(x,y),int2(0),last))));dst.write(float4(z*ANNEAL_DEPTH_DECODE),p);
}
kernel void down(texture2d<float,access::read> src [[texture(0)]],texture2d<float,access::write> dst [[texture(1)]],uint2 p [[thread_position_in_grid]]){
 uint w=dst.get_width(),h=dst.get_height();if(p.x>=w||p.y>=h)return;uint sw=src.get_width(),sh=src.get_height(),x0=p.x*2,y0=p.y*2,x1=min(x0+((p.x==w-1&&(sw&1))?2u:1u),sw-1),y1=min(y0+((p.y==h-1&&(sh&1))?2u:1u),sh-1);float z=INFINITY;for(uint y=y0;y<=y1;y++)for(uint x=x0;x<=x1;x++)z=min(z,src.read(uint2(x,y)).r);dst.write(float4(z),p);
}
// Every group owns a 16x16 base tile. Fused levels stop before an odd
// dimension; the original conservative edge-folding kernel handles the rest.
// Mips are written once, but reductions use threadgroup memory only.
kernel void fused_base(depth2d<float,access::read> src[[texture(0)]],
 texture2d<float,access::write> dst[[texture(1)]],constant uint& levels[[buffer(0)]],
 uint2 group[[threadgroup_position_in_grid]],uint2 local[[thread_position_in_threadgroup]]){
 threadgroup float tile[256];uint2 p=group*16u+local;uint lane=local.y*16u+local.x;
 float z=INFINITY;if(p.x<dst.get_width()&&p.y<dst.get_height()){
  uint2 q=p*2u;z=min(min(src.read(q),src.read(q+uint2(1,0))),min(src.read(q+uint2(0,1)),src.read(q+uint2(1,1))));z*=ANNEAL_DEPTH_DECODE;dst.write(float4(z),p,0u);
 }tile[lane]=z;threadgroup_barrier(mem_flags::mem_threadgroup);
 for(uint k=1u;k<=levels;k++){
  uint step=1u<<(k-1u),mask=(1u<<k)-1u;
  if((local.x&mask)==0u&&(local.y&mask)==0u){float v=min(min(tile[lane],tile[lane+step]),min(tile[lane+step*16u],tile[lane+step*17u]));tile[lane]=v;uint2 q=p>>k;if(q.x<dst.get_width(k)&&q.y<dst.get_height(k))dst.write(float4(v),q,k);}
  threadgroup_barrier(mem_flags::mem_threadgroup);
 }
}

// Morton lane order keeps the first two 2x2 reductions inside each SIMD group.
// Only the final 8x8/16x16 reductions need one threadgroup barrier.
kernel void fused_simd(depth2d<float,access::read> src[[texture(0)]],
 texture2d<float,access::write> dst[[texture(1)]],constant uint& levels[[buffer(0)]],
 uint2 group[[threadgroup_position_in_grid]],uint lane[[thread_index_in_threadgroup]]){
 uint2 local=uint2((lane&1u)|((lane>>1u)&2u)|((lane>>2u)&4u)|((lane>>3u)&8u),
                  ((lane>>1u)&1u)|((lane>>2u)&2u)|((lane>>3u)&4u)|((lane>>4u)&8u));
 uint2 p=group*16u+local;float z=INFINITY;
 if(p.x<dst.get_width()&&p.y<dst.get_height()){
  uint2 q=p*2u;
  z=min(min(src.read(q),src.read(q+uint2(1,0))),min(src.read(q+uint2(0,1)),src.read(q+uint2(1,1))));
  z*=ANNEAL_DEPTH_DECODE;dst.write(float4(z),p,0u);
 }
 z=min(z,simd_shuffle_xor(z,1u));z=min(z,simd_shuffle_xor(z,2u));
 if((lane&3u)==0u){uint2 q=p>>1u;if(q.x<dst.get_width(1u)&&q.y<dst.get_height(1u))dst.write(float4(z),q,1u);}
 if(levels==1u)return;
 z=min(z,simd_shuffle_xor(z,4u));z=min(z,simd_shuffle_xor(z,8u));
 if((lane&15u)==0u){uint2 q=p>>2u;if(q.x<dst.get_width(2u)&&q.y<dst.get_height(2u))dst.write(float4(z),q,2u);}
 if(levels==2u)return;
 z=min(z,simd_shuffle_xor(z,16u));threadgroup float blocks[8];
 if((lane&31u)==0u)blocks[lane>>5u]=z;
 threadgroup_barrier(mem_flags::mem_threadgroup);
 if((lane&63u)==0u){uint2 q=p>>3u;float v=min(blocks[lane>>5u],blocks[(lane>>5u)+1u]);
  if(q.x<dst.get_width(3u)&&q.y<dst.get_height(3u))dst.write(float4(v),q,3u);}
 if(levels==4u&&lane==0u){float v=INFINITY;for(uint i=0u;i<8u;i++)v=min(v,blocks[i]);
  uint2 q=p>>4u;if(q.x<dst.get_width(4u)&&q.y<dst.get_height(4u))dst.write(float4(v),q,4u);}
}

kernel void compare_pyramid(texture2d<float,access::read> a[[texture(0)]],texture2d<float,access::read> b[[texture(1)]],
 device atomic_uint* counts[[buffer(0)]],constant uint& level[[buffer(1)]],uint2 p[[thread_position_in_grid]]){
 if(p.x<a.get_width(level)&&p.y<a.get_height(level)&&as_type<uint>(a.read(p,level).r)!=as_type<uint>(b.read(p,level).r))atomic_fetch_add_explicit(counts+level,1u,memory_order_relaxed);
}
)MSL";
  src=[NSString stringWithFormat:@"#define ANNEAL_DEPTH_DECODE %.1ff\n%@",double(depthDecode),src];
  NSError* e=nil;auto lib=[dev newLibraryWithSource:src options:annealOcclusionCompileOptions() error:&e];if(!lib)throw std::runtime_error(e.description.UTF8String);first=[dev newComputePipelineStateWithFunction:[lib newFunctionWithName:@"base"] error:&e];down=[dev newComputePipelineStateWithFunction:[lib newFunctionWithName:@"down"] error:&e];fusedBase=[dev newComputePipelineStateWithFunction:[lib newFunctionWithName:@"fused_base"] error:&e];if(useSimd){fusedSimd=[dev newComputePipelineStateWithFunction:[lib newFunctionWithName:@"fused_simd"] error:&e];annealLiveRequire(fusedSimd!=nil&&fusedSimd.threadExecutionWidth==32,"SIMD pyramid requires32-wide SIMD");fprintf(stderr,"ANNEAL_PYRAMID_SIMD enabled=1 exact_min_reduction=1 group_threads=256 barriers=1\n");}compare=[dev newComputePipelineStateWithFunction:[lib newFunctionWithName:@"compare_pyramid"] error:&e];annealLiveRequire(first&&down&&fusedBase&&compare,"pyramid pipelines");
  programs().push_back({dev,key,first,down,fusedBase,fusedSimd,compare});
 }
 void encode(id<MTLComputeCommandEncoder> e,id<MTLTexture> depth){if(useFused&&scale==2&&fusedLevels){[e setComputePipelineState:useSimd?fusedSimd:fusedBase];[e setTexture:depth atIndex:0];[e setTexture:texture atIndex:1];[e setBytes:&fusedLevels length:4 atIndex:0];[e dispatchThreadgroups:MTLSizeMake((width+15)/16,(height+15)/16,1) threadsPerThreadgroup:useSimd?MTLSizeMake(256,1,1):MTLSizeMake(16,16,1)];}else{[e setComputePipelineState:first];[e setTexture:depth atIndex:0];[e setTexture:levels[0] atIndex:1];[e setBytes:&scale length:4 atIndex:0];[e dispatchThreads:MTLSizeMake(width,height,1) threadsPerThreadgroup:MTLSizeMake(16,16,1)];}encodeRemaining(e,(useFused&&scale==2&&fusedLevels)?fusedLevels+1:1);}
 void encodeRemaining(id<MTLComputeCommandEncoder> e,size_t start){[e setComputePipelineState:down];for(size_t k=start;k<levels.size();k++){[e memoryBarrierWithScope:MTLBarrierScopeTextures];[e setTexture:levels[k-1] atIndex:0];[e setTexture:levels[k] atIndex:1];[e dispatchThreads:MTLSizeMake(levels[k].width,levels[k].height,1) threadsPerThreadgroup:MTLSizeMake(16,16,1)];}}

};
