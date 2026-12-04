#include "anneal_gpu_stages.h"
// GPU-generated indexed terrain commands. One tracked queue orders reset/write/read reuse.
//
// Three sets let consecutive frames reset and generate without rewriting the ICBs an unfinished main pass uses.
// Every set keeps the same commands in the same order with the same bindings. When all sets are in use a fresh
// set joins the pool (up to kMaxSets), then gives its memory back after kFreshIdleFrames prepared frames without use.
// Past kMaxSets a tracked set is reset; the GPU orders that reset after its previous reader.
//
// A set belongs to the command buffer that executes it: prepare() claims it for the command buffer it encodes into,
// execute() moves the claim to the command buffer of the render pass when that is another one (something committed in
// between), so the set is free only once the main pass has finished.
//
// The generate kernel receives each index buffer's GPU address through setBytes (it only encodes draws that point at the
// buffer) and the compute encoder declares the buffer read-only with useResource, so no frame's generate can be taken
// for a writer of a buffer an earlier frame's vertex stage reads. Every other buffer it binds belongs to the set (the
// container, the error counter) or to the frame (vanilla's three-slot ring of draw records).
#pragma once
#import <Foundation/Foundation.h>
#import <Metal/Metal.h>
#include "anneal_shader_policy.h"
#include <algorithm>
#include <atomic>
#include <cstdint>
#include <stdexcept>
#include <memory>
#include <vector>

struct AnnealIndexedDraw {
    uint32_t indexCount,instanceCount,firstIndex;
    int32_t baseVertex;
    uint32_t firstInstance;
};
static_assert(sizeof(AnnealIndexedDraw)==20);

struct AnnealGpuIndexedRequest {
    uint64_t draws, offset, count, indices, indexBytes;
};
static_assert(sizeof(AnnealGpuIndexedRequest)==40);

// GPU_ICB_RING (op 150) counters, in this order. Counters named lifetime only grow; appended ones keep the old order.
enum : int {
    kAnnealIcbRingDepth,             // fixed ring depth
    kAnnealIcbRingApplied,           // depth of the latest prepared frame (0 before the first)
    kAnnealIcbRingSets,              // sets in the pool (depth, plus fresh ones)
    kAnnealIcbRingInUse,             // sets whose last command buffer has not completed, now
    kAnnealIcbRingMaxInUse,          // the most sets in use seen when a frame chose its set
    kAnnealIcbRingFreshSets,         // lifetime: sets added because every set was in use
    kAnnealIcbRingResetsInUse,       // lifetime: frames that reset a set still in use
    kAnnealIcbRingFrames,            // lifetime: frames that encoded commands
    kAnnealIcbRingRetainedBytes,     // ICB and container bytes held by every set
    kAnnealIcbRingExecuteMismatches, // lifetime: times a set was executed in another command buffer than the one that prepared it
    kAnnealIcbRingReleasedSets,      // lifetime: fresh sets that gave their memory back after sitting idle
    kAnnealIcbRingStatCount
};

