#pragma once
#include "anneal_bundle.h"
#include <unordered_map>
#include <array>
#include <vector>

// Private incremental geometry owner. Each published revision owns fresh
// immutable Metal allocations. GPU copies run before subsequent scene draws;
// old allocations are retained by every encoded command that still uses them.
struct AnnealLiveSectionStore {
 struct Page {
  uint64_t revision=0,uploadedTime=0;
  std::array<int32_t,3> origin{};
  id<MTLBuffer> vertices[2]={nil,nil},bounds[2]={nil,nil},faces[2]={nil,nil};
  uint32_t quads[2]={0,0};
  uint32_t activeSlot=UINT32_MAX;
  uint64_t bytes=0;
  bool unsupported=false;
 };
 uint64_t frameNow=0,fadeMillis=0,sampleNanos=0,publishNanos=0;
 uint64_t epoch=0,updates=0,stale=0,copiedBytes=0,residentBytes=0,residentQuads=0,unsupported=0;
 bool sparseUpdates=annealBundleValue("ANNEAL_TERRAIN_SCENE_SPARSE_UPDATES")!=nullptr;
 uint64_t publications=0,emptyPublications=0;
 std::unordered_map<uint32_t,Page> pages;
 std::vector<uint32_t> activeIds;
 void clearWorld(){
  pages.clear();activeIds.clear();
  residentBytes=residentQuads=unsupported=0;
 }
 void reset(uint64_t next){
  if(next<=epoch)return;
  clearWorld();epoch=next;
 }
 void publish(id<MTLDevice> dev,id<MTLBlitCommandEncoder> encoder,const int64_t* row){
  if(uint64_t(row[0])!=epoch){++stale;return;}
  if(row[1]<0||row[1]>1048576||row[2]<1)throw std::runtime_error("Native scene publication identity");
  uint32_t key=uint32_t(row[1]);auto existing=pages.find(key);
  if(existing!=pages.end()&&uint64_t(row[2])<=existing->second.revision){++stale;return;}
  Page next;next.revision=uint64_t(row[2]);next.unsupported=row[12]!=0;next.uploadedTime=uint64_t(row[13]);
  for(int a=0;a<3;a++){
   if(row[3+a]<INT32_MIN||row[3+a]>INT32_MAX)throw std::runtime_error("Native scene origin overflow");
   next.origin[a]=int32_t(row[3+a]);
  }
  uint64_t copiedNow=0;
  if(row[14]!=0)throw std::runtime_error("Reserved scene publication field");
  if(!next.unsupported)for(int layer=0;layer<2;layer++){
   auto indices=row[8+layer*3],offset=row[7+layer*3];
   if(indices<0||indices>16777216||indices%6||offset<0)throw std::runtime_error("Native scene geometry range");
   if(indices==0)continue;
   id<MTLBuffer> source=(__bridge id<MTLBuffer>)(void*)(uintptr_t)row[6+layer*3];
   uint64_t bytes=uint64_t(indices/6)*112;
   if(!source||uint64_t(offset)>source.length||bytes>source.length-uint64_t(offset))
    throw std::runtime_error("Native scene source outside allocation");
   auto owned=[dev newBufferWithLength:bytes options:MTLResourceStorageModePrivate];
   if(!owned||!encoder)throw std::runtime_error("Native scene owned geometry allocation");
   owned.label=@"Anneal immutable live section";
   [encoder copyFromBuffer:source sourceOffset:NSUInteger(offset) toBuffer:owned destinationOffset:0 size:bytes];
   next.vertices[layer]=owned;copiedNow+=bytes;
   next.quads[layer]=uint32_t(indices/6);next.bytes+=next.vertices[layer].length;
  }
  if(existing!=pages.end()){
   residentBytes-=existing->second.bytes;
   residentQuads-=uint64_t(existing->second.quads[0])+existing->second.quads[1];
   unsupported-=existing->second.unsupported;
  }
  bool hadGeometry=existing!=pages.end()&&(existing->second.quads[0]||existing->second.quads[1]);
  bool hasGeometry=next.quads[0]||next.quads[1];
  bool changedScene=hadGeometry||hasGeometry||next.unsupported||(existing!=pages.end()&&existing->second.unsupported);
  if(sparseUpdates){
   if(hadGeometry){
    uint32_t slot=existing->second.activeSlot;
    if(slot>=activeIds.size()||activeIds[slot]!=key)throw std::runtime_error("Native scene active slot mismatch");
    if(hasGeometry)next.activeSlot=slot;
    else{
     uint32_t moved=activeIds.back();activeIds.pop_back();
     if(moved!=key){activeIds[slot]=moved;pages.at(moved).activeSlot=slot;}
    }
   }else if(hasGeometry){
    next.activeSlot=uint32_t(activeIds.size());activeIds.push_back(key);
   }
  }
  copiedBytes+=copiedNow;residentBytes+=next.bytes;
  residentQuads+=uint64_t(next.quads[0])+next.quads[1];unsupported+=next.unsupported;
  pages.insert_or_assign(key,std::move(next));++publications;
  if(!sparseUpdates||changedScene)++updates;
  else ++emptyPublications;
 }
 void report(){
  if(!epoch)return;
  fprintf(stderr,"ANNEAL_NATIVE_SCENE epoch=%llu sections=%zu quads=%llu updates=%llu stale=%llu unsupported=%llu resident_bytes=%llu copied_bytes=%llu sparse_updates=%d publications=%llu empty_publications=%llu active_sections=%zu\n",
   (unsigned long long)epoch,pages.size(),(unsigned long long)residentQuads,(unsigned long long)updates,
   (unsigned long long)stale,(unsigned long long)unsupported,(unsigned long long)residentBytes,(unsigned long long)copiedBytes,int(sparseUpdates),(unsigned long long)publications,(unsigned long long)emptyPublications,activeIds.size());
 }
};
