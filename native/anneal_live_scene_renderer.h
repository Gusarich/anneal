#include "anneal_gpu_stages.h"
#pragma once
#include "anneal_bundle.h"
#include "anneal_pass_fusion.h"
#include <algorithm>
#include <vector>
#include <chrono>
#include <fstream>
#include <simd/simd.h>
#include "anneal_live_pyramid.h"
#include "anneal_live_mode_selector.h"
#include "anneal_live_group_banks.h"
#include "anneal_geometry_residency.h"

#include "anneal_live_view_banks.h"

struct AnnealLiveSceneRenderer {
 // The engine owns at most one open encoder. Close it before resuming
 // vanilla draws after a recoverable CPU-side encoding failure.
 id<MTLCommandEncoder> encoding=nil;
 bool encodingRender=false;
 template<class T> T trackEncoding(T value){encoding=value;encodingRender=false;return value;}
 id<MTLRenderCommandEncoder> trackEncoding(id<MTLRenderCommandEncoder> value){
  encoding=value;encodingRender=true;return value;
 }
 void finishEncoding(id<MTLCommandEncoder> value){[value endEncoding];if(encoding==value)encoding=nil;}
 void abortEncoding(){
  if(encoding){
   if(encodingRender){
    auto render=(id<MTLRenderCommandEncoder>)encoding;
    // Every engine render pass has colour 0 and depth. Preserve the prefix
    // before vanilla redraws terrain in a load pass.
    [render setColorStoreAction:MTLStoreActionStore atIndex:0];
    [render setDepthStoreAction:MTLStoreActionStore];
   }
   [encoding endEncoding];encoding=nil;
  }
  continuationEncoder=nil;
 }
 void fault(const char* point){
#if ANNEAL_DEVELOPMENT
  static bool fired=false;
  const char* requested=annealDiagnosticValue("ANNEAL_TERRAIN_FAIL_ONCE");
  if(!fired&&requested&&strcmp(requested,point)==0){fired=true;throw std::runtime_error(std::string("Injected terrain failure at ")+point);}
#endif
 }
 struct Job {uint64_t vertices,bounds;int32_t origin[4];uint32_t span[4];};
 struct SpatialJob {uint64_t vertices,bounds,faces;uint32_t quads,capacity,bakedQuads,extendedColors;};
 static_assert(sizeof(SpatialJob)==40);
 static_assert(sizeof(Job)==48);
 id<MTLComputePipelineState> prepareView=nil,buildSpatial=nil,buildDirectory=nil,orderDirectory=nil,resetMeshArgs=nil,finalizeMeshArgs=nil;
 id<MTLRenderPipelineState> pipelines[3][2]={{nil,nil},{nil,nil},{nil,nil}},forwardPipelines[3][2]={{nil,nil},{nil,nil},{nil,nil}};
 AnnealLiveModeSelector selector;
 int forcedStrategy=-1; // Private attribution: -1 adaptive, 0 forward, 1 hierarchy.
 std::shared_ptr<AnnealLiveViewBanks> inlineViews;
 static constexpr bool inlinePass=true;
 // Continue ordinary game draws in the final hierarchy pass when its
 // attachments are compatible.
 static constexpr bool hierarchyContinuation=true;
 id<MTLRenderCommandEncoder> continuationEncoder=nil;
 uint64_t hierarchyContinuationFrames=0;
 static constexpr bool hierarchyInlineFirst=true;
 // Keep view arithmetic on the GPU while retaining the existing render pass.
 static constexpr bool hierarchyGpuView=true;
 id<MTLRenderPipelineState> prepareViewInPass=nil;
 std::shared_ptr<AnnealLiveViewBanks> gpuInlineViews;
 uint64_t hierarchyGpuViewFrames=0;
 AnnealLiveGroupBanks groupBanks;
 std::shared_ptr<AnnealLiveGroupBanks::Frame> previousGroupFrame;
 uint64_t hierarchyInlineFirstFrames=0;
#if ANNEAL_DEVELOPMENT
 bool cpuTiming=annealDiagnosticValue("ANNEAL_TERRAIN_SCENE_TIMING")!=nullptr;
#else
 static constexpr bool cpuTiming=false;
#endif
 struct RebuildTiming {uint64_t prepare=0,residency=0,spatial=0,directory=0,retire=0;};
 RebuildTiming lastRebuildTiming;
 struct CpuTiming {uint64_t sample,frame,start,rebuild,encode,publish,updates;bool rebuilt,inlined;RebuildTiming stages;};
 std::vector<CpuTiming> cpuTimings;
 static uint64_t clockNanos(){return uint64_t(std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now().time_since_epoch()).count());}
 void saveCpuTiming(const AnnealTerrainLiveInputs& input,const AnnealLiveSectionStore& store,uint64_t start,uint64_t rebuiltNs,uint64_t previousRebuilds,bool inlined){
  if(!cpuTiming||cpuTimings.size()>=262144)return;
  cpuTimings.push_back({store.sampleNanos,input.frame,start,rebuiltNs,clockNanos()-start,store.publishNanos,store.updates,rebuilds!=previousRebuilds,inlined,rebuilds!=previousRebuilds?lastRebuildTiming:RebuildTiming{}});
 }

 static constexpr bool nearInline=true;
 static constexpr bool linearGeometry=true;
 static constexpr bool objectBroad=true,residentUnitHistory=true;
 id<MTLBuffer> unitHistories[2]={nil,nil};
 id<MTLComputePipelineState> buildObjectBounds=nil;
 id<MTLBuffer> objectBounds[2]={nil,nil};
 uint64_t inlineFrames=0;
 struct CpuView {simd_float4x4 vp;simd_float4 camera,planes[7];};
 static_assert(sizeof(CpuView)==192);
 static void prepareCpuView(id<MTLBuffer> buffer,const AnnealTerrainLiveInputs& input){
  simd_float4x4 projection,mv;
  for(int slot: {1,2})require(input.uniforms[slot].contents&&input.offsets[slot]+64<=input.uniforms[slot].length,"Inline view needs CPU-authored matrices");
  memcpy(&projection,(const char*)input.uniforms[1].contents+input.offsets[1],64);
  memcpy(&mv,(const char*)input.uniforms[2].contents+input.offsets[2],64);
  CpuView out{};out.vp=simd_mul(projection,mv);
  simd_float4 rows[4];
  for(int row=0;row<4;row++)rows[row]=simd_float4{out.vp.columns[0][row],out.vp.columns[1][row],out.vp.columns[2][row],out.vp.columns[3][row]};
  out.planes[0]=rows[3]+rows[0];out.planes[1]=rows[3]-rows[0];
  out.planes[2]=rows[3]+rows[1];out.planes[3]=rows[3]-rows[1];
  out.planes[4]=rows[2];out.planes[5]=rows[3]-rows[2];out.planes[6]=rows[3];
  simd_float3 a=mv.columns[0].xyz,b=mv.columns[1].xyz,c=mv.columns[2].xyz,v=mv.columns[3].xyz;
  float det=simd_dot(a,simd_cross(b,c));require(std::isfinite(det)&&det!=0,"Inline view determinant");
  out.camera=simd_float4{-simd_dot(simd_cross(b,c),v)/det,-simd_dot(simd_cross(c,a),v)/det,-simd_dot(simd_cross(a,b),v)/det,1};
  memcpy(buffer.contents,&out,sizeof(out));
 }

 id<MTLDepthStencilState> depth=nil;
 id<MTLBuffer> view=nil,directories[2]={nil,nil};
 NSMutableArray<id<MTLResource>>* resources=nil;
 std::vector<id<MTLResource>> resourcePointers;
 // Each directory keeps its geometry snapshot and publication fence. The world
 // shares completion-owned residency; mutable visibility history is bound separately.
 struct ResidentGeometry {
  std::shared_ptr<AnnealGeometryResidency> membership;
  id set=nil; // The world membership outlives every snapshot using it.
  id<MTLFence> ready=nil;
  NSArray<id<MTLResource>>* retained=nil;
 };
 static constexpr bool geometryResidency=true,metadataResidency=true;
 uint64_t residencyFrames=0,residencyPeakAllocations=0;
 std::shared_ptr<ResidentGeometry> residentGeometry;

 uint32_t jobCounts[2]={0,0};
 uint64_t directoryEpoch=UINT64_MAX,directoryRevision=UINT64_MAX,frames=0,rebuilds=0;
 static constexpr bool groupHistory=true,groupFrontier=true;
 uint32_t groupHistorySerial=0;
 id<MTLComputePipelineState> cullGroups=nil;
 id<MTLBuffer> survivingGroups[2]={nil,nil};
 uint32_t visibleGroupRead=0;
 id<MTLBuffer> visibleGroups[2][2]={{nil,nil},{nil,nil}};
 static constexpr bool facing=true,hierarchy=true,nearCutout=true,adaptive=true;
 bool fastFragment=true;
 // 8-block cells and 32-quad meshes are the retained measured layout.
 // A 32-lane object group emits at most 32 mesh groups of 128 vertices each.
 static constexpr uint32_t spatialShift=3,spatialBuckets=56,meshQuads=32,clusterQuads=32;
 int32_t directoryCamera[3]={INT32_MIN,INT32_MIN,INT32_MIN};
 std::unique_ptr<AnnealLivePyramid> pyramid;
 std::vector<id<MTLResource>> historyPointers,mutableHistoryPointers;
 id<MTLBuffer> arguments[2]={nil,nil};
 static void require(bool ok,const char* message){if(!ok)throw std::runtime_error(message);}
 static id<MTLBuffer> bytes(id<MTLDevice> dev,const void* data,size_t n){
  auto b=[dev newBufferWithBytes:data length:n options:MTLResourceStorageModeShared];require(b!=nil,"Live scene descriptor allocation");return b;
 }
 // Drop world-sized allocations while retaining compiled pipelines and small
 // frame leases. Encoded command buffers own their previous resources until
 // completion, so leaving a world never recycles in-flight geometry.
 void clearWorld(){
  directoryEpoch=directoryRevision=UINT64_MAX;
  for(int a=0;a<3;a++)directoryCamera[a]=INT32_MIN;
  resources=nil;resourcePointers.clear();residentGeometry.reset();
  historyPointers.clear();mutableHistoryPointers.clear();
  previousGroupFrame.reset();groupBanks=AnnealLiveGroupBanks{};
  groupHistorySerial=visibleGroupRead=0;
  for(int l=0;l<2;l++){
   directories[l]=nil;arguments[l]=nil;
   objectBounds[l]=nil;unitHistories[l]=nil;survivingGroups[l]=nil;
   visibleGroups[l][0]=nil;visibleGroups[l][1]=nil;
   jobCounts[l]=0;
  }
  // These textures contain no world data, but release their resolution-sized
  // memory on leave. Their shader cache stays warm.
  pyramid.reset();
 }
 void initialize(id<MTLDevice> dev){
  // One production terrain layout: 8-block cells, up to 32 quads per mesh,
  // 32 cluster records per object group. Vertex and fragment math are unchanged.
  selector.throughput=true;selector.stableGeometry=true;
#if ANNEAL_DEVELOPMENT
  // Attribution controls do not exist in the player build.
  if(const char* forced=annealDiagnosticValue("ANNEAL_TERRAIN_SCENE_FORCE")){
   require(!strcmp(forced,"forward")||!strcmp(forced,"hierarchy"),"Forced terrain strategy must be forward or hierarchy");
   forcedStrategy=!strcmp(forced,"hierarchy")?1:0;
  }
  if(const char* precise=annealDiagnosticValue("ANNEAL_TERRAIN_SCENE_PRECISE_FRAGMENT"))
   fastFragment=strcmp(precise,"1")!=0;
#endif
  inlineViews=std::make_shared<AnnealLiveViewBanks>(dev,MTLResourceStorageModeShared);
  gpuInlineViews=std::make_shared<AnnealLiveViewBanks>(dev);
  NSError* error=nil;
  auto shaderSource=[&](NSString* name)->NSString*{
   NSString* code=annealBundledSceneShader(name);
   require(code!=nil,"Bundled terrain shader is missing");return code;
  };
  NSString* common=shaderSource(@"shading.metal");
  NSString* scene=shaderSource(@"live_scene.metal");
  NSString* visibility=[[NSString stringWithUTF8String:AnnealOcclusionTestMSL]
    stringByReplacingOccurrencesOfString:@"(span>>level)>8" withString:@"(span>>level)>2"];
  auto library=annealReferenceLibrary(dev,[[visibility stringByAppendingString:common] stringByAppendingString:scene],&error);
  require(library!=nil,error.description.UTF8String);
  id<MTLLibrary> fragmentLibrary=library;
  if(fastFragment){
   NSString* guard=shaderSource(@"feedback_alpha_guard.metal");
   auto options=annealReferenceOptions();options.preserveInvariance=NO;annealSetMath(options,2,true);
   NSString* code=[@"#pragma METAL fp contract(on)\n#define ANNEAL_LIVE_FAST_FRAGMENT 1\n"
     stringByAppendingString:[[visibility stringByAppendingString:common]
       stringByAppendingString:[guard stringByAppendingString:scene]]];
   fragmentLibrary=[dev newLibraryWithSource:code options:options error:&error];
   require(fragmentLibrary!=nil,error.description.UTF8String);
  }
  auto compute=[&](NSString* name)->id<MTLComputePipelineState>{
   auto state=[dev newComputePipelineStateWithFunction:[library newFunctionWithName:name] error:&error];
   require(state!=nil,error?error.description.UTF8String:"Terrain compute pipeline is missing");return state;
  };
  prepareView=compute(@"live_prepare_view");
  buildSpatial=compute(@"live_build_spatial");
  buildDirectory=compute(@"live_build_directory");
  orderDirectory=compute(@"live_order_directory");
  resetMeshArgs=compute(@"live_reset_mesh_arguments");
  finalizeMeshArgs=compute(@"live_finalize_mesh_arguments");
  buildObjectBounds=compute(@"live_build_object_bounds");
  cullGroups=compute(@"live_cull_object_groups");
  auto viewDescriptor=[MTLMeshRenderPipelineDescriptor new];
  viewDescriptor.objectFunction=[library newFunctionWithName:@"live_prepare_view_object"];
  viewDescriptor.meshFunction=[library newFunctionWithName:@"live_view_empty_mesh"];
  viewDescriptor.rasterizationEnabled=NO;
  viewDescriptor.maxTotalThreadsPerObjectThreadgroup=1;
  viewDescriptor.maxTotalThreadsPerMeshThreadgroup=1;
  viewDescriptor.colorAttachments[0].pixelFormat=MTLPixelFormatRGBA8Unorm;
  viewDescriptor.depthAttachmentPixelFormat=MTLPixelFormatDepth32Float;
  prepareViewInPass=[dev newRenderPipelineStateWithMeshDescriptor:viewDescriptor
    options:MTLPipelineOptionNone reflection:nil error:&error];
  require(prepareViewInPass!=nil,error.description.UTF8String);
  for(int fogMode=0;fogMode<3;fogMode++){
   bool improvedFog=fogMode>=1,cloudsInFog=fogMode>=2;
   MTLFunctionConstantValues* constants=[MTLFunctionConstantValues new];
   [constants setConstantValue:&improvedFog type:MTLDataTypeBool atIndex:0];
   [constants setConstantValue:&cloudsInFog type:MTLDataTypeBool atIndex:1];
   for(int layer=0;layer<2;layer++){
    auto d=[MTLMeshRenderPipelineDescriptor new];
    d.objectFunction=[library newFunctionWithName:@"live_packed_hierarchy_object"];
    d.meshFunction=[library newFunctionWithName:@"live_packed_mesh"];
    d.fragmentFunction=[fragmentLibrary newFunctionWithName:layer?@"live_cutout":@"live_solid" constantValues:constants error:&error];
    require(d.fragmentFunction!=nil,error?error.description.UTF8String:"Terrain fragment function specialization failed");
    d.maxTotalThreadsPerObjectThreadgroup=32;d.maxTotalThreadsPerMeshThreadgroup=128;
    d.objectThreadgroupSizeIsMultipleOfThreadExecutionWidth=YES;
    d.meshThreadgroupSizeIsMultipleOfThreadExecutionWidth=YES;
    d.payloadMemoryLength=272;d.maxTotalThreadgroupsPerMeshGrid=32;
    d.colorAttachments[0].pixelFormat=MTLPixelFormatRGBA8Unorm;
    d.depthAttachmentPixelFormat=MTLPixelFormatDepth32Float;
    pipelines[fogMode][layer]=[dev newRenderPipelineStateWithMeshDescriptor:d
      options:MTLPipelineOptionNone reflection:nil error:&error];
    require(pipelines[fogMode][layer]!=nil,error.description.UTF8String);
    require(pipelines[fogMode][layer].objectThreadExecutionWidth==32,"Terrain requires a 32-lane object SIMD");
    d.objectFunction=[library newFunctionWithName:@"live_packed_object"];
    forwardPipelines[fogMode][layer]=[dev newRenderPipelineStateWithMeshDescriptor:d
      options:MTLPipelineOptionNone reflection:nil error:&error];
    require(forwardPipelines[fogMode][layer]!=nil,error.description.UTF8String);
    require(forwardPipelines[fogMode][layer].objectThreadExecutionWidth==32,"Terrain forward object SIMD");
   }
  }
  auto d=[MTLDepthStencilDescriptor new];
  d.depthCompareFunction=MTLCompareFunctionGreaterEqual;d.depthWriteEnabled=YES;
  depth=[dev newDepthStencilStateWithDescriptor:d];
  view=[dev newBufferWithLength:192 options:MTLResourceStorageModePrivate];
  require(view!=nil&&depth!=nil,"Terrain frame resources");
  fprintf(stderr,"ANNEAL_NATIVE_SCENE_RENDER_READY embedded=1 cell_blocks=8 mesh_quads=32 group_clusters=32 resident_history=1 fast_fragment=%d shaders_sha256=%s\n",
    int(fastFragment),annealBundledSceneShaderSha256);
 }
 void rebuild(id<MTLDevice> dev,id<MTLCommandBuffer> command,AnnealLiveSectionStore& store,const int32_t* camera){
  bool moved=nearCutout&&(directoryCamera[0]!=(camera[0]>>4)||directoryCamera[1]!=(camera[1]>>4)||directoryCamera[2]!=(camera[2]>>4));
  if(directoryEpoch==store.epoch&&directoryRevision==store.updates&&!moved)return;
  uint64_t phaseStart=cpuTiming?clockNanos():0;
  if(cpuTiming)lastRebuildTiming={};
  auto markStage=[&](uint64_t& destination){
   if(cpuTiming){auto now=clockNanos();destination=now-phaseStart;phaseStart=now;}
  };
  require(store.unsupported==0,"Terrain layout is unsupported; use the original terrain renderer");
  std::vector<uint32_t> ids;
  if(store.sparseUpdates)ids=store.activeIds;
  else{ids.reserve(store.pages.size());for(auto& pair:store.pages)ids.push_back(pair.first);}
  std::sort(ids.begin(),ids.end());
  std::vector<Job> jobs[2];uint64_t capacitySum[2]={0,0};std::vector<SpatialJob> spatialChanged;
  auto sourceLeases=std::make_shared<std::vector<id<MTLResource>>>();
  std::vector<std::pair<AnnealLiveSectionStore::Page*,int>> sourcesToRetire;
  std::vector<id<MTLResource>> spatialOutputs;
  resources=[NSMutableArray new];resourcePointers.clear();historyPointers.clear();mutableHistoryPointers.clear();
  for(int layer=0;layer<2;layer++){
   std::vector<uint32_t> layerIds;for(auto id:ids)if(store.pages.at(id).quads[layer])layerIds.push_back(id);
   if(nearCutout&&layer==1){
    auto distance=[&](uint32_t id){auto& origin=store.pages.at(id).origin;int64_t x=int64_t(origin[0])+8-camera[0],y=int64_t(origin[1])+8-camera[1],z=int64_t(origin[2])+8-camera[2];return x*x+y*y+z*z;};
    std::stable_sort(layerIds.begin(),layerIds.end(),[&](uint32_t a,uint32_t b){return distance(a)<distance(b);});
   }
   for(auto id:layerIds){auto& p=store.pages.at(id);
   uint32_t capacity=std::min(p.quads[layer],(p.quads[layer]+clusterQuads-1u)/clusterQuads+spatialBuckets-1u);
   if(!p.bounds[layer]){
    require(p.vertices[layer]!=nil,"Live scene source page missing");
    sourceLeases->push_back(p.vertices[layer]);sourcesToRetire.emplace_back(&p,layer);
    p.bounds[layer]=[dev newBufferWithLength:size_t(capacity)*64u options:MTLResourceStorageModePrivate];require(p.bounds[layer]!=nil,"Live scene bounds allocation");
    {
     size_t faceBytes=size_t(p.quads[layer])*4u;
     if(linearGeometry)faceBytes=((faceBytes+15u)&~size_t(15u))+size_t(p.quads[layer])*128u;
     p.faces[layer]=[dev newBufferWithLength:faceBytes options:MTLResourceStorageModePrivate];require(p.faces[layer]!=nil,"Live spatial face indices allocation");
     uint32_t bakedQuads=uint32_t((p.sourceBytes[layer]-p.quads[layer]*32u)/128u);
     require(bakedQuads>0u,"Live spatial baked quad count");
     spatialChanged.push_back({p.vertices[layer].gpuAddress,p.bounds[layer].gpuAddress,p.faces[layer].gpuAddress,p.quads[layer],capacity,bakedQuads,store.extendedColors?1u:0u});
     spatialOutputs.push_back(p.bounds[layer]);spatialOutputs.push_back(p.faces[layer]);
    }
   }
   historyPointers.push_back(p.bounds[layer]);
   if(!residentUnitHistory&&(!metadataResidency||layer==0))mutableHistoryPointers.push_back(p.bounds[layer]);
   [resources addObject:p.bounds[layer]];resourcePointers.push_back(p.bounds[layer]);
   {[resources addObject:p.faces[layer]];resourcePointers.push_back(p.faces[layer]);
    uint64_t vertexBase=p.faces[layer].gpuAddress+((uint64_t(p.quads[layer])*4u+15u)&~uint64_t(15u));
    jobs[layer].push_back({vertexBase,p.bounds[layer].gpuAddress,
     {p.origin[0],p.origin[1],p.origin[2],int32_t(id)},{linearGeometry?p.quads[layer]:0u,capacity,uint32_t(p.uploadedTime),0}});capacitySum[layer]+=capacity;
   }
  }}
  markStage(lastRebuildTiming.prepare);
  if(geometryResidency){
   if(@available(macOS 15.0,*)){
   auto next=std::make_shared<ResidentGeometry>();
   next->membership=residentGeometry?residentGeometry->membership:nullptr;
   if(!next->membership)next->membership=std::make_shared<AnnealGeometryResidency>(dev,resourcePointers.size());
   next->membership->update(command,resourcePointers.data(),resourcePointers.size());
   next->set=next->membership->set;
   // Keep the existing immutable snapshot and publication fence. Membership
   // changes are incremental; neither geometry nor draw ordering changes.
   next->retained=[resources copy];next->ready=[dev newFence];
   require(next->ready!=nil,"Terrain geometry publication fence");
   residentGeometry=std::move(next);
   residencyPeakAllocations=std::max(residencyPeakAllocations,uint64_t([(id<MTLResidencySet>)residentGeometry->set allocationCount]));
   // Mutable history uses directly bound buffers, separate from immutable bounds.
#if ANNEAL_DEVELOPMENT
   if(metadataResidency&&rebuilds%64u==0u)fprintf(stderr,"ANNEAL_METADATA_RESIDENCY bounds=%zu tracked_solid=%zu publication_fence=1 history_hazards_tracked=1\n",
    historyPointers.size(),mutableHistoryPointers.size());
   if(rebuilds%64u==0u)fprintf(stderr,"ANNEAL_SCENE_RESIDENCY immutable=%lu tracked_bounds=%zu revision=%llu\n",
    (unsigned long)([(id<MTLResidencySet>)residentGeometry->set allocationCount]-(metadataResidency?historyPointers.size():0)),mutableHistoryPointers.size(),(unsigned long long)store.updates);
#endif
   }else require(false,"Geometry residency unavailable");
  }
  markStage(lastRebuildTiming.residency);
  if(!spatialChanged.empty()){
   auto descriptors=bytes(dev,spatialChanged.data(),spatialChanged.size()*sizeof(SpatialJob));auto enc=trackEncoding(AnnealGpuStages::compute(command,"terrain-spatial-update"));
   require(enc!=nil,"Live spatial build encoder");[enc setComputePipelineState:buildSpatial];[enc setBuffer:descriptors offset:0 atIndex:0];
   [enc useResources:sourceLeases->data() count:sourceLeases->size() usage:MTLResourceUsageRead];
   // Only newly published pages are written. Declaring older geometry writable
   // would add dependencies on terrain that this dispatch never touches.
   if(!spatialOutputs.empty())[enc useResources:spatialOutputs.data() count:spatialOutputs.size() usage:MTLResourceUsageRead|MTLResourceUsageWrite];
   [enc dispatchThreadgroups:MTLSizeMake(spatialChanged.size(),1,1) threadsPerThreadgroup:MTLSizeMake(256,1,1)];finishEncoding(enc);
  }
  markStage(lastRebuildTiming.spatial);
  {
   auto enc=trackEncoding(AnnealGpuStages::compute(command,"terrain-directory"));require(enc!=nil,"Live compact directory encoder");
   // Directory kernels dereference bounds; geometry addresses are only copied.
   if(!historyPointers.empty())[enc useResources:historyPointers.data() count:historyPointers.size() usage:MTLResourceUsageRead];
   for(int l=0;l<2;l++){
    visibleGroups[l][0]=nil;visibleGroups[l][1]=nil;survivingGroups[l]=nil;
    require(capacitySum[l]<=UINT32_MAX,"Live spatial directory capacity overflow");jobCounts[l]=uint32_t(capacitySum[l]);directories[l]=nil;arguments[l]=nil;objectBounds[l]=nil;unitHistories[l]=nil;
    if(jobs[l].empty())continue;
    // Fresh descriptor and argument buffers are retained by their commands.
    // Later updates never overwrite an in-flight directory.
    directories[l]=[dev newBufferWithLength:capacitySum[l]*sizeof(Job) options:MTLResourceStorageModePrivate];
    arguments[l]=[dev newBufferWithLength:16 options:MTLResourceStorageModeShared];require(directories[l]&&arguments[l],"Live spatial directory allocation");
    if(residentUnitHistory){
     // A fresh directory has fresh history. Older command buffers retain their
     // directly bound history buffers; CPU never rewrites any submitted range.
     unitHistories[l]=[dev newBufferWithLength:capacitySum[l]*8u options:MTLResourceStorageModeShared];
     require(unitHistories[l]!=nil,"Dense unit history allocation");
     memset(unitHistories[l].contents,0,unitHistories[l].length);
    }
    if(groupHistory){
     size_t groups=(capacitySum[l]+31u)/32u;
     for(int bank=0;bank<2;bank++){
      visibleGroups[l][bank]=[dev newBufferWithLength:16u+groups*4u options:MTLResourceStorageModeShared];
      require(visibleGroups[l][bank]!=nil,"Visible group list allocation");
      auto header=(uint32_t*)visibleGroups[l][bank].contents;
      header[0]=0u;header[1]=header[2]=1u;header[3]=0u;
     }
    }
    if(groupFrontier){
     size_t groups=(capacitySum[l]+31u)/32u;
     survivingGroups[l]=[dev newBufferWithLength:16u+groups*4u options:MTLResourceStorageModePrivate];
     require(survivingGroups[l]!=nil,"Surviving group frontier allocation");
    }
    auto pages=bytes(dev,jobs[l].data(),jobs[l].size()*sizeof(Job));
    [enc setBuffer:arguments[l] offset:0 atIndex:10];
    if(nearCutout){
     uint32_t pageCount=uint32_t(jobs[l].size());
     [enc setComputePipelineState:orderDirectory];[enc setBuffer:pages offset:0 atIndex:0];[enc setBytes:&pageCount length:4 atIndex:8];
     [enc dispatchThreadgroups:MTLSizeMake(1,1,1) threadsPerThreadgroup:MTLSizeMake(32,1,1)];
    }else{
     [enc setComputePipelineState:resetMeshArgs];
     [enc dispatchThreadgroups:MTLSizeMake(1,1,1) threadsPerThreadgroup:MTLSizeMake(1,1,1)];
    }
    [enc memoryBarrierWithScope:MTLBarrierScopeBuffers];
    [enc setComputePipelineState:buildDirectory];[enc setBuffer:pages offset:0 atIndex:0];[enc setBuffer:directories[l] offset:0 atIndex:9];
    [enc dispatchThreadgroups:MTLSizeMake(jobs[l].size(),1,1) threadsPerThreadgroup:MTLSizeMake(32,1,1)];[enc memoryBarrierWithScope:MTLBarrierScopeBuffers];
    [enc setComputePipelineState:finalizeMeshArgs];[enc dispatchThreadgroups:MTLSizeMake(1,1,1) threadsPerThreadgroup:MTLSizeMake(1,1,1)];
    if(objectBroad){
     [enc memoryBarrierWithScope:MTLBarrierScopeBuffers];
     size_t groups=(capacitySum[l]+31u)/32u;
     objectBounds[l]=[dev newBufferWithLength:groups*48u options:MTLResourceStorageModePrivate];
     require(objectBounds[l]!=nil,"Object broad bounds allocation");
     [enc setComputePipelineState:buildObjectBounds];[enc setBuffer:directories[l] offset:0 atIndex:0];
     [enc setBuffer:arguments[l] offset:12 atIndex:9];[enc setBuffer:objectBounds[l] offset:0 atIndex:15];
     [enc dispatchThreadgroups:MTLSizeMake(groups,1,1) threadsPerThreadgroup:MTLSizeMake(32,1,1)];
     [enc memoryBarrierWithScope:MTLBarrierScopeBuffers];
    }
   }
   // Reading newly built bounds orders this encoder after spatial publication.
   // Its fence publishes the completed directory and geometry to the draw.
   // A fresh fence is never updated again after this revision is published.
   if(residentGeometry)[enc updateFence:residentGeometry->ready];
   finishEncoding(enc);
#if ANNEAL_DEVELOPMENT
   if(jobCounts[0]+jobCounts[1]){
    id<MTLBuffer> a=arguments[0],b=arguments[1];uint64_t revision=store.updates;bool log=rebuilds%64u==0u;
    if(log)[command addCompletedHandler:^(id<MTLCommandBuffer> cb){if(cb.status==MTLCommandBufferStatusCompleted)fprintf(stderr,"ANNEAL_SPATIAL_DIRECTORY revision=%llu solid=%u cutout=%u\n",(unsigned long long)revision,a?((const uint32_t*)a.contents)[3]:0,b?((const uint32_t*)b.contents)[3]:0);}];
   }
#endif
  }
  markStage(lastRebuildTiming.directory);
  if(!sourcesToRetire.empty()){
   // Only the one-time spatial build reads these immutable source copies.
   // Retire CPU ownership now; the completion lease keeps every encoded read
   // alive. Original vanilla geometry remains available for safe fallback.
   [command addCompletedHandler:^(id<MTLCommandBuffer> completed){sourceLeases->clear();}];
   for(auto [page,layer]:sourcesToRetire){
    uint64_t bytes=page->vertices[layer].length;
    page->vertices[layer]=nil;page->bytes-=bytes;store.residentBytes-=bytes;
   }
  }
  if(groupHistory){visibleGroupRead=0u;groupHistorySerial=0u;previousGroupFrame.reset();}
  directoryEpoch=store.epoch;directoryRevision=store.updates;for(int a=0;a<3;a++)directoryCamera[a]=camera[a]>>4;++rebuilds;
  markStage(lastRebuildTiming.retire);
 }
 bool encode(id<MTLDevice> dev,AnnealLiveSectionStore& store,const AnnealTerrainLiveInputs& input){
  trackEncoding(input.encoder);fault("before");
  return encodeOne(dev,store,input);
 }
 bool encodeOne(id<MTLDevice> dev,AnnealLiveSectionStore& store,const AnnealTerrainLiveInputs& input){
  continuationEncoder=nil;
  if(!prepareView)initialize(dev);
  uint64_t cpuStart=cpuTiming?clockNanos():0,oldRebuilds=rebuilds,rebuildNs=0;
  if(residentGeometry)residentGeometry->membership->reap();
  // Fresh buffers before the 32-bit generation can repeat. No CPU overwrites
  // of in-flight history; normal directory retirement owns the old buffers.
  if(groupFrontier&&groupHistorySerial==UINT32_MAX)directoryRevision=UINT64_MAX;
  require(input.color.pixelFormat==MTLPixelFormatRGBA8Unorm&&input.depth.pixelFormat==MTLPixelFormatDepth32Float&&input.color.sampleCount==1,"Live scene attachment format");
  int32_t camera[3]={0,0,0};
  if(nearCutout||adaptive){void* base=input.uniforms[0].contents;require(base!=nullptr&&input.offsets[0]+12<=input.uniforms[0].length,"Near CUTOUT needs CPU-authored global uniforms");memcpy(camera,(const char*)base+input.offsets[0],12);}
  AnnealLiveModeSelector::Plan selection{hierarchy,false,0,0};
  if(adaptive&&forcedStrategy<0){
   float modelView[16],direction[3];void* base=input.uniforms[2].contents;
   require(base&&input.offsets[2]+sizeof(modelView)<=input.uniforms[2].length,"Adaptive view uniforms");
   memcpy(modelView,(const char*)base+input.offsets[2],sizeof(modelView));
   float norm=sqrtf(modelView[2]*modelView[2]+modelView[6]*modelView[6]+modelView[10]*modelView[10]);
   require(std::isfinite(norm)&&norm>0,"Adaptive camera direction");
   direction[0]=modelView[2]/norm;direction[1]=modelView[6]/norm;direction[2]=modelView[10]/norm;
   selection=selector.next(store.epoch,store.updates,store.residentQuads,camera,direction,store.frameNow,store.sampleNanos);
  }
  if(forcedStrategy>=0)selection.hierarchy=forcedStrategy==1;
  bool useHierarchy=selection.hierarchy;
  bool directoryPoseCurrent=!nearCutout||(directoryCamera[0]==(camera[0]>>4)&&directoryCamera[1]==(camera[1]>>4)&&directoryCamera[2]==(camera[2]>>4));
  bool inlineFrame=inlinePass&&input.encoder&&!useHierarchy&&(!nearCutout||nearInline)&&directoryPoseCurrent
   &&directoryEpoch==store.epoch&&directoryRevision==store.updates;
  bool bankedHierarchy=hierarchyInlineFirst&&useHierarchy;
  bool inlineFirst=hierarchyInlineFirst&&bankedHierarchy&&input.encoder&&directoryPoseCurrent&&directoryEpoch==store.epoch&&directoryRevision==store.updates;
  bool inPassGpuView=hierarchyGpuView&&inlineFirst;
  bool cpuPreparedView=inlineFrame;
  bool keepPrefix=inlineFrame||inlineFirst;
  if(!keepPrefix&&input.encoder)finishEncoding(input.encoder);
  if(!keepPrefix){uint64_t begin=cpuTiming?clockNanos():0;rebuild(dev,input.command,store,camera);if(cpuTiming)rebuildNs=clockNanos()-begin;}
  if(residentGeometry){
   ++residencyFrames;
   auto retained=residentGeometry;
   if(@available(macOS 15.0,*)){[input.command useResidencySet:retained->set];}
   else require(false,"Geometry residency unavailable");
   [input.command addCompletedHandler:^(id<MTLCommandBuffer> cb){(void)retained;}];
  }
  id<MTLBuffer> frameView=view;
  if(cpuPreparedView){
   auto retained=inlineViews;uint32_t index=retained->acquire();frameView=retained->buffers[index];
   prepareCpuView(frameView,input);
   [input.command addCompletedHandler:^(id<MTLCommandBuffer> cb){retained->release(index);}];
  }
  else if(hierarchyGpuView&&useHierarchy){
   auto retained=gpuInlineViews;uint32_t index=retained->acquire();frameView=retained->buffers[index];
   [input.command addCompletedHandler:^(id<MTLCommandBuffer> cb){retained->release(index);}];
  }
  // These per-frame aliases avoid touching any original double-buffered
  // headers. The producer and the following consumer each retain a lease.
  id<MTLBuffer> previousGroups[2]={visibleGroups[0][visibleGroupRead],visibleGroups[1][visibleGroupRead]};
  id<MTLBuffer> nextGroups[2]={visibleGroups[0][visibleGroupRead^1u],visibleGroups[1][visibleGroupRead^1u]};
  id<MTLBuffer> frameSurvivors[2]={survivingGroups[0],survivingGroups[1]};
  std::shared_ptr<AnnealLiveGroupBanks::Frame> frameGroups;
  if(bankedHierarchy){
   auto previous=previousGroupFrame;
   frameGroups=groupBanks.acquire(dev,jobCounts);
   for(int layer=0;layer<2;layer++){
    if(previous)previousGroups[layer]=previous->visible[layer];
    nextGroups[layer]=frameGroups->visible[layer];
    frameSurvivors[layer]=frameGroups->surviving[layer];
   }
   auto produced=frameGroups;
   [input.command addCompletedHandler:^(id<MTLCommandBuffer> cb){(void)previous;(void)produced;}];
  }
  id<MTLBuffer> frameArguments[2]={arguments[0],arguments[1]};
  uint32_t frame[4]={uint32_t(store.frameNow),uint32_t(store.fadeMillis),uint32_t(facing),0};
  if(!cpuPreparedView&&!inPassGpuView){
  auto compute=trackEncoding(AnnealGpuStages::compute(input.command,"terrain-view-visibility"));require(compute!=nil,"Live scene view encoder");
  [compute setComputePipelineState:prepareView];
  [compute setBuffer:input.uniforms[1] offset:input.offsets[1] atIndex:1];[compute setBuffer:input.uniforms[2] offset:input.offsets[2] atIndex:2];[compute setBuffer:frameView offset:0 atIndex:7];
  [compute dispatchThreadgroups:MTLSizeMake(1,1,1) threadsPerThreadgroup:MTLSizeMake(1,1,1)];

  if(groupHistory&&useHierarchy){
   // Reset only the next list in the existing frame compute encoder.
   // Direct bindings track its previous GPU reads; no CPU rewrite or wait.
   [compute setComputePipelineState:resetMeshArgs];
   for(int l=0;l<2;l++)if(jobCounts[l]){
    [compute setBuffer:nextGroups[l] offset:0 atIndex:10];
    [compute dispatchThreadgroups:MTLSizeMake(1,1,1) threadsPerThreadgroup:MTLSizeMake(1,1,1)];
    if(groupFrontier){
     [compute setBuffer:frameSurvivors[l] offset:0 atIndex:10];
     [compute dispatchThreadgroups:MTLSizeMake(1,1,1) threadsPerThreadgroup:MTLSizeMake(1,1,1)];
    }
   }
  }
  finishEncoding(compute);
  }
  float pyramidDepthDecode=useHierarchy?AnnealPassFusion::worldDepthDecode(input.color,input.depth):1.0f;
  if(useHierarchy&&(!pyramid||pyramid->width*pyramid->scale!=input.color.width||pyramid->height*pyramid->scale!=input.color.height||pyramid->depthDecode!=pyramidDepthDecode)){
   uint32_t scale=(input.color.width%2==0&&input.color.height%2==0)?2u:1u;
   pyramid=std::make_unique<AnnealLivePyramid>(dev,uint32_t(input.color.width),uint32_t(input.color.height),scale,pyramidDepthDecode);pyramid->useFused=true;
  }
  if(inPassGpuView){
   // A zero-mesh object task writes the same view as live_prepare_view.
   // The buffer barrier stays before fragment/tile stages and does not split
   // the render pass. Each frame owns its view until GPU completion.
   auto encoder=input.encoder;
   [encoder setRenderPipelineState:prepareViewInPass];
   [encoder setObjectBuffer:input.uniforms[1] offset:input.offsets[1] atIndex:1];
   [encoder setObjectBuffer:input.uniforms[2] offset:input.offsets[2] atIndex:2];
   [encoder setObjectBuffer:frameView offset:0 atIndex:7];
   [encoder drawMeshThreadgroups:MTLSizeMake(1,1,1) threadsPerObjectThreadgroup:MTLSizeMake(1,1,1) threadsPerMeshThreadgroup:MTLSizeMake(1,1,1)];
   id<MTLResource> resources[]={frameView};
   [encoder memoryBarrierWithResources:resources count:1 afterStages:MTLRenderStageObject beforeStages:MTLRenderStageObject|MTLRenderStageMesh];
   ++hierarchyGpuViewFrames;
  }
  auto draw=[&](uint32_t phase){
  frame[3]=phase|((uint32_t(frames)&0x00ffffffu)<<8u);
  auto pass=[MTLRenderPassDescriptor new];pass.colorAttachments[0].texture=input.color;pass.colorAttachments[0].loadAction=MTLLoadActionLoad;pass.colorAttachments[0].storeAction=MTLStoreActionStore;
  pass.depthAttachment.texture=input.depth;pass.depthAttachment.loadAction=MTLLoadActionLoad;pass.depthAttachment.storeAction=MTLStoreActionStore;
  bool reuse=inlineFrame||(inlineFirst&&phase==1u);
  auto enc=trackEncoding(reuse?input.encoder:AnnealGpuStages::render(input.command,pass,phase==0u?"terrain-forward":phase==1u?"terrain-previous-visible":"terrain-survivors"));require(enc!=nil,"Live scene render encoder");
  [enc setViewport:AnnealPassFusion::viewport(input.color.width,input.color.height)];[enc setScissorRect:input.scissor];
  [enc setFrontFacingWinding:MTLWindingClockwise];[enc setCullMode:MTLCullModeBack];[enc setDepthStencilState:depth];
  if(residentGeometry){
   [enc waitForFence:residentGeometry->ready beforeStages:MTLRenderStageObject|MTLRenderStageMesh];
   if(!metadataResidency&&!historyPointers.empty())[enc useResources:historyPointers.data() count:historyPointers.size() usage:MTLResourceUsageRead stages:MTLRenderStageObject|MTLRenderStageMesh];
  }else if(!resourcePointers.empty())[enc useResources:resourcePointers.data() count:resourcePointers.size() usage:MTLResourceUsageRead stages:(MTLRenderStageObject|MTLRenderStageMesh)];
  if(useHierarchy){
   uint32_t params[4]={pyramid->width,pyramid->height,uint32_t(pyramid->levels.size()),0};[enc setObjectBytes:params length:16 atIndex:10];[enc setObjectTexture:pyramid->texture atIndex:0];
  }
  [enc setObjectBuffer:input.uniforms[0] offset:input.offsets[0] atIndex:2];[enc setObjectBuffer:frameView offset:0 atIndex:7];[enc setObjectBytes:frame length:16 atIndex:8];
  [enc setMeshBuffer:input.uniforms[0] offset:input.offsets[0] atIndex:2];[enc setMeshBuffer:frameView offset:0 atIndex:7];[enc setMeshBytes:frame length:16 atIndex:8];
  [enc setMeshTexture:input.textures[0] atIndex:4];[enc setMeshSamplerState:input.samplers[0] atIndex:4];
  for(int u=0;u<4;u++)[enc setFragmentBuffer:input.uniforms[u] offset:input.offsets[u] atIndex:u];
  int fogMode=input.improvedFog?(input.cloudsInFog?2:1):0;
  float depthDecode=AnnealPassFusion::worldDepthDecode(input.color,input.depth);
  [enc setFragmentBytes:&depthDecode length:sizeof(float) atIndex:4];
  [enc setFragmentTexture:input.textures[1] atIndex:5];[enc setFragmentSamplerState:input.samplers[1] atIndex:5];
  if(fogMode>=1){
   require(input.skyTexture!=nil,"Improved fog sky texture missing");
   [enc setFragmentTexture:input.skyTexture atIndex:6];
  }
  if(fogMode==2){
   require(input.cloudsTexture!=nil&&input.cloudsDepthTexture!=nil,"Clouds-in-fog textures missing");
   [enc setFragmentTexture:input.cloudsTexture atIndex:7];
   [enc setFragmentTexture:input.cloudsDepthTexture atIndex:8];
  }
  // Preserve SOLID-before-CUTOUT within each visibility phase.
  for(int layer=0;layer<2;layer++)if(jobCounts[layer]){
   AnnealGpuStages::pipeline(enc,layer==0?@"native-SOLID":@"native-CUTOUT");

   [enc setRenderPipelineState:!useHierarchy?forwardPipelines[fogMode][layer]:pipelines[fogMode][layer]];[enc setObjectBuffer:directories[layer] offset:0 atIndex:0];[enc setMeshBuffer:directories[layer] offset:0 atIndex:0];
    if(objectBroad)[enc setObjectBuffer:objectBounds[layer] offset:0 atIndex:15];
    if(residentUnitHistory)[enc setObjectBuffer:unitHistories[layer] offset:0 atIndex:16];
    if(groupHistory&&useHierarchy){
     [enc setObjectBuffer:previousGroups[layer] offset:16 atIndex:17];
     [enc setObjectBuffer:nextGroups[layer] offset:0 atIndex:18];
    }
    if(groupFrontier&&useHierarchy){
     uint32_t stamps[2]={groupHistorySerial+1u,groupHistorySerial};
     [enc setObjectBuffer:frameSurvivors[layer] offset:16 atIndex:19];
     [enc setObjectBytes:stamps length:8 atIndex:20];
    }
    id<MTLBuffer> dispatchArguments=groupHistory&&useHierarchy&&phase==1u
       ?previousGroups[layer]
       :groupFrontier&&useHierarchy&&phase==2u?frameSurvivors[layer]:frameArguments[layer];

   [enc setObjectBuffer:frameArguments[layer] offset:12 atIndex:9];
   [enc drawMeshThreadgroupsWithIndirectBuffer:dispatchArguments indirectBufferOffset:0
     threadsPerObjectThreadgroup:MTLSizeMake(32,1,1) threadsPerMeshThreadgroup:MTLSizeMake(128,1,1)];
  }
  // No compute may follow the retained render encoder.
  if(inlineFirst&&phase==1u){[enc setColorStoreAction:MTLStoreActionStore atIndex:0];[enc setDepthStoreAction:MTLStoreActionStore];}
  bool continueGame=hierarchyContinuation&&useHierarchy&&phase==2u;
  if(continueGame){continuationEncoder=enc;++hierarchyContinuationFrames;}
  else if(!inlineFrame)finishEncoding(enc);
  };
  if(useHierarchy){
   draw(1u);fault("after-first");auto build=trackEncoding(AnnealGpuStages::compute(input.command,"terrain-depth-pyramid"));require(build!=nil,"Live pyramid encoder");pyramid->encode(build,input.depth);

   if(groupFrontier){
    // Reuse the pyramid encoder: one compute lane per object group, rather
    // than launching an entire 32-lane object group merely to reject it.
    [build memoryBarrierWithScope:MTLBarrierScopeTextures|MTLBarrierScopeBuffers];
    [build setComputePipelineState:cullGroups];
    [build setBuffer:input.uniforms[0] offset:input.offsets[0] atIndex:2];
    [build setBuffer:frameView offset:0 atIndex:7];
    uint32_t params[4]={pyramid->width,pyramid->height,uint32_t(pyramid->levels.size()),0};
    [build setBytes:params length:16 atIndex:10];[build setTexture:pyramid->texture atIndex:0];
    for(int l=0;l<2;l++)if(jobCounts[l]){
     [build setBuffer:arguments[l] offset:12 atIndex:9];
     [build setBuffer:objectBounds[l] offset:0 atIndex:15];
     [build setBuffer:frameSurvivors[l] offset:0 atIndex:19];
     size_t count=(size_t(jobCounts[l])+31u)/32u;
     [build dispatchThreadgroups:MTLSizeMake((count+63u)/64u,1,1) threadsPerThreadgroup:MTLSizeMake(64,1,1)];
    }
   }
   finishEncoding(build);draw(2u);
   if(bankedHierarchy)previousGroupFrame=frameGroups;
   else if(groupHistory)visibleGroupRead^=1u;
   if(inlineFirst)++hierarchyInlineFirstFrames;
   if(groupFrontier)++groupHistorySerial;

  }
  else draw(0u);
  fault("after-terrain");
  ++frames;if(inlineFrame)++inlineFrames;
#if ANNEAL_DEVELOPMENT
  if(frames==4096||frames%16384==0)fprintf(stderr,"ANNEAL_INLINE_PASS_COUNTS inline=%llu total=%llu\n",(unsigned long long)inlineFrames,(unsigned long long)frames);
#endif
  saveCpuTiming(input,store,cpuStart,rebuildNs,oldRebuilds,inlineFrame);
  return inlineFrame||continuationEncoder!=nil;
 }
 void report(){
  if(hierarchyGpuView)fprintf(stderr,"ANNEAL_HIERARCHY_GPU_VIEW frames=%llu zero_geometry=1 cpu_view=0\n",
   (unsigned long long)hierarchyGpuViewFrames);
  if(hierarchyInlineFirst)fprintf(stderr,"ANNEAL_HIERARCHY_INLINE_FIRST kept=%llu shader_changes=0 completion_and_reader_leases=1\n",
   (unsigned long long)hierarchyInlineFirstFrames);
  if(hierarchyContinuation)fprintf(stderr,"ANNEAL_HIERARCHY_CONTINUATION kept=%llu shader_changes=0 attachment_changes=0\n",
   (unsigned long long)hierarchyContinuationFrames);

  if(geometryResidency)fprintf(stderr,"ANNEAL_SCENE_RESIDENCY_DONE frames=%llu peak_allocations=%llu metadata=%u\n",
   (unsigned long long)residencyFrames,(unsigned long long)residencyPeakAllocations,unsigned(metadataResidency));
  if(cpuTiming&&!cpuTimings.empty()){
   const char* path=annealBundleValue("ANNEAL_TERRAIN_SCENE_TIMING");std::ofstream out(path);
   if(!out)throw std::runtime_error("Native scene timing output");
   out<<"sample_ns,frame,cpu_start_ns,rebuild_ns,encode_ns,publish_ns,updates,rebuilt,inlined,prepare_ns,residency_ns,spatial_ns,directory_ns,retire_ns\n";
   for(const auto& row:cpuTimings)out<<row.sample<<','<<row.frame<<','<<row.start<<','<<row.rebuild<<','<<row.encode<<','<<row.publish<<','<<row.updates<<','<<row.rebuilt<<','<<row.inlined<<','<<row.stages.prepare<<','<<row.stages.residency<<','<<row.stages.spatial<<','<<row.stages.directory<<','<<row.stages.retire<<'\n';
   out.close();fprintf(stderr,"ANNEAL_SCENE_CPU_TIMING rows=%zu path=%s\n",cpuTimings.size(),path);
  }
  if(frames)fprintf(stderr,"ANNEAL_NATIVE_SCENE_RENDER_DONE frames=%llu directory_rebuilds=%llu jobs_solid=%u jobs_cutout=%u view_banks_peak=%u\n",(unsigned long long)frames,(unsigned long long)rebuilds,jobCounts[0],jobCounts[1],inlineViews?inlineViews->peakCount():0u);}
};
