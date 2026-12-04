#pragma once
#include "anneal_bundle.h"
#import <Foundation/Foundation.h>
#import <Metal/Metal.h>
#import <QuartzCore/QuartzCore.h>
#include <atomic>
#include <stdexcept>
#include <cstdint>
#include <cstdlib>
#include <memory>
#include <vector>
#include <string>
#include <algorithm>
#include <cstdio>
#include <cstring>

// Private bounded ceiling experiment. Java's render thread is paused during
// replay, published scene allocations are immutable, and the original serial
// stays quarantined. Raw resource addresses therefore remain valid. This is
// not a playable cached renderer and does not update the camera or simulation.
@interface AnnealPacketEncoder : NSObject
@property(nonatomic,strong) MTLRenderPassDescriptor* descriptor;
@property(nonatomic,strong) NSMutableArray<NSInvocation*>* calls;
@property(nonatomic,strong) NSMutableArray* owners;
@property(nonatomic,copy) NSString* kind;
@end
@implementation AnnealPacketEncoder
@end
namespace AnnealFramePacket {
struct Packet {
 id<MTLCommandBuffer> command;
 NSMutableArray<AnnealPacketEncoder*>* encoders=[NSMutableArray new];
 uint64_t serial=0,frame=0;
 bool valid=true;
 std::string error;
 size_t calls=0,draws=0;
 id<MTLTexture> output=nil,depth=nil;
 bool sky=false,item=false,vignette=false,mesh=false;
 void reject(const char* s){if(valid){valid=false;error=s;}}
};
static std::shared_ptr<Packet> active;
static std::atomic<uint64_t> heldSerial{0};
static bool attempted=false;
static double lastCheck=0;
static const char* request(){static const char* p=annealDiagnosticValue("ANNEAL_FRAME_PACKET_REQUEST");return p;}
static bool holds(uint64_t serial){return heldSerial.load(std::memory_order_acquire)==serial;}
static void start(id<MTLCommandBuffer> cb,uint64_t frame,uint64_t serial){
 if(!request()||attempted||active)return;
 double now=CACurrentMediaTime();if(now-lastCheck<.25)return;lastCheck=now;
 FILE* f=fopen(request(),"r");if(!f)return;fclose(f);attempted=true;
 active=std::make_shared<Packet>();active->command=cb;active->frame=frame;active->serial=serial;
 heldSerial.store(serial,std::memory_order_release);
 fprintf(stderr,"ANNEAL_FRAME_PACKET capture frame=%llu serial=%llu\n",(unsigned long long)frame,(unsigned long long)serial);
}
static bool recording(id<MTLCommandBuffer> cb){return active&&active->command==cb;}
static void unsupported(id<MTLCommandBuffer> cb,const char* reason){if(recording(cb))active->reject(reason);}
static std::shared_ptr<Packet> take(id<MTLCommandBuffer> cb){
 if(!recording(cb))return {};auto result=active;active.reset();return result;
}
static void release(){heldSerial.store(0,std::memory_order_release);}
}
@interface AnnealPacketProxy : NSProxy {
@public id target;
 std::shared_ptr<AnnealFramePacket::Packet> packet;
 AnnealPacketEncoder* record;
}
@end
@implementation AnnealPacketProxy
- (NSMethodSignature*)methodSignatureForSelector:(SEL)selector{return [target methodSignatureForSelector:selector];}
- (BOOL)respondsToSelector:(SEL)selector{return [target respondsToSelector:selector];}
- (BOOL)conformsToProtocol:(Protocol*)protocol{return [target conformsToProtocol:protocol];}
- (void)forwardInvocation:(NSInvocation*)call {
 [call invokeWithTarget:target];
 if(!packet->valid)return;
 const char* ret=call.methodSignature.methodReturnType;
 if(strcmp(ret,@encode(void)))return;
 if(++packet->calls>8192){packet->reject("frame command limit");return;}
 NSString* name=NSStringFromSelector(call.selector);
 if([name hasPrefix:@"draw"]){packet->draws++;if([name hasPrefix:@"drawMesh"])packet->mesh=true;}
 if([name isEqualToString:@"setRenderPipelineState:"]){
  __unsafe_unretained id<MTLRenderPipelineState> state=nil;[call getArgument:&state atIndex:2];
  NSString* label=state.label?:@"";
  packet->sky|=[label isEqualToString:@"minecraft:pipeline/sky"];
  packet->item|=[label isEqualToString:@"minecraft:pipeline/item_cutout"];
  packet->vignette|=[label isEqualToString:@"minecraft:pipeline/vignette"];
 }
 if([name isEqualToString:@"copyFromTexture:sourceSlice:sourceLevel:sourceOrigin:sourceSize:toTexture:destinationSlice:destinationLevel:destinationOrigin:"]){
  __unsafe_unretained id<MTLTexture> dst=nil;[call getArgument:&dst atIndex:7];packet->output=dst;
 } else if([record.kind isEqualToString:@"blit"]&&![name isEqualToString:@"endEncoding"]&&
           ![name isEqualToString:@"setLabel:"]&&![name hasPrefix:@"pushDebug"]&&![name hasPrefix:@"popDebug"]){
  packet->reject("only the final texture copy is supported in this ceiling");return;
 }
 // NSInvocation retains object arguments, but arbitrary pointers need copies.
 for(NSUInteger i=2;i<call.methodSignature.numberOfArguments;i++){
  const char* t=[call.methodSignature getArgumentTypeAtIndex:i];
  while(*t&&strchr("rnNoORV",*t))++t;
  if(*t!='^'&&*t!='*')continue;
  void* ptr=nullptr;[call getArgument:&ptr atIndex:i];
  if(!ptr)continue;
  if(i==2&&([name hasPrefix:@"setVertexBytes:"]||[name hasPrefix:@"setFragmentBytes:"]||
             [name hasPrefix:@"setObjectBytes:"]||[name hasPrefix:@"setMeshBytes:"]||[name hasPrefix:@"setTileBytes:"])){
   NSUInteger length=0;[call getArgument:&length atIndex:3];
   if(length>65536){packet->reject("inline data limit");return;}
   NSData* copy=[NSData dataWithBytes:ptr length:length];[record.owners addObject:copy];
   const void* data=copy.bytes;[call setArgument:&data atIndex:i];
  }else if(i==2&&[name hasPrefix:@"useResources:"]){
   NSUInteger count=0;[call getArgument:&count atIndex:3];
   if(count>65536){packet->reject("resource list limit");return;}
   id<MTLResource> __unsafe_unretained* resources=(id<MTLResource> __unsafe_unretained*)ptr;
   for(NSUInteger j=0;j<count;j++)if(resources[j])[record.owners addObject:resources[j]];
   NSData* copy=[NSData dataWithBytes:ptr length:count*sizeof(id)];[record.owners addObject:copy];
   const void* data=copy.bytes;[call setArgument:&data atIndex:i];
   MTLResourceUsage usage;[call getArgument:&usage atIndex:4];
   if(usage&MTLResourceUsageWrite){packet->reject("shader buffer writes are outside this ceiling");return;}
  }else{
   packet->reject((std::string("unsupported pointer in ")+name.UTF8String).c_str());return;
  }
 }
 // No encoder target is retained: invocations are rebound to each new encoder.
 call.target=nil;[call retainArguments];[record.calls addObject:call];
}
@end
namespace AnnealFramePacket {
static id wrap(id<MTLCommandBuffer> cb,id encoder,MTLRenderPassDescriptor* descriptor,NSString* kind){
 if(!recording(cb)||!active->valid)return encoder;
 auto record=[AnnealPacketEncoder new];record.descriptor=[descriptor copy];record.kind=kind;
 record.calls=[NSMutableArray new];record.owners=[NSMutableArray new];[active->encoders addObject:record];
 if(descriptor.depthAttachment.texture)active->depth=descriptor.depthAttachment.texture;
 auto proxy=[AnnealPacketProxy alloc];proxy->target=encoder;proxy->packet=active;proxy->record=record;
 return proxy;
}
static id<MTLRenderCommandEncoder> render(id<MTLCommandBuffer> cb,MTLRenderPassDescriptor* descriptor,id<MTLRenderCommandEncoder> encoder){
 return (id<MTLRenderCommandEncoder>)wrap(cb,encoder,descriptor,@"render");
}
static id<MTLBlitCommandEncoder> blit(id<MTLCommandBuffer> cb,id<MTLBlitCommandEncoder> encoder){
 return (id<MTLBlitCommandEncoder>)wrap(cb,encoder,nil,@"blit");
}
static void encode(const std::shared_ptr<Packet>& p,id<MTLCommandBuffer> cb){
 for(AnnealPacketEncoder* e in p->encoders){
  id target=[e.kind isEqualToString:@"render"]?(id)[cb renderCommandEncoderWithDescriptor:e.descriptor]:(id)[cb blitCommandEncoder];
  if(!target)throw std::runtime_error("frame packet encoder unavailable");
  for(NSInvocation* call in e.calls){[call invokeWithTarget:target];call.target=nil;}
 }
}
static NSMutableDictionary<NSNumber*,id<MTLRenderPipelineState>>* depthVariants;
static void pipelinePair(id<MTLRenderPipelineState> withDepth,id<MTLRenderPipelineState> withoutDepth){
 if(!request()||!withDepth||!withoutDepth)return;
 if(!depthVariants)depthVariants=[NSMutableDictionary new];
 depthVariants[@((uintptr_t)(__bridge void*)withoutDepth)]=withDepth;
}
static id<MTLTexture> rootTexture(id<MTLTexture> texture){
 while(texture.parentTexture)texture=texture.parentTexture;return texture;
}
static void encodeFused(const std::shared_ptr<Packet>& p,id<MTLCommandBuffer> cb){
 auto first=p->encoders.firstObject;
 MTLRenderPassDescriptor* descriptor=[first.descriptor copy];
 auto color=descriptor.colorAttachments[0].texture,depth=descriptor.depthAttachment.texture;
 if(!color||!depth)throw std::runtime_error("fused packet attachments");
 id<MTLRenderCommandEncoder> encoder=nil;
 unsigned phase=0,renderCount=0;bool blitSeen=false;
 MTLViewport viewport{0,0,double(color.width),double(color.height),0,.25};
 for(AnnealPacketEncoder* e in p->encoders){
  if([e.kind isEqualToString:@"blit"]){
   if(encoder){[encoder endEncoding];encoder=nil;}blitSeen=true;
   id blit=[cb blitCommandEncoder];for(NSInvocation* call in e.calls){[call invokeWithTarget:blit];call.target=nil;}
   continue;
  }
  if(blitSeen)throw std::runtime_error("render work after output copy");
  auto d=e.descriptor;
  if(d.colorAttachments[0].texture!=color||(d.depthAttachment.texture&&d.depthAttachment.texture!=depth))
   throw std::runtime_error("fused packet different attachments");
  for(int k=1;k<8;k++)if(d.colorAttachments[k].texture)throw std::runtime_error("fused packet multiple targets");
  if(renderCount++>0){
   if(d.colorAttachments[0].loadAction!=MTLLoadActionLoad)throw std::runtime_error("fused packet color clear");
   if(d.depthAttachment.texture&&d.depthAttachment.loadAction==MTLLoadActionClear){
    if(d.depthAttachment.clearDepth!=0)throw std::runtime_error("fused packet non-reversed depth clear");
    if(++phase>2)throw std::runtime_error("fused packet depth phase count");
   }
  }
  if(!encoder)encoder=[cb renderCommandEncoderWithDescriptor:descriptor];
  bool clearing=false;
  for(NSInvocation* call in e.calls){
   NSString* selector=NSStringFromSelector(call.selector);
   if([selector isEqualToString:@"setRenderPipelineState:"]){
    __unsafe_unretained id<MTLRenderPipelineState> state=nil;[call getArgument:&state atIndex:2];
    if([state.label isEqualToString:@"Anneal fixed-function depth clear"]||[state.label isEqualToString:@"Anneal inline depth clear"]){
     clearing=true;continue;
    }
    if(clearing)throw std::runtime_error("inline clear missing its draw");
    id<MTLRenderPipelineState> replacement=depthVariants[@((uintptr_t)(__bridge void*)state)];
    [encoder setRenderPipelineState:replacement?:state];continue;
   }
   if(clearing){
    if([selector hasPrefix:@"draw"]){
     clearing=false;if(++phase>2)throw std::runtime_error("fused packet inline phase count");
     viewport.znear=.25*phase;viewport.zfar=.25*(phase+1);[encoder setViewport:viewport];
    }
    continue;
   }
   if([selector isEqualToString:@"endEncoding"])continue;
   if([selector isEqualToString:@"setViewport:"]){
    [call getArgument:&viewport atIndex:2];
    if(viewport.znear!=0||viewport.zfar!=1)throw std::runtime_error("existing nonstandard viewport depth");
    viewport.znear=.25*phase;viewport.zfar=.25*(phase+1);
    [encoder setViewport:viewport];continue;
   }
   if([selector isEqualToString:@"setDepthBias:slopeScale:clamp:"]){
    float bias=0,slope=0,clamp=0;[call getArgument:&bias atIndex:2];[call getArgument:&slope atIndex:3];[call getArgument:&clamp atIndex:4];
    if(bias||slope||clamp)throw std::runtime_error("nonzero polygon bias needs separate depth-range proof");
   }
   if(([selector hasPrefix:@"setFragmentTexture:"]||[selector hasPrefix:@"setVertexTexture:"]||[selector hasPrefix:@"setObjectTexture:"]||[selector hasPrefix:@"setMeshTexture:"])){
    __unsafe_unretained id<MTLTexture> texture=nil;[call getArgument:&texture atIndex:2];
    if(texture&&(rootTexture(texture)==rootTexture(color)||rootTexture(texture)==rootTexture(depth)))
     throw std::runtime_error("attachment sampling prevents whole-frame fusion");
   }
   [call invokeWithTarget:encoder];call.target=nil;
  }
  if(clearing)throw std::runtime_error("unterminated inline clear");
 }
 if(encoder)[encoder endEncoding];
}

static NSData* readTexture(id<MTLCommandQueue> queue,id<MTLTexture> texture){
 if(!texture||texture.sampleCount!=1||texture.textureType!=MTLTextureType2D)
  throw std::runtime_error("frame packet readback texture");
 if(texture.pixelFormat!=MTLPixelFormatRGBA8Unorm&&texture.pixelFormat!=MTLPixelFormatBGRA8Unorm&&texture.pixelFormat!=MTLPixelFormatDepth32Float)
  throw std::runtime_error("frame packet readback format");
 NSUInteger row=(texture.width*4+255)&~255ull;
 auto data=[queue.device newBufferWithLength:row*texture.height options:MTLResourceStorageModeShared];
 auto cb=[queue commandBuffer];auto blit=[cb blitCommandEncoder];
 [blit copyFromTexture:texture sourceSlice:0 sourceLevel:0 sourceOrigin:MTLOriginMake(0,0,0)
  sourceSize:MTLSizeMake(texture.width,texture.height,1) toBuffer:data destinationOffset:0 destinationBytesPerRow:row destinationBytesPerImage:row*texture.height];
 [blit endEncoding];[cb commit];[cb waitUntilCompleted];
 if(cb.error)throw std::runtime_error(cb.error.description.UTF8String);
 NSMutableData* result=[NSMutableData dataWithLength:texture.width*texture.height*4];
 for(NSUInteger y=0;y<texture.height;y++)memcpy((char*)result.mutableBytes+y*texture.width*4,(char*)data.contents+y*row,texture.width*4);
 return result;
}
static NSDictionary* diff(NSData* before,NSData* after,bool depth){
 if(before.length!=after.length)throw std::runtime_error("frame packet image extent");
 size_t pixels=before.length/4,changed=0;uint64_t histogram[256]={};unsigned max=0;
 const uint8_t* a=(const uint8_t*)before.bytes;const uint8_t* b=(const uint8_t*)after.bytes;
 for(size_t i=0;i<pixels;i++){
  unsigned d=0;for(int c=0;c<4;c++)d=std::max(d,unsigned(std::abs(int(a[i*4+c])-int(b[i*4+c]))));
  changed+=d!=0;histogram[d]++;max=std::max(max,d);
 }
 NSMutableArray* h=[NSMutableArray new];for(auto n:histogram)[h addObject:@(n)];
 return @{@ "pixels":@(pixels),@"changed_pixels":@(changed),@"max_byte_difference":@(max),@"max_byte_histogram":h,
          @"depth_bits_compared":@(depth)};
}
static double median(std::vector<double> xs){
 if(xs.empty())return 0;std::sort(xs.begin(),xs.end());return xs[xs.size()/2];
}
static void run(id<MTLCommandQueue> queue,id<MTLCommandBuffer> original,const std::shared_ptr<Packet>& p){
 if(!p)return;
 NSString* resultPath=[NSString stringWithFormat:@"%s.json",request()];
 NSMutableDictionary* report=[@{@"scope":@"Frozen whole-frame native replay ceiling; not playable FPS or input latency",
  @"frame":@(p->frame),@"serial":@(p->serial),@"encoders":@(p->encoders.count),@"calls":@(p->calls),@"draws":@(p->draws),
  @"has_sky":@(p->sky),@"has_item":@(p->item),@"has_vignette":@(p->vignette),@"has_native_terrain":@(p->mesh),
  @"began_host_seconds":@(CACurrentMediaTime())} mutableCopy];
 @try {try{
  [original waitUntilCompleted];if(original.error)throw std::runtime_error(original.error.description.UTF8String);
  if(!p->valid)throw std::runtime_error(p->error);
  if(!p->sky||!p->item||!p->vignette||!p->mesh||!p->output||!p->depth)
   throw std::runtime_error("packet does not contain the whole expected arena frame");
  AnnealPacketEncoder* first=p->encoders.firstObject;
  if(!first.descriptor||first.descriptor.colorAttachments[0].loadAction!=MTLLoadActionClear)
   throw std::runtime_error("packet does not start with the world clear");
  report[@"width"]=@(p->output.width);report[@"height"]=@(p->output.height);
  report[@"common_offscreen_copy_retained"]=@YES;report[@"pixel_format"]=@(p->output.pixelFormat);
  NSData* color=readTexture(queue,p->output);NSData* depth=readTexture(queue,p->depth);
  auto check=[queue commandBuffer];encode(p,check);[check commit];[check waitUntilCompleted];
  if(check.error)throw std::runtime_error(check.error.description.UTF8String);
  NSData* next=readTexture(queue,p->output);NSData* nextDepth=readTexture(queue,p->depth);
  report[@"color_check"]=diff(color,next,false);report[@"depth_check"]=diff(depth,nextDepth,true);
  if(![color isEqualToData:next]||![depth isEqualToData:nextDepth])
   throw std::runtime_error("frozen packet did not reproduce full color/depth exactly");
  [color writeToFile:[NSString stringWithFormat:@"%s.rgba",request()] atomically:YES];
  [next writeToFile:[NSString stringWithFormat:@"%s.replay.rgba",request()] atomically:YES];
  auto fused=[queue commandBuffer];encodeFused(p,fused);[fused commit];[fused waitUntilCompleted];
  if(fused.error)throw std::runtime_error(fused.error.description.UTF8String);
  NSData* fusedColor=readTexture(queue,p->output),*fusedDepth=readTexture(queue,p->depth);
  report[@"fused_color_check"]=diff(color,fusedColor,false);report[@"fused_depth_check"]=diff(depth,fusedDepth,true);
  report[@"fused_depth_scope"]=@"World, hand and HUD use separate depth ranges; raw depth intentionally changes. No later sampled-depth consumer in this packet.";
  [fusedColor writeToFile:[NSString stringWithFormat:@"%s.fused.rgba",request()] atomically:YES];
  NSMutableArray* modes=[NSMutableArray new];
  // Same geometry and same output copy every iteration. Batching only supplies
  // a GPU ceiling; sixteen frozen frames in one submission are not low latency.
  for(bool fusedMode:{false,true,true,false}){
   int batch=1;
   constexpr int frames=1024;
   NSMutableArray<id<MTLCommandBuffer>>* all=[NSMutableArray new];
   std::vector<double> encodeTimes;
   double begin=CACurrentMediaTime();
   for(int n=0;n<frames;n+=batch){@autoreleasepool{
    if(all.count>=3)[all[all.count-3] waitUntilCompleted];
    auto cb=[queue commandBuffer];cb.label=@"Anneal frozen whole-frame ceiling";
    double a=CACurrentMediaTime();for(int j=0;j<batch;j++){if(fusedMode)encodeFused(p,cb);else encode(p,cb);}
    [cb commit];encodeTimes.push_back((CACurrentMediaTime()-a)*1000/batch);[all addObject:cb];
   }}
   [all.lastObject waitUntilCompleted];double end=CACurrentMediaTime();
   std::vector<double> spans,intervals;double previous=0;
   for(id<MTLCommandBuffer> cb in all){
    if(cb.error)throw std::runtime_error(cb.error.description.UTF8String);
    spans.push_back((cb.GPUEndTime-cb.GPUStartTime)*1000/batch);
    if(previous)intervals.push_back((cb.GPUEndTime-previous)*1000/batch);previous=cb.GPUEndTime;
   }
   double gpuWindow=all.lastObject.GPUEndTime-all.firstObject.GPUStartTime;
   [modes addObject:@{@"variant":fusedMode?@"one-tile-depth-bands":@"original-passes",@"frames":@(frames),@"frames_per_submission":@(batch),@"inflight_submissions":@3,
     @"wall_ms_per_frame":@((end-begin)*1000/frames),@"wall_frames_per_second":@(frames/(end-begin)),
     @"gpu_window_ms_per_frame":@(gpuWindow*1000/frames),@"gpu_completion_interval_ms_median":@(median(intervals)),
     @"containing_gpu_span_ms_median":@(median(spans)),@"cpu_encoding_ms_per_frame_median":@(median(encodeTimes)),
     @"host_begin_seconds":@(begin),@"host_end_seconds":@(end)}];
  }
  report[@"modes"]=modes;report[@"success"]=@YES;
 }catch(const std::exception& e){report[@"success"]=@NO;report[@"error"]=@(e.what());}}
 @catch(NSException* e){report[@"success"]=@NO;report[@"error"]=e.reason?:@"Objective-C exception";}
 report[@"ended_host_seconds"]=@(CACurrentMediaTime());
 NSData* data=[NSJSONSerialization dataWithJSONObject:report options:NSJSONWritingPrettyPrinted error:nil];
 [data writeToFile:resultPath atomically:YES];
 fprintf(stderr,"ANNEAL_FRAME_PACKET result=%s success=%d\n",resultPath.UTF8String,[report[@"success"] boolValue]);
}
}
