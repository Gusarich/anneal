// Automatic GPU keep-warm uses a separate command queue and private buffer.
// It does not read or write game resources.
//
// A worker targets a 20 us dispatch every 1000 us, with at most two submissions
// in flight. Busy ticks are skipped, and work pauses after 500 ms without a
// presented frame. The power/display policy decides whether it is enabled.
// Work length adapts from measured GPU time; each adjustment is limited to 2x.
// The worker starts on first enable and parks when disabled.
#pragma once
#import <Metal/Metal.h>
#include <algorithm>
#include <atomic>
#include <condition_variable>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <mutex>
#include <pthread.h>
#include <pthread/qos.h>
#include <time.h>
#include <IOKit/ps/IOPowerSources.h>
#include <IOKit/ps/IOPSKeys.h>
#include "anneal_keep_warm_policy.h"
#include "anneal_worker_start.h"

enum AnnealKeepWarmStat {
    kWarmEnabled, kWarmPeriodUs, kWarmWorkUs, kWarmSubmitted, kWarmCompleted, kWarmSkippedBusy, kWarmSkippedIdle,
    kWarmGpuNs, kWarmIterations, kWarmLateTicks, kWarmErrors, kWarmAutoMode, kWarmAutoBlocked, kWarmOnAc, kWarmDisplayHz,
    kWarmUncapped, kWarmAvoid, kWarmAvoidShifts,
    // Keep all 24 ABI slots (GpuKeepWarm.SCALARS mirrors this order). Avoid, AvoidShifts, Robust, PeakIterations
    // and Inflated are reserved zeros. LastSubmitNs is CLOCK_UPTIME_RAW ns (System.nanoTime domain), MinIterations
    // is the fewest iterations submitted after the first 1,000 dispatches (0 before), and FloorHits counts floor bounds.
    kWarmRobust, kWarmLastSubmitNs, kWarmMinIterations, kWarmPeakIterations, kWarmInflated, kWarmFloorHits,
    kWarmStatCount
};

struct AnnealGpuKeepWarm {
    AnnealWorkerStart startup;
    std::atomic<bool>& enabled=startup.enabled;
    static constexpr int kPeriodUs = 1000, kWorkUs = 20;
    std::atomic<int64_t> lastPresentNs{0};
    // Auto mode (gpu_keep_warm_auto): warm only on AC power, on a display of at least kAutoMinHz, outside uncapped preview.
    // The power gate avoids spending battery energy on keep-warm dispatches.
    static constexpr int kAutoMinHz = 200;
    std::atomic<bool>& autoMode=startup.automatic;
    std::atomic<bool> onAc{true}, uncapped{false};
    std::atomic<int> displayHz{0};
    std::atomic<int64_t> autoBlocked{0};
    int64_t lastPowerCheckNs = 0;
    std::atomic<int64_t> submitted{0}, completed{0}, skippedBusy{0}, skippedIdle{0}, gpuNs{0}, lateTicks{0}, errors{0};
    std::atomic<uint32_t> iterations{256};
    // Two completion handlers may update the current iteration count on different threads.
    std::mutex calMutex;
    std::atomic<int64_t> lastSubmitNs{0}, floorHits{0};
    std::atomic<uint32_t> minIterations{UINT32_MAX};
    std::mutex& m=startup.mutex;
    std::condition_variable cv;
    std::atomic<bool>& startedFlag=startup.ready;
    std::atomic<int64_t> threadAttributeCleanupErrors{0};
    id<MTLDevice> device = nil;
    id<MTLCommandQueue> queue = nil;
    id<MTLComputePipelineState> pipeline = nil;
    id<MTLBuffer> sink = nil;

    static int64_t nowNs() { return (int64_t)clock_gettime_nsec_np(CLOCK_UPTIME_RAW); }

    // Called once per presented frame (render or present thread). Starts the worker on the first frame after it was enabled
    // before the Metal device existed (launch options are applied before device creation).
    void notePresent(id<MTLDevice> dev) {
        lastPresentNs.store(nowNs(), std::memory_order_relaxed);
        if (enabled.load(std::memory_order_relaxed) && !startedFlag.load(std::memory_order_acquire)) start(dev);
    }

    // Returns 1 when applied. Without a device yet, the worker starts with the first presented frame (notePresent).
    // Returns 0 when the kernel or worker could not start; the option then stays off natively.
    int configure(id<MTLDevice> dev, bool on,bool automatic) {
        int ok=startup.configure(on,automatic,dev!=nil,[&]{device=dev;return build();},
            [this]{return launch();},[this]{clearCandidate();},[this](int kind,int code) noexcept{failed(kind,code);});
        cv.notify_all();
        return ok;
    }

