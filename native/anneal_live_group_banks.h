#pragma once
#import <Metal/Metal.h>
#include <array>
#include <condition_variable>
#include <memory>
#include <mutex>
#include <stdexcept>

// Producer and subsequent GPU readers share one lease. Only its last release
// makes the bank writable again. The pool outlives callbacks from an old world.
struct AnnealLiveGroupBanks {
 static constexpr size_t capacity=8;
 struct Frame {
  id<MTLBuffer> visible[2]={nil,nil},surviving[2]={nil,nil};
  size_t groups[2]={0,0};
 };
 struct State {
  std::mutex mutex;
  std::condition_variable available;
  std::array<std::shared_ptr<Frame>,capacity> banks{};
  size_t next=0;
  bool free()const{
   for(auto& frame:banks)if(!frame||frame.use_count()==1)return true;
   return false;
  }
 };
 struct Lease {
  std::shared_ptr<State> owner;
  std::shared_ptr<Frame> frame;
  Lease(std::shared_ptr<State> state,std::shared_ptr<Frame> value):owner(std::move(state)),frame(std::move(value)){}
  ~Lease(){
   {std::lock_guard lock(owner->mutex);frame.reset();}
   owner->available.notify_one();
  }
 };
 std::shared_ptr<State> state=std::make_shared<State>();
 std::shared_ptr<Frame> acquire(id<MTLDevice> device,const uint32_t* jobs){
  auto owner=state;
  std::unique_lock lock(owner->mutex);
  owner->available.wait(lock,[&]{return owner->free();});
  for(size_t n=0;n<capacity;n++){
   size_t index=(owner->next+n)%capacity;
   if(owner->banks[index]&&owner->banks[index].use_count()!=1)continue;
   if(!owner->banks[index])owner->banks[index]=std::make_shared<Frame>();
   auto frame=owner->banks[index];
   for(int layer=0;layer<2;layer++){
    size_t count=(size_t(jobs[layer])+31u)/32u;
    if(!frame->visible[layer]||frame->groups[layer]<count){
     size_t bytes=16u+count*4u;
     auto visible=[device newBufferWithLength:bytes options:MTLResourceStorageModeShared];
     auto surviving=[device newBufferWithLength:bytes options:MTLResourceStorageModeShared];
     if(!visible||!surviving)throw std::runtime_error("Hierarchy group bank allocation failed");
     frame->visible[layer]=visible;frame->surviving[layer]=surviving;
     frame->groups[layer]=count;
    }
    for(id<MTLBuffer> buffer:{frame->visible[layer],frame->surviving[layer]}){
     auto header=static_cast<uint32_t*>(buffer.contents);
     header[0]=header[3]=0u;header[1]=header[2]=1u;
    }
   }
   auto lease=std::make_shared<Lease>(owner,frame);
   owner->next=(index+1)%capacity;
   return std::shared_ptr<Frame>(std::move(lease),frame.get());
  }
  throw std::logic_error("Hierarchy group lease accounting mismatch");
 }
};