class AnnealGpuIndexedCommands {
public:
    static constexpr int kDepth=3,kMaxSets=8;
    /** Prepared frames a fresh set (one past the configured depth) may go unused before it gives its slots back. */
    static constexpr uint32_t kFreshIdleFrames=8;
private:
    struct Slot {
        id<MTLIndirectCommandBuffer> commands;
        id<MTLBuffer> container[2];
        NSUInteger capacity=0, bytes=0;
    };
    struct Set {
        std::vector<std::unique_ptr<Slot>> slots;
        size_t frameGroups=0;
        // Serial of the latest claim on the set (the command buffer that encodes into it, then the one that executes it).
        // That command buffer's completion handler clears it with a compare-exchange, so a late handler never clears a
        // newer owner; shared because a handler may outlive the set.
        std::shared_ptr<std::atomic<uint64_t>> owner=std::make_shared<std::atomic<uint64_t>>(0);
        __weak id<MTLCommandBuffer> user;   // the command buffer of that claim; nil once Metal released it
        uint32_t idleFrames=0;              // fresh sets: prepared frames since the set was last in use or taken
    };
    struct Group {
        id<MTLBuffer> draws, indices;
        NSUInteger offset,count;
        MTLIndexType type;
        Slot* slot;
        Set* set;
    };
    id<MTLComputePipelineState> pipelines[2];
    id<MTLArgumentEncoder> arguments[2];
    // One range-error counter per set position, kept until clear(): generate(N+1) never writes a buffer generate(N) wrote.
    id<MTLBuffer> errors[kMaxSets];
    std::vector<std::unique_ptr<Set>> sets;
    std::vector<Group> groups;
    // Bound command-buffer storage. Past this limit, use the per-draw loop.
    static constexpr NSUInteger byteLimit=1024ull*1024*1024;
    int depth=0;
    size_t cursor=SIZE_MAX;    // the configured-ring set the latest frame took; the next frame looks after it
    uint64_t serial=0;
    void initialize(id<MTLDevice> device){
        if(pipelines[0])return;
        NSString* source=@R"MSL(
            #include <metal_stdlib>
            #include <metal_command_buffer>
            using namespace metal;
            struct Draw { uint indexCount,instanceCount,firstIndex; int baseVertex; uint firstInstance; };
            struct Container { command_buffer commands [[id(0)]]; };
            template<typename Index> void encode(uint i,device const Draw* draws,device const Index* indices,
                    device Container& output,constant ulong& indexCapacity,device atomic_uint& errors){
                Draw d=draws[i];
                if(!d.indexCount||!d.instanceCount)return;
                if(ulong(d.firstIndex)>indexCapacity||ulong(d.indexCount)>indexCapacity-ulong(d.firstIndex)){
                    atomic_fetch_add_explicit(&errors,1u,memory_order_relaxed);return;
                }
                render_command command(output.commands,i);
                command.draw_indexed_primitives(primitive_type::triangle,d.indexCount,indices+d.firstIndex,
                    d.instanceCount,d.baseVertex,d.firstInstance);
            }
            // The index buffer arrives as its GPU address: the kernel only encodes draws that point at it and never reads it.
            kernel void encode16(uint i [[thread_position_in_grid]],device const Draw* draws [[buffer(0)]],
                    constant ulong& indexAddress [[buffer(1)]],device Container& output [[buffer(2)]],
                    constant ulong& capacity [[buffer(3)]],device atomic_uint& errors [[buffer(4)]]){
                encode(i,draws,reinterpret_cast<device const ushort*>(indexAddress),output,capacity,errors);
            }
            kernel void encode32(uint i [[thread_position_in_grid]],device const Draw* draws [[buffer(0)]],
                    constant ulong& indexAddress [[buffer(1)]],device Container& output [[buffer(2)]],
                    constant ulong& capacity [[buffer(3)]],device atomic_uint& errors [[buffer(4)]]){
                encode(i,draws,reinterpret_cast<device const uint*>(indexAddress),output,capacity,errors);
            }
        )MSL";
        NSError* error=nil;
        id<MTLLibrary> library=annealReferenceLibrary(device,source,&error);
        if(!library)throw std::runtime_error(error.description.UTF8String?:"GPU ICB library failed");
        for(int type=0;type<2;type++){
            id<MTLFunction> function=[library newFunctionWithName:type?@"encode32":@"encode16"];
            pipelines[type]=[device newComputePipelineStateWithFunction:function error:&error];
            if(!pipelines[type])throw std::runtime_error(error.description.UTF8String?:"GPU ICB pipeline failed");
            arguments[type]=[function newArgumentEncoderWithBufferIndex:2];
            if(!arguments[type].encodedLength)throw std::runtime_error("GPU ICB argument encoder missing");
        }
        errorCounter(device,0);
    }
    id<MTLBuffer> errorCounter(id<MTLDevice> device,size_t position){
        if(!errors[position]){
            uint32_t zero=0;errors[position]=[device newBufferWithBytes:&zero length:sizeof(zero) options:MTLResourceStorageModeShared];
            if(!errors[position])throw std::runtime_error("GPU ICB error buffer allocation failed");
        }
        return errors[position];
    }
    /**
     * In use: the latest command buffer that encoded the set has not completed. The serial, cleared by that command
     * buffer's completion handler, answers without touching it. The status covers the moment between completion and
     * the handler: vanilla's ring-buffer fence wait returns on the status, so the next frame can be that early.
     */
    static bool inUse(const Set& set){
        if(!set.owner->load(std::memory_order_acquire))return false;
        id<MTLCommandBuffer> user=set.user;
        return user&&user.status<MTLCommandBufferStatusCompleted;
    }
    /**
     * This frame's set, without waiting: the next set of the configured ring (indices below the depth) that no unfinished
     * command buffer uses, else a free fresh set, else a new fresh set. Fresh sets only absorb a run-ahead moment: they
     * are never preferred over the configured ring, so they go idle and retireFresh gives them back.
     */
    size_t takeSet(id<MTLDevice> device){
        while(sets.size()<(size_t)depth){errorCounter(device,sets.size());sets.push_back(std::make_unique<Set>());}
        size_t n=sets.size(),ring=(size_t)depth,start=cursor==SIZE_MAX?0:(cursor+1)%ring,pick=SIZE_MAX,busy=0;
        bool used[kMaxSets]={};
        for(size_t i=0;i<n;i++){used[i]=inUse(*sets[i]);busy+=used[i];}
        maxInUse=std::max<uint64_t>(maxInUse,busy);
        for(size_t k=0;k<ring&&pick==SIZE_MAX;k++)if(!used[(start+k)%ring])pick=(start+k)%ring;
        for(size_t i=ring;i<n&&pick==SIZE_MAX;i++)if(!used[i])pick=i;
        if(pick==SIZE_MAX){
            // Every set is in use. Add a fresh one before reusing a tracked set.
            if(n<(size_t)kMaxSets){errorCounter(device,n);sets.push_back(std::make_unique<Set>());freshSets++;return n;}
            resetsInUse++;pick=start;
        }
        if(pick<ring)cursor=pick;
        return pick;
    }
    /** Gives every slot of a set back (in-flight command buffers retain their ICBs); true when it held any. */
    bool giveBack(Set& set){
        bool held=false;
        for(auto& slot:set.slots)if(slot){retainedBytes-=slot->bytes;trimmedSlots++;held=true;}
        set.slots.clear();set.frameGroups=0;
        return held;
    }
    /**
     * Once per prepared frame: a fresh set that no frame used for kFreshIdleFrames prepared frames (counted from when its
     * command buffer completed) gives its slots back, and empty idle ones at the end of the pool are dropped. Never the set
     * this frame takes, a set in use, or a set of the configured ring. Only the end of the pool is dropped, so the
     * positions of the other sets (and their error counters) never change.
     */
    void retireFresh(size_t taken){
        for(size_t i=depth;i<sets.size();i++){
            Set& set=*sets[i];
            if(i==taken||inUse(set)){set.idleFrames=0;continue;}
            if(set.idleFrames<kFreshIdleFrames)set.idleFrames++;
            if(set.idleFrames>=kFreshIdleFrames&&giveBack(set))releasedSets++;
        }
        while(sets.size()>(size_t)depth&&sets.size()-1!=taken&&sets.back()->slots.empty()&&sets.back()->idleFrames>=kFreshIdleFrames)
            sets.pop_back();
    }
    /** Moves the set's ownership to `command` (its completion frees the set). */
    void claim(Set& set,id<MTLCommandBuffer> command){
        uint64_t mine=++serial;
        set.owner->store(mine,std::memory_order_release);set.user=command;
        auto owner=set.owner;
        [command addCompletedHandler:^(id<MTLCommandBuffer> done){(void)done;uint64_t expected=mine;owner->compare_exchange_strong(expected,0);}];
    }
    /** Releases, in every set, the slots its latest frame did not use (in-flight command buffers retain their ICBs). */
    void trimUnused(){
        for(auto& set:sets){
            auto& slots=set->slots;
            for(size_t i=set->frameGroups;i<slots.size();i++)if(slots[i]){retainedBytes-=slots[i]->bytes;slots[i].reset();trimmedSlots++;}
            if(slots.size()>set->frameGroups)slots.resize(set->frameGroups);
        }
    }
    /**
     * Past the limit, the fresh sets no unfinished frame uses give back every slot (they grow again if taken). The sets of
     * the configured ring are never emptied for this: when the ring itself does not fit, emptying them would make every
     * frame allocate its whole set again on the render thread. That frame takes the per-draw loop instead.
     */
    void releaseIdle(const Set& keep){
        for(size_t i=depth;i<sets.size();i++){
            Set& set=*sets[i];
            if(&set==&keep||inUse(set))continue;
            if(giveBack(set))releasedSets++;
        }
    }
    /** The slot for one group of `set`, or nullptr when the pool limit would be exceeded even after trimming. */
    Slot* getSlot(id<MTLDevice> device,Set& set,size_t position,NSUInteger count){
        auto& slots=set.slots;
        if(position>=4096)return nullptr;
        if(slots.size()<=position)slots.resize(position+1);
        if(slots[position]&&slots[position]->capacity>=count)return slots[position].get();
        auto next=std::make_unique<Slot>();next->capacity=64;
        while(next->capacity<count)next->capacity*=2;
        auto descriptor=[MTLIndirectCommandBufferDescriptor new];
        descriptor.commandTypes=MTLIndirectCommandTypeDrawIndexed;
        descriptor.inheritBuffers=YES;descriptor.inheritPipelineState=YES;
        descriptor.maxVertexBufferBindCount=0;descriptor.maxFragmentBufferBindCount=0;
        next->commands=[device newIndirectCommandBufferWithDescriptor:descriptor maxCommandCount:next->capacity options:0];
        if(!next->commands)throw std::runtime_error("GPU ICB allocation failed");
        next->commands.label=@"Anneal GPU-generated indexed terrain";
        next->bytes=next->commands.allocatedSize;
        for(int type=0;type<2;type++){
            next->container[type]=[device newBufferWithLength:arguments[type].encodedLength options:MTLResourceStorageModeShared];
            if(!next->container[type])throw std::runtime_error("GPU ICB container allocation failed");
            [arguments[type] setArgumentBuffer:next->container[type] offset:0];
            [arguments[type] setIndirectCommandBuffer:next->commands atIndex:0];
            next->bytes+=next->container[type].allocatedSize;
        }
        NSUInteger previous=slots[position]?slots[position]->bytes:0;
        if(retainedBytes-previous+next->bytes>byteLimit){
            trimUnused();
            if(retainedBytes-previous+next->bytes>byteLimit)releaseIdle(set);
            if(retainedBytes-previous+next->bytes>byteLimit)return nullptr;
        }
        retainedBytes=retainedBytes-previous+next->bytes;allocations++;
        slots[position]=std::move(next);return slots[position].get();
    }