    int start(id<MTLDevice> dev) {
        return startup.ensure(dev!=nil,[&]{device=dev;return build();},[this]{return launch();},
            [this]{clearCandidate();},[this](int kind,int code) noexcept{failed(kind,code);});
    }
    void clearCandidate(){device=nil;queue=nil;pipeline=nil;sink=nil;}
    void failed(int kind,int code) noexcept{
        errors.fetch_add(1);
        fprintf(stderr,"Anneal GPU keep-warm startup failed: kind=%d system_error=%d; worker not started\n",kind,code);
        if(startup.firstCause)try{std::rethrow_exception(startup.firstCause);}
            catch(const std::exception& error){fprintf(stderr,"Anneal GPU keep-warm startup cause: %.1024s\n",error.what());}
            catch(...){fprintf(stderr,"Anneal GPU keep-warm startup cause is not a standard exception\n");}
        if(startup.cleanupCause)fprintf(stderr,"Anneal GPU keep-warm candidate cleanup also failed\n");
    }
    static void* workerEntry(void* value){
        auto* self=static_cast<AnnealGpuKeepWarm*>(value);
        {std::lock_guard<std::mutex> lock(self->m);}
        self->loop();return nullptr;
    }
    int launch(){
        auto result=annealCreateDetachedThread(workerEntry,this);
        if(result.cleanupError){
            threadAttributeCleanupErrors.fetch_add(1);
            fprintf(stderr,"Anneal GPU keep-warm thread attribute cleanup failed: system_error=%d created=%d\n",result.cleanupError,result.created?1:0);
        }
        return result.created?0:result.error;
    }
    static void buildFailure(const char* stage,NSError* error){
        const char* detail=error.localizedDescription.UTF8String;
        fprintf(stderr,"Anneal GPU keep-warm %s failed: %.1024s\n",stage,detail?detail:"no native error description");
    }

    bool build() {
        static const char *src =
            "#include <metal_stdlib>\nusing namespace metal;\n"
            "kernel void keep_warm(device float *o [[buffer(0)]], constant uint &n [[buffer(1)]], uint i [[thread_position_in_grid]]) {\n"
            "  float x = float(i); for (uint k = 0; k < n; k++) x = fma(x, 1.0000001f, 0.5f); if (x == -1.0f) o[i & 1023u] = x; }\n";
        NSError *error = nil;
        id<MTLLibrary> lib = [device newLibraryWithSource:@(src) options:nil error:&error];
        if (!lib) {buildFailure("library",error);return false;}
        pipeline = [device newComputePipelineStateWithFunction:[lib newFunctionWithName:@"keep_warm"] error:&error];
        if (!pipeline) {buildFailure("pipeline",error);return false;}
        queue = [device newCommandQueue];
        queue.label = @"Anneal GPU keep-warm";
        sink = [device newBufferWithLength:4096 options:MTLResourceStorageModePrivate];
        if(!queue||!sink)buildFailure(!queue?"command queue":"private buffer",nil);
        return queue && sink;
    }

    void loop() {
        pthread_setname_np("Anneal GPU keep-warm");
        pthread_set_qos_class_self_np(QOS_CLASS_USER_INITIATED, 0);
        int64_t next = nowNs();
        while (true) { @autoreleasepool {
            if (!enabled.load()) {
                std::unique_lock<std::mutex> lock(m);
                cv.wait(lock, [this] { return enabled.load(); });
                next = nowNs();
                continue;
            }
            // Check battery before the idle-present branch too: a minimized battery window must park,
            // rather than waking every millisecond merely to count skipped-idle ticks.
            if (autoMode.load(std::memory_order_relaxed)) {
                int64_t t = nowNs();
                if (AnnealKeepWarmPowerPolicy::pollDue(t, lastPowerCheckNs)) {
                    lastPowerCheckNs = t;
                    onAc.store(acPower());
                }
                if (!onAc.load(std::memory_order_relaxed)) {
                    autoBlocked.fetch_add(1);
                    std::unique_lock<std::mutex> lock(m);
                    auto delay = AnnealKeepWarmPowerPolicy::batteryWaitNs(true, false, nowNs(), lastPowerCheckNs);
                    cv.wait_for(lock, std::chrono::nanoseconds(delay), [this] {
                        return AnnealKeepWarmPowerPolicy::waitCancelled(enabled.load(), autoMode.load());
                    });
                    next = nowNs();
                    continue;
                }
            }
            int64_t period = (int64_t)kPeriodUs * 1000;
            next += period;
            int64_t now = nowNs();
            if (next < now - period) { lateTicks.fetch_add(1); next = now; }
            now = nowNs();
            if (next > now) {
                struct timespec ts = {(time_t)((next - now) / 1000000000), (long)((next - now) % 1000000000)};
                nanosleep(&ts, nullptr);
            }
            if (nowNs() - lastPresentNs.load(std::memory_order_relaxed) > 500000000) { skippedIdle.fetch_add(1); continue; }
            if (autoMode.load(std::memory_order_relaxed)) {
                if (displayHz.load() < kAutoMinHz || uncapped.load()) { autoBlocked.fetch_add(1); continue; }
            }
            if (submitted.load() - completed.load() >= 2) { skippedBusy.fetch_add(1); continue; }
            submit();
        }}
    }

