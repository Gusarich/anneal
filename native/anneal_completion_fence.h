#pragma once
#include "anneal_bundle.h"
#import <Foundation/Foundation.h>
#import <Metal/Metal.h>
#include <algorithm>
#include <chrono>
#include <condition_variable>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <atomic>
#include <vector>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#import <QuartzCore/QuartzCore.h>

// One notification state per submission, shared by every fence referring to it.
// No timer polling, and no semaphore token that a previous waiter can consume.
struct AnnealCompletionSignal {
    std::mutex mutex;
    std::condition_variable changed;
    bool completed=false;
    std::atomic<uint64_t> callbackNs{0},gpuStartNs{0},gpuEndNs{0};
    void signal() {
        { std::lock_guard<std::mutex> lock(mutex); completed=true; }
        changed.notify_all();
    }
    bool wait(int64_t timeoutNanos) {
        std::unique_lock<std::mutex> lock(mutex);
        if(timeoutNanos<0)changed.wait(lock,[&]{return completed;});
        else if(timeoutNanos>0&&!completed) {
            auto now=std::chrono::steady_clock::now();
            auto remaining=std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::time_point::max()-now).count();
            changed.wait_until(lock,now+std::chrono::nanoseconds(std::min<int64_t>(timeoutNanos,remaining)),[&]{return completed;});
        }
        return completed;
    }
};

static bool annealEventFenceMode(){static bool on=[](){const char* v=annealDiagnosticValue("ANNEAL_COMPLETION_WAIT");return v&&strcmp(v,"event")==0;}();return on;}
static bool annealTraceFenceMode(){static bool on=annealDiagnosticValue("ANNEAL_FENCE_TRACE")!=nullptr;return on;}
static uint64_t annealFenceHostNs(){return uint64_t(CACurrentMediaTime()*1e9);}
struct AnnealFenceWaitRow {uint64_t id,begin,end;bool ready;std::shared_ptr<AnnealCompletionSignal> signal;};
static std::mutex annealFenceTraceMutex;
static std::vector<AnnealFenceWaitRow> annealFenceWaitRows;
static std::atomic<uint64_t> annealFenceNextId{0};
static void annealReportCompletionFences(){
 const char* path=annealDiagnosticValue("ANNEAL_FENCE_TRACE");if(!path)return;
 std::lock_guard<std::mutex> lock(annealFenceTraceMutex);FILE* f=fopen(path,"w");if(!f)throw std::runtime_error("Cannot write private fence trace");
 fprintf(f,"id,wait_begin_ns,wait_end_ns,callback_ns,gpu_start_ns,gpu_end_ns,ready,event_wait\n");
 for(auto& row:annealFenceWaitRows)fprintf(f,"%llu,%llu,%llu,%llu,%llu,%llu,%d,%d\n",
 (unsigned long long)row.id,(unsigned long long)row.begin,(unsigned long long)row.end,
 (unsigned long long)row.signal->callbackNs.load(),(unsigned long long)row.signal->gpuStartNs.load(),
 (unsigned long long)row.signal->gpuEndNs.load(),int(row.ready),int(annealEventFenceMode()));
 fclose(f);annealFenceWaitRows.clear();
}

@interface AnnealCompletionFence : NSObject {
@public
    id<MTLCommandBuffer> buffer;
    id<MTLSharedEvent> event;
    uint64_t eventValue,identity;
    bool eventEncoded;
    std::shared_ptr<AnnealCompletionSignal> completion;
}
@end
@implementation AnnealCompletionFence
@end

static AnnealCompletionFence* annealCreateCompletionFence(id<MTLCommandBuffer> buffer) {
    if(!buffer||buffer.status>=MTLCommandBufferStatusCommitted)
        throw std::logic_error("Completion notification must be installed before commit");
    auto fence=[AnnealCompletionFence new];fence->buffer=buffer;fence->identity=++annealFenceNextId;
    if(annealEventFenceMode()){
        // One monotonic GPU timeline per command queue; old fences retain their event.
        // Creation and encoding happen on this backend's render thread.
        static id<MTLCommandQueue> sourceQueue=nil;
        static id<MTLSharedEvent> timeline=nil;
        static uint64_t nextValue=0;
        if(sourceQueue!=buffer.commandQueue){
            sourceQueue=buffer.commandQueue;timeline=[sourceQueue.device newSharedEvent];nextValue=0;
            if(!timeline)throw std::runtime_error("Shared completion timeline unavailable");
            fprintf(stderr,"ANNEAL_EVENT_FENCE_READY finite_wait=1 callback_retirement_unchanged=1\n");
        }
        fence->event=timeline;fence->eventValue=++nextValue;
    }
    auto signal=std::make_shared<AnnealCompletionSignal>();fence->completion=signal;
    // Capture only the signal. Retaining the fence here would create a cycle
    // through the command buffer while it is still waiting for submission.
    bool trace=annealTraceFenceMode();
    [buffer addCompletedHandler:^(id<MTLCommandBuffer> done){
        if(trace){signal->gpuStartNs.store(uint64_t(done.GPUStartTime*1e9));signal->gpuEndNs.store(uint64_t(done.GPUEndTime*1e9));signal->callbackNs.store(annealFenceHostNs());}
        signal->signal();
    }];
    return fence;
}

// This must be the final encoded operation, after every render/blit/compute encoder.
static void annealFinalizeCompletionFence(AnnealCompletionFence* fence){
 if(fence&&fence->event&&!fence->eventEncoded){
  [fence->buffer encodeSignalEvent:fence->event value:fence->eventValue];fence->eventEncoded=true;
 }
}
static bool annealAwaitCompletionFence(AnnealCompletionFence* fence,int64_t timeoutNanos) {
    if(!fence||!fence->buffer)throw std::logic_error("Missing completion fence");
    auto buffer=fence->buffer;
    if(timeoutNanos!=0&&buffer.status<MTLCommandBufferStatusCommitted)
        throw std::logic_error("Blocking wait requires a submitted command buffer");
    uint64_t begin=annealTraceFenceMode()?annealFenceHostNs():0;
    bool completed=false;
    if(fence->event&&fence->eventEncoded){
        completed=fence->event.signaledValue>=fence->eventValue;
        auto start=std::chrono::steady_clock::now();
        while(!completed&&timeoutNanos!=0){
            int64_t remaining=timeoutNanos;
            if(timeoutNanos>0){
                remaining-=std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now()-start).count();
                if(remaining<=0)break;
            }
            // Bounded waits preserve timeout/error checking even if the GPU fails before signaling.
            uint64_t millis=remaining<0?100:std::min<uint64_t>(100,(uint64_t(remaining)+999999)/1000000);
            completed=[fence->event waitUntilSignaledValue:fence->eventValue timeoutMS:millis];
            if(buffer.error)break;
        }
    }else{
        if(buffer.status<MTLCommandBufferStatusCompleted&&timeoutNanos!=0)fence->completion->wait(timeoutNanos);
        completed=buffer.status==MTLCommandBufferStatusCompleted;
    }
    if(begin){uint64_t end=annealFenceHostNs();std::lock_guard<std::mutex> lock(annealFenceTraceMutex);
        if(annealFenceWaitRows.size()<262144)annealFenceWaitRows.push_back({fence->identity,begin,end,completed,fence->completion});}
    if(buffer.error)throw std::runtime_error(buffer.error.description.UTF8String ?: "Metal completion error");
    return completed;
}