public:
    void prewarm(id<MTLDevice> device){initialize(device);}
    uint64_t preparations=0,encodedGroups=0,encodedDraws=0,executions=0,logicalDraws=0,allocations=0,fallbackFrames=0,fallbackDraws=0,trimmedSlots=0;
    uint64_t ringFrames=0,freshSets=0,resetsInUse=0,maxInUse=0,mismatches=0,releasedSets=0;
    NSUInteger retainedBytes=0;
    /** Slots held by every set. */
    size_t size()const{size_t n=0;for(auto& set:sets)n+=set->slots.size();return n;}
    /** Bytes held by every slot, summed again from the slots; retainedBytes must always equal it (contract probes). */
    NSUInteger recountRetainedBytes()const{NSUInteger n=0;for(auto& set:sets)for(auto& slot:set->slots)if(slot)n+=slot->bytes;return n;}
    void clear(){
        groups.clear();sets.clear();retainedBytes=0;depth=0;cursor=SIZE_MAX;
        for(int i=0;i<2;i++){pipelines[i]=nil;arguments[i]=nil;}
        for(auto& e:errors)e=nil;
    }
    /** GPU_ICB_RING counters in kAnnealIcbRing* order; returns how many were written. Render thread. */
    size_t writeStats(int64_t* out,size_t capacity)const{
        size_t busy=0;for(auto& set:sets)busy+=inUse(*set);
        int64_t values[kAnnealIcbRingStatCount]={kDepth,depth,(int64_t)sets.size(),(int64_t)busy,(int64_t)maxInUse,
            (int64_t)freshSets,(int64_t)resetsInUse,(int64_t)ringFrames,(int64_t)retainedBytes,(int64_t)mismatches,(int64_t)releasedSets};
        size_t n=std::min(capacity,(size_t)kAnnealIcbRingStatCount);
        std::copy(values,values+n,out);return n;
    }
    /** The ICB that holds prepared group i (contract probes). */
    id<MTLIndirectCommandBuffer> preparedCommands(size_t i)const{return i<groups.size()?groups[i].slot->commands:nil;}
    // Read only after a GPU wait; never race these shared counters against shader writes.
    uint32_t completedErrors()const{
        uint32_t total=0;
        for(auto& e:errors)if(e)total+=*(const uint32_t*)e.contents;
        return total;
    }
    void prepare(id<MTLDevice> device,id<MTLCommandBuffer> command,const AnnealGpuIndexedRequest* requests,size_t count){
        groups.clear();preparations++;
        if(!count)return;
        if(!requests)throw std::runtime_error("Invalid GPU ICB group list");
        initialize(device);depth=kDepth;
        size_t index=takeSet(device);
        retireFresh(index);
        Set& set=*sets[index];
        set.frameGroups=count;groups.reserve(count);
        for(size_t i=0;i<count;i++){
            auto request=requests[i];
            id<MTLBuffer> draws=(__bridge id<MTLBuffer>)(void*)request.draws;
            id<MTLBuffer> indices=(__bridge id<MTLBuffer>)(void*)request.indices;
            if(!draws||!indices||!indices.gpuAddress||!request.count||request.count>65535||(request.indexBytes!=2&&request.indexBytes!=4)
                ||request.offset%4||request.offset>draws.length||request.count>(draws.length-request.offset)/sizeof(AnnealIndexedDraw))
                throw std::runtime_error("Invalid GPU ICB group range");
            auto slot=getSlot(device,set,i,request.count);
            if(!slot){groups.clear();fallbackFrames++;return;}   // drawn by the per-draw loop this frame
            groups.push_back({draws,indices,(NSUInteger)request.offset,(NSUInteger)request.count,
                request.indexBytes==2?MTLIndexTypeUInt16:MTLIndexTypeUInt32,slot,&set});
        }
        ringFrames++;
        claim(set,command);   // execute() moves it when the main pass is encoded into another command buffer
        id<MTLBlitCommandEncoder> reset=AnnealGpuStages::blit(command,"indirect-command-preparation");reset.label=@"Anneal reset terrain commands";
        for(auto& group:groups)[reset resetCommandsInBuffer:group.slot->commands withRange:NSMakeRange(0,group.count)];
        [reset endEncoding];
        id<MTLComputeCommandEncoder> encoder=AnnealGpuStages::compute(command,"indirect-command-preparation");encoder.label=@"Anneal generate terrain commands";
        [encoder setBuffer:errors[index] offset:0 atIndex:4];
        for(auto& group:groups){
            int type=group.type==MTLIndexTypeUInt16?0:1;
            uint64_t capacity=group.indices.length/(type?4:2),address=group.indices.gpuAddress;
            [encoder setComputePipelineState:pipelines[type]];
            [encoder setBuffer:group.draws offset:group.offset atIndex:0];
            // The index buffer is only named, never bound: a bound buffer may be taken for written, which would order this
            // frame's generate after every earlier pass that reads the buffer (all of the previous frame's main pass).
            [encoder setBytes:&address length:sizeof(address) atIndex:1];
            [encoder useResource:group.indices usage:MTLResourceUsageRead];
            [encoder setBuffer:group.slot->container[type] offset:0 atIndex:2];
            [encoder setBytes:&capacity length:sizeof(capacity) atIndex:3];
            [encoder useResource:group.slot->commands usage:MTLResourceUsageWrite];
            NSUInteger width=std::min(group.count,pipelines[type].threadExecutionWidth);
            [encoder dispatchThreads:MTLSizeMake(group.count,1,1) threadsPerThreadgroup:MTLSizeMake(width,1,1)];
            encodedGroups++;encodedDraws+=group.count;
        }
        [encoder endEncoding];
    }
    /**
     * Executes the prepared ICB for this group inside `command`'s render pass; false when it was not prepared (pool limit
     * fallback). The set is released only when the command buffer that executes it completes, so a claim made by a
     * different command buffer at prepare() (one committed in between) moves here.
     */
    bool execute(id<MTLCommandBuffer> command,id<MTLRenderCommandEncoder> encoder,id<MTLBuffer> draws,NSUInteger offset,NSUInteger count,
            id<MTLBuffer> indices,MTLIndexType type,MTLPrimitiveType primitive){
        if(primitive!=MTLPrimitiveTypeTriangle)throw std::runtime_error("GPU ICB terrain requires triangles");
        for(auto& group:groups){
            if(group.draws==draws&&group.offset==offset&&group.count==count&&group.indices==indices&&group.type==type){
                if(command&&group.set->user!=command){claim(*group.set,command);mismatches++;}
                [encoder useResource:indices usage:MTLResourceUsageRead stages:MTLRenderStageVertex];
                // executeCommandsInBuffer:withRange: takes at most 16,384 commands a call (Apple's documentation); groups split
                // only at 65,535 draws, so execute consecutive ranges: the same commands in the same order.
                for(NSUInteger first=0;first<count;first+=16384)
                    [encoder executeCommandsInBuffer:group.slot->commands withRange:NSMakeRange(first,std::min<NSUInteger>(16384,count-first))];
                executions++;logicalDraws+=count;return true;
            }
        }
        fallbackDraws+=count;
        return false;
    }
};