    // True on AC power (or when the source cannot be read: a desktop has no battery).
    static bool acPower() {
        CFTypeRef info = IOPSCopyPowerSourcesInfo();
        if (!info) return true;
        CFStringRef type = IOPSGetProvidingPowerSourceType(info);
        bool ac = !type || CFStringCompare(type, CFSTR(kIOPMACPowerKey), 0) == kCFCompareEqualTo;
        CFRelease(info);
        return ac;
    }

    void submit() {
        uint32_t n = iterations.load();
        // The shortest kernel once the calibration has settled (the start value 256 is not a collapse); worker thread only.
        if (completed.load(std::memory_order_relaxed) >= 1000 && n < minIterations.load(std::memory_order_relaxed))
            minIterations.store(n, std::memory_order_relaxed);
        id<MTLCommandBuffer> cb = [queue commandBufferWithUnretainedReferences];
        if (!cb) { errors.fetch_add(1); return; }
        id<MTLComputeCommandEncoder> enc = [cb computeCommandEncoder];
        [enc setComputePipelineState:pipeline];
        [enc setBuffer:sink offset:0 atIndex:0];
        [enc setBytes:&n length:sizeof n atIndex:1];
        [enc dispatchThreads:MTLSizeMake(16384, 1, 1) threadsPerThreadgroup:MTLSizeMake(256, 1, 1)];
        [enc endEncoding];
        [cb addCompletedHandler:^(id<MTLCommandBuffer> done) {
            if (done.status == MTLCommandBufferStatusError) errors.fetch_add(1);
            double us = (done.GPUEndTime - done.GPUStartTime) * 1e6;
            if (us > 0) {
                gpuNs.fetch_add((int64_t)(us * 1000));
                // Use the current count, with at most a 2x step per sample.
                std::lock_guard<std::mutex> g(calMutex);
                uint32_t current = iterations.load();
                double ratio = std::clamp((double)kWorkUs / us, 0.5, 2.0);
                if (current * ratio < 4) floorHits.fetch_add(1, std::memory_order_relaxed);
                iterations.store((uint32_t)std::clamp(current * ratio, 4.0, 1e6));
            }
            completed.fetch_add(1);
        }];
        submitted.fetch_add(1);
        lastSubmitNs.store(nowNs(), std::memory_order_relaxed);
        [cb commit];
    }

    size_t stats(int64_t *out, size_t capacity) {
        int64_t v[kWarmStatCount] = {enabled.load() ? 1 : 0, kPeriodUs, kWorkUs, submitted.load(), completed.load(),
            skippedBusy.load(), skippedIdle.load(), gpuNs.load(), (int64_t)iterations.load(), lateTicks.load(), errors.load(),
            autoMode.load() ? 1 : 0, autoBlocked.load(), onAc.load() ? 1 : 0, displayHz.load(), uncapped.load() ? 1 : 0,
            0, 0, 0, lastSubmitNs.load(),
            minIterations.load() == UINT32_MAX ? 0 : (int64_t)minIterations.load(), 0, 0, floorHits.load()};
        size_t n = std::min(capacity, (size_t)kWarmStatCount);
        for (size_t i = 0; i < n; i++) out[i] = v[i];
        return n;
    }
};

// Never destroyed: the detached worker may still run while static destructors run at process exit.
static AnnealGpuKeepWarm &gpuKeepWarm = *new AnnealGpuKeepWarm;
