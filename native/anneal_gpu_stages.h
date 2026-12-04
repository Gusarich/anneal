#pragma once
#include "anneal_bundle.h"
#import <Foundation/Foundation.h>
#import <Metal/Metal.h>
#import <QuartzCore/QuartzCore.h>
#include <memory>
#include <vector>
#include <string>
#include <map>
#include <mutex>
#include <cstdio>
#include <cstdlib>
#include <stdexcept>
#if ANNEAL_DEVELOPMENT
#include "anneal_frame_packet.h"

// Private attribution only. One sampled command buffer in 128 game submissions.
// GPU counter timestamps are calibrated against Metal's paired CPU/GPU clocks.
// Stage durations overlap: callers must take interval unions, never add them as frame cost.
namespace AnnealGpuStages {
struct Stage {std::string name,kind;NSUInteger first,count;std::vector<std::string> pipelines;};
struct Batch {
    id<MTLCounterSampleBuffer> samples;
    uint64_t frame,serial,hostBegin;
    MTLTimestamp cpuBegin=0,gpuBegin=0;
    NSUInteger next=0;
    std::vector<Stage> stages;
    std::map<uintptr_t,size_t> encoders;
};
static std::shared_ptr<Batch> active;
static id<MTLCommandBuffer> activeCommand;
static std::mutex outputMutex;
static uint64_t selected=0;
static const char* path(){static const char* p=annealDiagnosticValue("ANNEAL_GPU_STAGE_TRACE");return p;}
static uint64_t hostNs(){return uint64_t(CACurrentMediaTime()*1e9);}
static void start(id<MTLCommandBuffer> cb,uint64_t frame,uint64_t serial){
    if(!path())return;
    active.reset();activeCommand=nil;
    if(frame<256||frame%128!=0||selected>=1024)return;
    auto dev=cb.device;
    if(![dev supportsCounterSampling:MTLCounterSamplingPointAtStageBoundary])throw std::runtime_error("GPU stage counters unsupported");
    id<MTLCounterSet> set=nil;for(id<MTLCounterSet> s in dev.counterSets)if([s.name isEqualToString:MTLCommonCounterSetTimestamp])set=s;
    if(!set)throw std::runtime_error("GPU timestamp counter set unavailable");
    auto d=[MTLCounterSampleBufferDescriptor new];d.counterSet=set;d.storageMode=MTLStorageModeShared;d.sampleCount=1024;
    NSError* error=nil;auto samples=[dev newCounterSampleBufferWithDescriptor:d error:&error];
    if(!samples)throw std::runtime_error(error.description.UTF8String ?: "GPU sample allocation failed");
    auto b=std::make_shared<Batch>();b->samples=samples;b->frame=frame;b->serial=serial;b->hostBegin=hostNs();
    [dev sampleTimestamps:&b->cpuBegin gpuTimestamp:&b->gpuBegin];
    active=b;activeCommand=cb;selected++;
    [cb addCompletedHandler:^(id<MTLCommandBuffer> done){
      @autoreleasepool { @try {
        MTLTimestamp cpuEnd=0,gpuEnd=0;[done.device sampleTimestamps:&cpuEnd gpuTimestamp:&gpuEnd];
        NSData* data=[b->samples resolveCounterRange:NSMakeRange(0,b->next)];
        bool valid=cpuEnd>b->cpuBegin&&gpuEnd>b->gpuBegin&&data.length==b->next*sizeof(MTLCounterResultTimestamp);
        double scale=valid?double(cpuEnd-b->cpuBegin)/double(gpuEnd-b->gpuBegin):0;
        auto values=(const MTLCounterResultTimestamp*)data.bytes;NSMutableArray* stages=[NSMutableArray new];
        for(auto& s:b->stages){
          NSMutableArray* raw=[NSMutableArray new];NSMutableArray* host=[NSMutableArray new];
          bool stageValid=valid;
          for(NSUInteger i=0;i<s.count;i++){
            uint64_t v=valid?values[s.first+i].timestamp:0;
            stageValid=stageValid&&v!=0&&v!=MTLCounterErrorValue;
            [raw addObject:@(v)];
            [host addObject:@(valid?double(b->cpuBegin)+(double(v)-double(b->gpuBegin))*scale:0)];
          }
          NSMutableArray* names=[NSMutableArray new];for(auto& p:s.pipelines)[names addObject:@(p.c_str())];
          [stages addObject:@{@"name":@(s.name.c_str()),@"kind":@(s.kind.c_str()),@"raw_gpu_ticks":raw,@"cpu_ns":host,@"valid":@(stageValid),@"bound_pipelines":names}];
        }
        NSDictionary* row=@{@"frame":@(b->frame),@"serial":@(b->serial),@"host_begin_ns":@(b->hostBegin),
          @"callback_ns":@(hostNs()),@"cb_gpu_start_ns":@(uint64_t(done.GPUStartTime*1e9)),@"cb_gpu_end_ns":@(uint64_t(done.GPUEndTime*1e9)),
          @"cpu_begin":@(b->cpuBegin),@"gpu_begin":@(b->gpuBegin),@"cpu_end":@(cpuEnd),@"gpu_end":@(gpuEnd),
          @"ns_per_gpu_tick":@(scale),@"valid":@(valid&&!done.error),@"stages":stages};
        NSData* json=[NSJSONSerialization dataWithJSONObject:row options:0 error:nil];
        std::lock_guard<std::mutex> lock(outputMutex);FILE* f=fopen(path(),"a");
        if(f){fwrite(json.bytes,1,json.length,f);fputc('\n',f);fclose(f);}
      } @catch(NSException* e) {fprintf(stderr,"ANNEAL_GPU_STAGE_TRACE_ERROR %s\n",e.reason.UTF8String);} }
    }];
}
static bool records(id<MTLCommandBuffer> cb){return active&&activeCommand==cb;}
static NSUInteger reserve(const char* name,const char* kind,NSUInteger count){
    auto first=active->next;if(first+count>1024)throw std::runtime_error("GPU stage sample overflow");
    active->next+=count;active->stages.push_back({name,kind,first,count,{}});return first;
}
static id<MTLRenderCommandEncoder> render(id<MTLCommandBuffer> cb,MTLRenderPassDescriptor* descriptor,const char* name){
    if(!records(cb))return AnnealFramePacket::render(cb,descriptor,[cb renderCommandEncoderWithDescriptor:descriptor]);
    MTLRenderPassDescriptor* d=[descriptor copy];auto a=d.sampleBufferAttachments[0];auto first=reserve(name,"render",4);
    a.sampleBuffer=active->samples;a.startOfVertexSampleIndex=first;a.endOfVertexSampleIndex=first+1;
    a.startOfFragmentSampleIndex=first+2;a.endOfFragmentSampleIndex=first+3;
    auto e=AnnealFramePacket::render(cb,d,[cb renderCommandEncoderWithDescriptor:d]);active->encoders[(uintptr_t)(__bridge void*)e]=active->stages.size()-1;return e;
}
static id<MTLComputeCommandEncoder> compute(id<MTLCommandBuffer> cb,const char* name){
    AnnealFramePacket::unsupported(cb,"compute work in captured frame");
    if(!records(cb))return [cb computeCommandEncoder];
    auto d=[MTLComputePassDescriptor computePassDescriptor];auto a=d.sampleBufferAttachments[0];auto first=reserve(name,"compute",2);
    a.sampleBuffer=active->samples;a.startOfEncoderSampleIndex=first;a.endOfEncoderSampleIndex=first+1;
    return [cb computeCommandEncoderWithDescriptor:d];
}
static id<MTLBlitCommandEncoder> blit(id<MTLCommandBuffer> cb,const char* name){
    if(!records(cb))return AnnealFramePacket::blit(cb,[cb blitCommandEncoder]);
    auto d=[MTLBlitPassDescriptor blitPassDescriptor];auto a=d.sampleBufferAttachments[0];auto first=reserve(name,"blit",2);
    a.sampleBuffer=active->samples;a.startOfEncoderSampleIndex=first;a.endOfEncoderSampleIndex=first+1;
    return AnnealFramePacket::blit(cb,[cb blitCommandEncoderWithDescriptor:d]);
}
static void pipeline(id<MTLRenderCommandEncoder> encoder,NSString* name){
    if(!active||!name)return;
    auto it=active->encoders.find((uintptr_t)(__bridge void*)encoder);if(it==active->encoders.end())return;
    auto& p=active->stages[it->second].pipelines;std::string s=name.UTF8String;
    for(auto& old:p)if(old==s)return;p.push_back(s);
}
}

#else
// Player builds use Metal encoders directly. Counter sampling and frame
// replay implementations are not compiled into the shipped library.
namespace AnnealGpuStages {
static constexpr const char* path(){return nullptr;}
static void start(id<MTLCommandBuffer>,uint64_t,uint64_t){}
static id<MTLRenderCommandEncoder> render(id<MTLCommandBuffer> cb,MTLRenderPassDescriptor* d,const char*){
    return [cb renderCommandEncoderWithDescriptor:d];
}
static id<MTLComputeCommandEncoder> compute(id<MTLCommandBuffer> cb,const char*){
    return [cb computeCommandEncoder];
}
static id<MTLBlitCommandEncoder> blit(id<MTLCommandBuffer> cb,const char*){
    return [cb blitCommandEncoder];
}
static void pipeline(id<MTLRenderCommandEncoder>,NSString*){}
}
#endif
