#pragma once
#import <Metal/Metal.h>
#include <algorithm>
#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <unordered_map>
#include <vector>

// A world keeps one residency set. Removed allocations remain strongly owned
// and resident until a command after their last possible reader completes.
// Only the render thread changes membership; completion handlers publish tickets.
struct AnnealGeometryResidency : std::enable_shared_from_this<AnnealGeometryResidency> {
    struct Entry {
        id<MTLAllocation> allocation=nil;
        uint64_t seen=0;
        bool active=false;
    };
    struct Ticket {void* key;uint64_t generation;};
    id<MTLResidencySet> set=nil;
    std::unordered_map<void*,Entry> members;
    uint64_t generation=0,added=0,removed=0;
    std::mutex completedMutex;
    std::vector<Ticket> completed;
    std::atomic<bool> hasCompleted{false};

    AnnealGeometryResidency(id<MTLDevice> device,size_t capacity) {
        if(@available(macOS 15.0,*)) {
            auto descriptor=[MTLResidencySetDescriptor new];
            descriptor.label=@"Anneal terrain geometry";
            descriptor.initialCapacity=std::max(size_t(1),capacity);
            NSError* error=nil;
            set=[device newResidencySetWithDescriptor:descriptor error:&error];
            if(!set)throw std::runtime_error(error?error.description.UTF8String:"Terrain residency allocation");
            members.reserve(capacity);
        }else throw std::runtime_error("Terrain residency requires macOS 15");
    }

    void reap() {
        if(!hasCompleted.load(std::memory_order_acquire))return;
        std::vector<Ticket> ready;
        {
            std::lock_guard lock(completedMutex);
            ready.swap(completed);
            hasCompleted.store(false,std::memory_order_release);
        }
        std::vector<id<MTLAllocation>> allocations;
        for(auto ticket:ready) {
            auto it=members.find(ticket.key);
            // Readmission cancels the old retirement, even if the allocation
            // was removed again before this completion ticket was consumed.
            if(it==members.end()||it->second.active||it->second.seen!=ticket.generation)continue;
            allocations.push_back(it->second.allocation);
            members.erase(it);
        }
        if(!allocations.empty()) {
            [set removeAllocations:allocations.data() count:allocations.size()];
            [set commit];
            removed+=allocations.size();
        }
        // The local vector retains removed resources through the Metal commit.
    }

    void update(id<MTLCommandBuffer> lastReaderBoundary,
                id<MTLResource> const* resources,size_t count) {
        if(!lastReaderBoundary)throw std::runtime_error("Terrain retirement needs a command boundary");
        reap();
        if(++generation==0)throw std::runtime_error("Terrain residency generation overflow");
        std::vector<id<MTLAllocation>> additions;
        for(size_t i=0;i<count;i++) {
            id<MTLAllocation> allocation=resources[i];
            if(!allocation)throw std::runtime_error("Terrain residency contains a null allocation");
            void* key=(__bridge void*)allocation;
            auto [it,inserted]=members.try_emplace(key,Entry{allocation,generation,true});
            if(inserted)additions.push_back(allocation);
            else {it->second.seen=generation;it->second.active=true;}
        }
        if(!additions.empty()) {
            [set addAllocations:additions.data() count:additions.size()];
            [set commit];
            added+=additions.size();
        }
        auto retired=std::make_shared<std::vector<Ticket>>();
        for(auto& [key,entry]:members)if(entry.active&&entry.seen!=generation) {
            entry.active=false;entry.seen=generation;
            retired->push_back({key,generation});
        }
        if(!retired->empty()) {
            auto self=shared_from_this();
            [lastReaderBoundary addCompletedHandler:^(id<MTLCommandBuffer> command) {
                // Completed or failed command buffers no longer read resources.
                std::lock_guard lock(self->completedMutex);
                self->completed.insert(self->completed.end(),retired->begin(),retired->end());
                self->hasCompleted.store(true,std::memory_order_release);
            }];
        }
    }
    size_t residentCount() const {return members.size();}
};
