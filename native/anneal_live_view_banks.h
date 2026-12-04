#pragma once
#import <Metal/Metal.h>
#include <algorithm>
#include <array>
#include <condition_variable>
#include <memory>
#include <mutex>
#include <stdexcept>

// Completion releases a slot. Back-pressure never overwrites a pending frame.
struct AnnealLiveViewBanks {
 static constexpr uint32_t capacity=8;
 std::mutex mutex;
 std::condition_variable available;
 std::array<id<MTLBuffer>,capacity> buffers{};
 std::array<bool,capacity> busy{};
 uint32_t next=0,active=0,peak=0;
 explicit AnnealLiveViewBanks(id<MTLDevice> device,MTLResourceOptions storage=MTLResourceStorageModePrivate){
  for(auto& buffer:buffers){
   buffer=[device newBufferWithLength:192 options:storage];
   if(!buffer)throw std::runtime_error("Live view bank allocation");
  }
 }
 uint32_t acquire(){
  std::unique_lock lock(mutex);
  available.wait(lock,[&]{return active<capacity;});
  for(uint32_t n=0;n<capacity;n++){
   uint32_t index=(next+n)%capacity;
   if(!busy[index]){busy[index]=true;next=(index+1)%capacity;peak=std::max(peak,++active);return index;}
  }
  throw std::logic_error("Live view lease accounting mismatch");
 }
 void release(uint32_t index){
  {std::lock_guard lock(mutex);busy[index]=false;--active;}
  available.notify_one();
 }
 uint32_t peakCount(){std::lock_guard lock(mutex);return peak;}
};
