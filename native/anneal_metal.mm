#include <unordered_set>
// Anneal's native Metal backend.
#import <Foundation/Foundation.h>
#import <AppKit/AppKit.h>
#import <Metal/Metal.h>
#import <QuartzCore/CAMetalLayer.h>
#include <jni.h>
#include <algorithm>
#include <cstddef>
#include <cstdint>
#include "anneal_bundle.h"
#include "anneal_bundle_shaders.h"
#include "anneal_shader_policy.h"
#include <cstring>
#include <stdexcept>
#include <vector>
#include <mutex>
#if ANNEAL_DEVELOPMENT
#include "anneal_metric_capture.h"
#endif
#include <chrono>
#include <atomic>
#include "anneal_preview_queue.h"
#include "anneal_overlay_query.h"
#include <deque>
#include <set>
#include <pthread/qos.h>
#include "anneal_gpu_indexed_icb.h"
#include "anneal_gpu_stages.h"
#include "anneal_scoped_clear.h"
#include "anneal_pass_fusion.h"
#include "anneal_gpu_keep_warm.h"
#include "anneal_completion_fence.h"
#include "anneal_rgss.h"
#include "anneal_occlusion.h"
#include "anneal_terrain_live_api.h"
#include "anneal_live_sections.h"
#include "anneal_live_scene_renderer.h"

static AnnealLiveSectionStore liveSections;
static AnnealLiveSceneRenderer liveSceneRenderer;
struct AnnealTerrainFailure:std::runtime_error {using std::runtime_error::runtime_error;};
static id<MTLDevice> device;
static id<MTLCommandQueue> queue;
static id<MTLCommandBuffer> command;
static id<MTLCommandBuffer> lastSubmitted;
static AnnealCompletionFence *commandFence,*lastSubmittedFence;
static NSMutableArray* commandRetainedObjects;
static uint64_t argumentTableAllocations=0;
#if ANNEAL_DEVELOPMENT
static int privateArenaPassKind=0;
static bool privateArenaDropDraw=false;
static uint64_t privateArenaSkipped[4]={};
static int privateArenaKnockout(){
    static int value=[] {const char* v=annealDiagnosticValue("ANNEAL_ARENA_KNOCKOUT");if(!v)return 0;
        return !strcmp(v,"sky")?1:!strcmp(v,"hand")?2:!strcmp(v,"hud")?3:!strcmp(v,"vignette")?4:!strcmp(v,"all-aux")?5:0;}();
    return value;
}
static bool skipArenaDraw(){if(!privateArenaDropDraw)return false;privateArenaSkipped[std::clamp(privateArenaPassKind,0,3)]++;return true;}
#else
static constexpr bool skipArenaDraw(){return false;}
#endif

static bool asyncSubmission=false,presentQueued=false,deferFences=false;
static bool lateDrawable=false,submitBeforeDrawable=false,drawablePending=false;
// Uncapped preview (op 91): frames render as fast as the game can; the display gets the newest
// finished frame through ordinary VSync presentation, at most two queued. A frame skips the drawable
// (and its final blit) when two presents are already waiting, so the render thread never blocks on
// the display. At most three frames are in flight on the GPU. The physical display only ever sees
// synchronized presents at up to its refresh rate.
static bool uncappedPreview=false,previewSkip=false;
// Two current-epoch tickets; watchdog retirement does not prove old drawable completion.
// Process lifetime: a late Metal callback must not access a destroyed mutex during static teardown.
static AnnealPreviewQueue<>& previewQueue=*new AnnealPreviewQueue<>;
static id<MTLCommandBuffer> previewInflight[3];
static int previewSlot=0;
static uint64_t previewFrames=0,previewPresented=0,previewSkipped=0,previewResets=0;
static std::atomic<bool> gpuFailed=false;
static std::string gpuFailure;
static std::mutex failureMutex;
static id<MTLRenderCommandEncoder> render;
static CAMetalLayer *layer;
static __weak NSView *surfaceView;
static id<CAMetalDrawable> drawable;
static id<MTLBuffer> indexBuffer;
static MTLIndexType indexType;
static NSUInteger indexBytes=2;
static MTLPrimitiveType primitive=MTLPrimitiveTypeTriangle;
static bool passDepth=false,passStencil=false,passNoPark=false;
// Attachment formats of the current render pass (pipelines created inside a pass must match them).
static MTLPixelFormat passColorFormat0=MTLPixelFormatInvalid,passDepthFormat=MTLPixelFormatInvalid,passStencilFormat=MTLPixelFormatInvalid;
static bool triangleFan=false;
static NSMutableDictionary<NSNumber*,id<MTLBuffer>> *fanIndices;
static NSUInteger passWidth,passHeight;
@class AnnealPipeline;
static AnnealPipeline *currentPipeline;
static bool gpuIndexedIcb=false;
static AnnealGpuIndexedCommands gpuIndexedCommands;
static AnnealOcclusion occlusion;
static uint32_t completedGpuIndexedErrors=0;
static uint64_t bufferAllocations=0;
static id<MTLRenderPipelineState> surfaceBlitPipeline;
static id<MTLTexture> textureBindings[32];
static id<MTLSamplerState> samplerBindings[16];
struct AnnealTexelViewKey {
    uintptr_t buffer;
    MTLPixelFormat format;
    NSUInteger offset;
    NSUInteger length;
    bool operator==(const AnnealTexelViewKey& o) const {
        return buffer==o.buffer&&format==o.format&&offset==o.offset&&length==o.length;
    }
};
static std::vector<std::pair<AnnealTexelViewKey,__strong id<MTLTexture>>> texelViewCache;
static void annealEvictTexelViews(uintptr_t buffer){
    if(texelViewCache.empty())return;
    texelViewCache.erase(std::remove_if(texelViewCache.begin(),texelViewCache.end(),
        [buffer](const auto& item){return item.first.buffer==buffer;}),texelViewCache.end());
}
static const bool terrainSceneConfigured=annealBundleValue("ANNEAL_TERRAIN_SCENE_RENDER")!=nullptr;
static bool terrainLiveConfigured=terrainSceneConfigured;
static bool terrainLiveDrawn=false;
static uint64_t terrainLiveFrame=0;
static MTLRenderPassDescriptor* livePass;
static MTLScissorRect liveScissor;
static MTLViewport liveViewport;
static id<MTLBuffer> liveBindings[32];
static NSUInteger liveOffsets[32];
static NSData* livePushConstants;
#if ANNEAL_DEVELOPMENT
static bool recordingMetrics=false;
static jlong commandFrame=0,submissionNumber=0,commandDraws=0;
static std::vector<jlong> metricValues;
static std::vector<jlong> cpuMetricValues;
static uint64_t metricGeneration=0;
#else
static constexpr bool recordingMetrics=false;
#endif
static jlong currentFrame=0;
static std::mutex metricsMutex;
static std::vector<jlong> presentationValues;
// Absolute index of presentationValues[0]. Continuous recording drains old rows while
// presentation callbacks still hold absolute indices of newer rows.
static size_t presentationBase=0;
static bool recordPresentations=false;
static uint64_t presentationGeneration=0;
static constexpr size_t presentationObserverRows=4096;
static size_t presentationLimit(){return 14*(recordingMetrics?524288u:presentationObserverRows);}
static void presentedSample(size_t index,uint64_t generation,jlong time){
    std::lock_guard<std::mutex> guard(metricsMutex);
    if(generation!=presentationGeneration||index<presentationBase||index-presentationBase+5>=presentationValues.size())return;
    size_t row=index-presentationBase;
    presentationValues[row+3]=time;presentationValues[row+5]=1;
}
static size_t currentPresentationIndex=SIZE_MAX;
static std::atomic<int64_t> gameWindowNumber{0};   // the game window's number, cached on the main thread (display guard)
static uint64_t currentPresentationGeneration=0;
static jlong currentFrameHost=0;
static jlong cpuNanos(){return std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now().time_since_epoch()).count();}
#if ANNEAL_DEVELOPMENT
static jlong frameCpu[7]={};
static uint64_t terrainCounterStart[2]={};
static constexpr size_t cpuMetricStride=13;
static void flushCpuFrame(){
    uint64_t terrainCounters[]={gpuIndexedCommands.encodedGroups,gpuIndexedCommands.allocations};
    if(recordingMetrics&&currentFrame&&cpuMetricValues.size()<cpuMetricStride*524288){
        cpuMetricValues.push_back(currentFrame);cpuMetricValues.insert(cpuMetricValues.end(),frameCpu,frameCpu+7);
        cpuMetricValues.insert(cpuMetricValues.end(),3,0);   // reserved slots 8-10
        for(int i=0;i<2;i++)cpuMetricValues.push_back((jlong)(terrainCounters[i]-terrainCounterStart[i]));
    }
    std::copy(terrainCounters,terrainCounters+2,terrainCounterStart);
    std::fill(frameCpu,frameCpu+7,0);
}
#endif
static inline jlong metricStart(){
#if ANNEAL_DEVELOPMENT
    return recordingMetrics?cpuNanos():0;
#else
    return 0;
#endif
}
static inline void metricSpan(jlong start,int timeSlot,int countSlot=-1){
#if ANNEAL_DEVELOPMENT
    if(start){frameCpu[timeSlot]+=cpuNanos()-start;if(countSlot>=0)frameCpu[countSlot]++;}
#endif
}
static inline void metricDraws(jlong count){
#if ANNEAL_DEVELOPMENT
    commandDraws+=count;
#endif
}

@interface AnnealArgumentSnapshot : NSObject
@property(nonatomic,strong) id<MTLBuffer> buffer;
@property(nonatomic,strong) NSArray *resources;
@end
@implementation AnnealArgumentSnapshot
@end
@interface AnnealTextureArguments : NSObject {
@public
    uint32_t textureMask,samplerMask;
    id<MTLArgumentEncoder> encoder;
    id<MTLTexture> textures[32];
    id<MTLSamplerState> samplers[16];
    AnnealArgumentSnapshot *snapshot;
}
@end
@implementation AnnealTextureArguments
@end

static AnnealTextureArguments* makeTextureArguments(id<MTLFunction> function,NSDictionary* shader){
    uint32_t textures=[shader[@"icb_texture_mask"] unsignedIntValue],samplers=[shader[@"icb_sampler_mask"] unsignedIntValue];
    if(!(textures|samplers))return nil;
    AnnealTextureArguments* table=[AnnealTextureArguments new];table->textureMask=textures;table->samplerMask=samplers;
    table->encoder=[function newArgumentEncoderWithBufferIndex:29];
    if(!table->encoder||!table->encoder.encodedLength)throw std::runtime_error("Texture argument encoder missing");
    return table;
}
@interface AnnealPipeline : NSObject
@property(nonatomic,copy) NSString *name;
@property(nonatomic,strong) id<MTLRenderPipelineState> withDepth;
@property(nonatomic,strong) id<MTLRenderPipelineState> withoutDepth;
@property(nonatomic,strong) id<MTLDepthStencilState> depth;
@property(nonatomic,strong) id<MTLDepthStencilState> noDepth;
@property(nonatomic) bool hasFixedDepthFormat;
@property(nonatomic) bool hasStencil;
@property(nonatomic) uint32_t stencilFrontRef;
@property(nonatomic) uint32_t stencilBackRef;
@property(nonatomic) bool readsExternalDepth;
@property(nonatomic) int slotGlobals;
@property(nonatomic) int slotProjection;
@property(nonatomic) int slotTerrainUniform;
@property(nonatomic) int slotFog;
@property(nonatomic) int slotSampler0;
@property(nonatomic) int slotSampler2;
@property(nonatomic) int slotSkySampler;
@property(nonatomic) int slotCloudsSampler;
@property(nonatomic) int slotCloudsDepthSampler;
@property(nonatomic) int sampSampler0;
@property(nonatomic) int sampSampler2;
@property(nonatomic) int terrainFogMode;
@property(nonatomic) MTLCullMode cull;
@property(nonatomic) MTLTriangleFillMode fill;
@property(nonatomic) MTLPrimitiveType primitive;
@property(nonatomic) bool triangleFan;
@property(nonatomic) bool gpuIndexedIcb;
@property(nonatomic,strong) AnnealTextureArguments* vertexArguments;
@property(nonatomic,strong) AnnealTextureArguments* fragmentArguments;
@property(nonatomic) float bias;
@property(nonatomic) float slope;
@end
@implementation AnnealPipeline
@end

static id object(jlong h){return (__bridge id)(void*)h;}
static jlong retainObject(id value){if(!value)throw std::runtime_error("Metal returned a nil resource");return (jlong)(__bridge_retained void*)value;}
static void fail(NSString *s){throw std::runtime_error(s.UTF8String ?: "Metal operation failed");}
static double dbl(jlong v){double d;memcpy(&d,&v,8);return d;}
static id<MTLSamplerState> annealCreateSampler(jlong addressU,jlong addressV,jlong minFilter,jlong magFilter,jlong anisotropy,double maxLod){
    auto descriptor=[MTLSamplerDescriptor new];
    // GPU ICBs bind these samplers through argument tables.
    descriptor.supportArgumentBuffers=YES;
    descriptor.sAddressMode=addressU==0?MTLSamplerAddressModeRepeat:MTLSamplerAddressModeClampToEdge;
    descriptor.tAddressMode=addressV==0?MTLSamplerAddressModeRepeat:MTLSamplerAddressModeClampToEdge;
    descriptor.rAddressMode=MTLSamplerAddressModeClampToEdge;
    descriptor.minFilter=minFilter==0?MTLSamplerMinMagFilterNearest:MTLSamplerMinMagFilterLinear;
    descriptor.magFilter=magFilter==0?MTLSamplerMinMagFilterNearest:MTLSamplerMinMagFilterLinear;
    descriptor.mipFilter=minFilter==0?MTLSamplerMipFilterNearest:MTLSamplerMipFilterLinear;
    descriptor.maxAnisotropy=anisotropy;descriptor.lodMaxClamp=maxLod;
    return [device newSamplerStateWithDescriptor:descriptor];
}
// Command-buffer serials. All serials <= the watermark have completed.
static uint64_t commandSerialCounter=0,commandSerial=0,lastCommittedSerial=0;
static std::mutex completedSerialMutex;
static std::set<uint64_t> completedSerialsAhead;
static uint64_t completedSerialWatermark=0;
static void annealMarkCompleted(uint64_t serial){
    std::lock_guard<std::mutex> lock(completedSerialMutex);
    if(serial<=completedSerialWatermark)return;
    completedSerialsAhead.insert(serial);
    while(!completedSerialsAhead.empty()&&*completedSerialsAhead.begin()==completedSerialWatermark+1){
        completedSerialWatermark++;
        completedSerialsAhead.erase(completedSerialsAhead.begin());
    }
}
static uint64_t annealCompletedSerial(){
    std::lock_guard<std::mutex> lock(completedSerialMutex);
    return completedSerialWatermark;
}

// Buffer renaming. Vanilla rewrites small uniform buffers (globals, projection)
// every frame. A GPU blit into the same buffer must wait for every earlier
// reader, which serializes frame N+1's vertex work behind frame N's fragment
// work. Instead, the writer gets a fresh backing holding the old contents plus
// the new bytes; commands already encoded keep reading the old backing.
// Command buffers retain resources they reference, so dropping a backing is
// always memory-safe; a backing is only reused after its last possible reader
// (identified by command-buffer serial) has completed.
struct AnnealRetiredBacking {uint64_t serial;__strong id<MTLBuffer> buffer;};
static std::deque<AnnealRetiredBacking> retiredBackings;
static NSMutableDictionary<NSString*,NSMutableArray<id<MTLBuffer>>*>* freeBackings;
static NSUInteger freeBackingBytes=0;
static uint64_t renamedWrites=0,renamedAllocations=0,renamedReuses=0,renamedDropped=0;
static NSString* annealBackingKey(NSUInteger length,MTLResourceOptions options){
    return [NSString stringWithFormat:@"%lu/%lu",(unsigned long)length,(unsigned long)options];
}
static void annealRecycleBackings(){
    uint64_t completed=annealCompletedSerial();
    constexpr NSUInteger perKey=8;
    constexpr NSUInteger totalBytes=8u<<20;
    while(!retiredBackings.empty()&&retiredBackings.front().serial<=completed){
        id<MTLBuffer> buffer=retiredBackings.front().buffer;
        retiredBackings.pop_front();
        if(!freeBackings)freeBackings=[NSMutableDictionary new];
        NSString* key=annealBackingKey(buffer.length,buffer.resourceOptions);
        NSMutableArray<id<MTLBuffer>>* list=freeBackings[key];
        if(!list){list=[NSMutableArray new];freeBackings[key]=list;}
        if(list.count<perKey&&freeBackingBytes+buffer.length<=totalBytes){
            [list addObject:buffer];
            freeBackingBytes+=buffer.length;
        }else renamedDropped++;
    }
}
static id<MTLBuffer> annealTakeBacking(NSUInteger length,MTLResourceOptions options){
    annealRecycleBackings();
    NSMutableArray<id<MTLBuffer>>* list=freeBackings[annealBackingKey(length,options)];
    if(list.count){
        id<MTLBuffer> buffer=list.lastObject;
        [list removeLastObject];
        freeBackingBytes-=buffer.length;
        renamedReuses++;
        return buffer;
    }
    id<MTLBuffer> buffer=[device newBufferWithLength:length options:options];
    if(!buffer)throw std::runtime_error("Renamed buffer allocation failed");
    renamedAllocations++;
    bufferAllocations++;
    return buffer;
}
static void annealRetireBacking(id<MTLBuffer> buffer){
    // Only the open command buffer or earlier committed ones can reference it.
    uint64_t serial=command?commandSerial:lastCommittedSerial;
    retiredBackings.push_back({serial,buffer});
    constexpr size_t maxRetired=4096;
    while(retiredBackings.size()>maxRetired){
        retiredBackings.pop_front();
        renamedDropped++;
    }
}
static void annealClearBackings(){
    retiredBackings.clear();
    freeBackings=nil;
    freeBackingBytes=0;
}

static void ensureCommand(){if(!command){
    command=[queue commandBuffer];command.label=@"Anneal submission";
#if ANNEAL_DEVELOPMENT
    commandFrame=currentFrame;commandDraws=0;
#endif
    commandFence=annealCreateCompletionFence(command);
    commandSerial=++commandSerialCounter;
#if ANNEAL_DEVELOPMENT
    AnnealFramePacket::start(command,terrainLiveFrame,commandSerial);
    AnnealGpuStages::start(command,terrainLiveFrame,commandSerial);
#endif
    uint64_t serial=commandSerial;
    [command addCompletedHandler:^(id<MTLCommandBuffer> done){
        (void)done;
#if ANNEAL_DEVELOPMENT
        if(AnnealFramePacket::holds(serial))return;
#endif
        annealMarkCompleted(serial);
    }];
}}
static void bindTextureArguments(AnnealTextureArguments* table,bool fragment){
    if(!table)return;
    bool changed=table->snapshot==nil;
    for(int slot=0;slot<32;slot++){
        if(table->textureMask&(1u<<slot)){
            if(!textureBindings[slot])throw std::runtime_error("Indirect shader texture is unbound");
            changed|=table->textures[slot]!=textureBindings[slot];
        }
        if(slot<16&&(table->samplerMask&(1u<<slot))){
            if(!samplerBindings[slot])throw std::runtime_error("Indirect shader sampler is unbound");
            changed|=table->samplers[slot]!=samplerBindings[slot];
        }
    }
    if(changed){
        AnnealArgumentSnapshot* next=[AnnealArgumentSnapshot new];
        next.buffer=[device newBufferWithLength:table->encoder.encodedLength options:MTLResourceStorageModeShared];
        if(!next.buffer)throw std::runtime_error("Texture argument buffer allocation failed");
        next.buffer.label=@"Anneal immutable texture arguments";
        [table->encoder setArgumentBuffer:next.buffer offset:0];
        NSMutableArray* retained=[NSMutableArray new];
        for(int slot=0;slot<32;slot++){
            if(table->textureMask&(1u<<slot)){
                table->textures[slot]=textureBindings[slot];
                [table->encoder setTexture:textureBindings[slot] atIndex:2*slot];
                [retained addObject:textureBindings[slot]];
            }
            if(slot<16&&(table->samplerMask&(1u<<slot))){
                table->samplers[slot]=samplerBindings[slot];
                [table->encoder setSamplerState:samplerBindings[slot] atIndex:2*slot+1];
                [retained addObject:samplerBindings[slot]];
            }
        }
        next.resources=retained;table->snapshot=next;argumentTableAllocations++;
    }
    AnnealArgumentSnapshot* snapshot=table->snapshot;
    if(fragment)[render setFragmentBuffer:snapshot.buffer offset:0 atIndex:29];
    else [render setVertexBuffer:snapshot.buffer offset:0 atIndex:29];
    for(int slot=0;slot<32;slot++)if(table->textureMask&(1u<<slot))
        [render useResource:table->textures[slot] usage:MTLResourceUsageRead stages:fragment?MTLRenderStageFragment:MTLRenderStageVertex];
    // Argument buffers contain handles, not ownership. Retain this immutable
    // snapshot (including samplers) until this command buffer's completion.
    if(!commandRetainedObjects)commandRetainedObjects=[NSMutableArray new];
    [commandRetainedObjects addObject:snapshot];
}

static void clearPassState(){indexBuffer=nil;currentPipeline=nil;for(int i=0;i<32;i++)textureBindings[i]=nil;for(int i=0;i<16;i++)samplerBindings[i]=nil;livePass=nil;livePushConstants=nil;passDepth=false;passStencil=false;passNoPark=false;for(int i=0;i<32;i++){liveBindings[i]=nil;liveOffsets[i]=0;}}
static void endPass(){AnnealPassFusion::flush();if(render){[render endEncoding];render=nil;}AnnealPassFusion::resumed=false;clearPassState();}
static void logicalEndPass(){
    if(!AnnealPassFusion::mode()||passNoPark){endPass();return;}
    if(render){AnnealPassFusion::park(render,livePass);render=nil;}
    clearPassState();
}
// Restore bindings after an internal pass boundary. The logical pass stays open.
static void resumeGamePass(const char* label){
    MTLRenderPassDescriptor* rp=[livePass copy];
    for(int i=0;i<8;i++)if(rp.colorAttachments[i].texture)rp.colorAttachments[i].loadAction=MTLLoadActionLoad;
    if(rp.depthAttachment.texture)rp.depthAttachment.loadAction=MTLLoadActionLoad;
    if(rp.stencilAttachment.texture)rp.stencilAttachment.loadAction=MTLLoadActionLoad;
    // A logical depth-free pass may have inherited depth solely for fusion.
    // Detach it before a texture read requires a genuine new pass.
    if(!passDepth)rp.depthAttachment.texture=nil;
    livePass=rp;passDepthFormat=rp.depthAttachment.texture?rp.depthAttachment.texture.pixelFormat:MTLPixelFormatInvalid;
    passStencilFormat=rp.stencilAttachment.texture?rp.stencilAttachment.texture.pixelFormat:MTLPixelFormatInvalid;
    render=AnnealGpuStages::render(command,rp,label);
    if(!render)throw std::runtime_error("Pass fusion hazard restart failed");
    [render setViewport:AnnealPassFusion::viewport(liveViewport)];
    [render setScissorRect:liveScissor];[render setFrontFacingWinding:MTLWindingClockwise];
    if(currentPipeline){auto p=currentPipeline;
        id<MTLRenderPipelineState> rps=p.hasFixedDepthFormat?p.withDepth:(livePass.depthAttachment.texture?p.withDepth:p.withoutDepth);
        [render setRenderPipelineState:rps];
        [render setDepthStencilState:(passDepth||passStencil)?p.depth:p.noDepth];
        if(p.hasStencil)[render setStencilFrontReferenceValue:p.stencilFrontRef backReferenceValue:p.stencilBackRef];
        [render setCullMode:p.cull];
        [render setTriangleFillMode:p.fill];[render setDepthBias:p.bias slopeScale:p.slope clamp:0];}
    for(int i=0;i<32;i++)if(liveBindings[i]){
        [render setVertexBuffer:liveBindings[i] offset:liveOffsets[i] atIndex:i];
        if(i<16)[render setFragmentBuffer:liveBindings[i] offset:liveOffsets[i] atIndex:i];
    }
    for(int i=0;i<32;i++)if(textureBindings[i]){
        [render setVertexTexture:textureBindings[i] atIndex:i];[render setFragmentTexture:textureBindings[i] atIndex:i];
    }
    for(int i=0;i<16;i++)if(samplerBindings[i]){
        [render setVertexSamplerState:samplerBindings[i] atIndex:i];[render setFragmentSamplerState:samplerBindings[i] atIndex:i];
    }
    if(livePushConstants.length){[render setVertexBytes:livePushConstants.bytes length:livePushConstants.length atIndex:30];
        [render setFragmentBytes:livePushConstants.bytes length:livePushConstants.length atIndex:30];}
    AnnealPassFusion::resumed=false;
}
static void restoreLogicalDepth(){
    if(!AnnealPassFusion::bandDepth)return;
    [render endEncoding];render=nil;
    AnnealPassFusion::materializeBands(device,command);
    resumeGamePass("game-after-depth-restore");
}
static id<MTLTexture> splitFusedAttachmentRead(id<MTLTexture> texture){
    if(!AnnealPassFusion::attachmentRead(texture,livePass))return texture;
    [render endEncoding];render=nil;
    AnnealPassFusion::materializeBands(device,command);
    auto copy=AnnealPassFusion::snapshot(device,command,texture);
    resumeGamePass("game-attachment-read");
    ++AnnealPassFusion::hazards;
    return copy;
}
// Encoding into a nil encoder is a silent no-op in Objective-C. Fail loudly instead.
static void requireRender(){if(!render)throw std::runtime_error("Draw or binding outside an active render pass");}
static void checkGpuError(){if(gpuFailed){std::lock_guard<std::mutex> lock(failureMutex);throw std::runtime_error(gpuFailure);}}

static void submit(bool wait=true){
    // Ending an open pass here would silently drop the caller's later draws.
    if(render)throw std::runtime_error("Submission requested inside an active render pass");
    checkGpuError();endPass();
    if(!command){if(wait&&lastSubmitted){[lastSubmitted waitUntilCompleted];completedGpuIndexedErrors=gpuIndexedCommands.completedErrors();if(completedGpuIndexedErrors)throw std::runtime_error("GPU indexed terrain contains an invalid index range");}checkGpuError();return;}
#if ANNEAL_DEVELOPMENT
    if(recordingMetrics){
        jlong frame=commandFrame,number=++submissionNumber,commit=cpuNanos(),draws=commandDraws;uint64_t generation=metricGeneration;
        [command addCompletedHandler:^(id<MTLCommandBuffer> done){
            jlong start=(jlong)(done.GPUStartTime*1e9),end=(jlong)(done.GPUEndTime*1e9);
            std::lock_guard<std::mutex> guard(metricsMutex);
            if(generation!=metricGeneration)return;
            if(metricValues.size()<6*524288)metricValues.insert(metricValues.end(),{frame,number,commit,start,end,draws});
        }];
    }
#endif
    NSArray* retained=commandRetainedObjects;commandRetainedObjects=nil;
    [command addCompletedHandler:^(id<MTLCommandBuffer> done){(void)retained.count;if(done.error){std::lock_guard<std::mutex> lock(failureMutex);gpuFailure=done.error.description.UTF8String;gpuFailed=true;}}];

#if ANNEAL_DEVELOPMENT
    if(recordingMetrics&&recordPresentations&&presentQueued&&currentPresentationIndex!=SIZE_MAX){
        size_t index=currentPresentationIndex;uint64_t generation=currentPresentationGeneration;
        {
            std::lock_guard<std::mutex> guard(metricsMutex);
            if(generation==presentationGeneration&&index>=presentationBase&&index-presentationBase+10<presentationValues.size())
                presentationValues[index-presentationBase+9]=(jlong)(CACurrentMediaTime()*1e9);
        }
        [command addScheduledHandler:^(id<MTLCommandBuffer> scheduled){
            (void)scheduled;jlong now=(jlong)(CACurrentMediaTime()*1e9);
            std::lock_guard<std::mutex> guard(metricsMutex);
            if(generation==presentationGeneration&&index>=presentationBase&&index-presentationBase+10<presentationValues.size())
                presentationValues[index-presentationBase+10]=now;
        }];
        [command addCompletedHandler:^(id<MTLCommandBuffer> done){
            // GPUStartTime/GPUEndTime are in the CACurrentMediaTime domain, like presentedTime.
            jlong gpuStart=(jlong)(done.GPUStartTime*1e9),gpuEnd=(jlong)(done.GPUEndTime*1e9);
            std::lock_guard<std::mutex> guard(metricsMutex);
            if(generation==presentationGeneration&&index>=presentationBase&&index-presentationBase+13<presentationValues.size()){
                presentationValues[index-presentationBase+11]=gpuStart;presentationValues[index-presentationBase+12]=gpuEnd;
            }
        }];
    }
#endif
    lastCommittedSerial=commandSerial;
#if ANNEAL_DEVELOPMENT
    auto packet=AnnealFramePacket::take(command);
#endif
    annealFinalizeCompletionFence(commandFence);lastSubmitted=command;lastSubmittedFence=commandFence;[command commit];command=nil;commandFence=nil;
#if ANNEAL_DEVELOPMENT
    if(packet){AnnealFramePacket::run(queue,lastSubmitted,packet);AnnealFramePacket::release();annealMarkCompleted(packet->serial);}
#endif
    if(wait){[lastSubmitted waitUntilCompleted];completedGpuIndexedErrors=gpuIndexedCommands.completedErrors();if(completedGpuIndexedErrors)throw std::runtime_error("GPU indexed terrain contains an invalid index range");}checkGpuError();
}
static id<MTLBlitCommandEncoder> blit(const char* label="game-copy"){AnnealPassFusion::flush();if(render)throw std::runtime_error("Blit requested inside an active render pass");ensureCommand();return AnnealGpuStages::blit(command,label);}
static id<MTLBlitCommandEncoder> blitBytes(const char* type,uint64_t bytes){
    if(!AnnealGpuStages::path())return blit();
    char label[128];snprintf(label,sizeof(label),"%s %llu bytes",type,(unsigned long long)bytes);
    return blit(label);
}
static void acquireDrawable(){
    checkGpuError();jlong start=metricStart();
    currentPresentationIndex=SIZE_MAX;
    drawable=[layer nextDrawable];
    metricSpan(start,2);
    drawablePending=false;
    if(surfaceView&&surfaceView.window)gameWindowNumber.store((int64_t)surfaceView.window.windowNumber,std::memory_order_relaxed);
    if(!drawable)throw std::runtime_error("CAMetalLayer did not provide a drawable");
    if(uncappedPreview){
        auto ticket=previewQueue.issue(CACurrentMediaTime());
        if(!ticket)throw std::runtime_error("Uncapped preview has no current-epoch ticket");
        [drawable addPresentedHandler:^(id<MTLDrawable> shown){(void)shown;previewQueue.complete(ticket);}];
    }
    if(recordPresentations){
        size_t index;uint64_t generation;
        {std::lock_guard<std::mutex> guard(metricsMutex);index=presentationBase+presentationValues.size();generation=presentationGeneration;
            if(presentationValues.size()>=presentationLimit())return;
            currentPresentationIndex=index;currentPresentationGeneration=generation;
            // 14 values: 6/7/8/13 reserved; 9 commit, 10 scheduled, 11/12 presentation GPU start/end.
            presentationValues.insert(presentationValues.end(),{currentFrame,currentFrameHost,(jlong)(CACurrentMediaTime()*1e9),0,(jlong)drawable.drawableID,0,0,0,0,0,0,0,0,0});}
        [drawable addPresentedHandler:^(id<MTLDrawable> shown){
            presentedSample(index,generation,(jlong)(shown.presentedTime*1e9));
        }];
    }
}

// The 3-channel formats exist only in the macOS 27 SDK; a build with an older SDK (CI runners) maps them to Invalid,
// which pixel() refuses like it does before macOS 27 at run time.
#if defined(__MAC_27_0) && __MAC_OS_X_VERSION_MAX_ALLOWED >= __MAC_27_0
#define ANNEAL_RGB(f) f
#else
#define ANNEAL_RGB(f) MTLPixelFormatInvalid
#endif
// Exact Minecraft 26.3 GpuFormat order. The 3-channel (RGB) formats are new in macOS 27: their enum values are only
// compared or stored here, and pixel() refuses them before macOS 27, so no older system ever receives one.
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wunguarded-availability-new"
static bool rgbFormatIndex(int f){return f==4||f==5||f==12||f==13||f==20||f==21||f==28||f==29||f==36||f==37||f==42||f==46;}
static MTLPixelFormat pixel(int f){
    static const MTLPixelFormat formats[]={
        MTLPixelFormatR8Unorm,MTLPixelFormatR8Snorm,MTLPixelFormatRG8Unorm,MTLPixelFormatRG8Snorm,ANNEAL_RGB(MTLPixelFormatRGB8Unorm),ANNEAL_RGB(MTLPixelFormatRGB8Snorm),MTLPixelFormatRGBA8Unorm,MTLPixelFormatRGBA8Snorm,
        MTLPixelFormatR16Unorm,MTLPixelFormatR16Snorm,MTLPixelFormatRG16Unorm,MTLPixelFormatRG16Snorm,ANNEAL_RGB(MTLPixelFormatRGB16Unorm),ANNEAL_RGB(MTLPixelFormatRGB16Snorm),MTLPixelFormatRGBA16Unorm,MTLPixelFormatRGBA16Snorm,
        MTLPixelFormatR8Uint,MTLPixelFormatR8Sint,MTLPixelFormatRG8Uint,MTLPixelFormatRG8Sint,ANNEAL_RGB(MTLPixelFormatRGB8Uint),ANNEAL_RGB(MTLPixelFormatRGB8Sint),MTLPixelFormatRGBA8Uint,MTLPixelFormatRGBA8Sint,
        MTLPixelFormatR16Uint,MTLPixelFormatR16Sint,MTLPixelFormatRG16Uint,MTLPixelFormatRG16Sint,ANNEAL_RGB(MTLPixelFormatRGB16Uint),ANNEAL_RGB(MTLPixelFormatRGB16Sint),MTLPixelFormatRGBA16Uint,MTLPixelFormatRGBA16Sint,
        MTLPixelFormatR32Uint,MTLPixelFormatR32Sint,MTLPixelFormatRG32Uint,MTLPixelFormatRG32Sint,ANNEAL_RGB(MTLPixelFormatRGB32Uint),ANNEAL_RGB(MTLPixelFormatRGB32Sint),MTLPixelFormatRGBA32Uint,MTLPixelFormatRGBA32Sint,
        MTLPixelFormatR16Float,MTLPixelFormatRG16Float,ANNEAL_RGB(MTLPixelFormatRGB16Float),MTLPixelFormatRGBA16Float,MTLPixelFormatR32Float,MTLPixelFormatRG32Float,ANNEAL_RGB(MTLPixelFormatRGB32Float),MTLPixelFormatRGBA32Float,
        MTLPixelFormatRGB10A2Unorm,MTLPixelFormatRGB10A2Uint,MTLPixelFormatRG11B10Float,MTLPixelFormatDepth32Float,MTLPixelFormatDepth32Float_Stencil8,MTLPixelFormatDepth24Unorm_Stencil8,MTLPixelFormatDepth16Unorm,MTLPixelFormatStencil8
    };
    if(f<0||f>=56)throw std::runtime_error("Unknown texture format");
    if(rgbFormatIndex(f)){
        if(@available(macOS 27.0,*)){}
        else throw std::runtime_error("3-channel texture formats need macOS 27");
        if(formats[f]==MTLPixelFormatInvalid)throw std::runtime_error("3-channel texture formats need a build with the macOS 27 SDK");
    }
    if(f==53&&device&&!device.isDepth24Stencil8PixelFormatSupported)return MTLPixelFormatDepth32Float_Stencil8;
    return formats[f];
}
static MTLVertexFormat vertexFormat(int f){
    static const NSUInteger values[]={47,48,7,10,8,11,9,12,51,52,19,22,20,23,21,24,45,46,1,4,2,5,3,6,49,50,13,16,14,17,15,18,36,32,37,33,38,34,39,35,53,25,26,27,28,29,30,31,41,0,54};
    if(f<0||f>=51||values[f]==0)throw std::runtime_error("Unsupported vertex format");return (MTLVertexFormat)values[f];
}
static int bytesPerPixel(MTLPixelFormat p){
    if(p==MTLPixelFormatR8Unorm||p==MTLPixelFormatR8Uint||p==MTLPixelFormatR8Sint||p==MTLPixelFormatR8Snorm||p==MTLPixelFormatStencil8)return 1;
    if(p==MTLPixelFormatRG8Unorm||p==MTLPixelFormatRG8Uint||p==MTLPixelFormatRG8Sint||p==MTLPixelFormatRG8Snorm||p==MTLPixelFormatR16Float||p==MTLPixelFormatR16Uint||p==MTLPixelFormatR16Sint||p==MTLPixelFormatR16Unorm||p==MTLPixelFormatR16Snorm||p==MTLPixelFormatDepth16Unorm)return 2;
    if(p==MTLPixelFormatDepth32Float_Stencil8)return 8;
    if(p==MTLPixelFormatRGBA32Float||p==MTLPixelFormatRGBA32Uint||p==MTLPixelFormatRGBA32Sint)return 16;
    if(p==MTLPixelFormatRGBA16Float||p==MTLPixelFormatRGBA16Uint||p==MTLPixelFormatRGBA16Sint||p==MTLPixelFormatRGBA16Unorm||p==MTLPixelFormatRGBA16Snorm||p==MTLPixelFormatRG32Float||p==MTLPixelFormatRG32Uint||p==MTLPixelFormatRG32Sint)return 8;
    if(p==ANNEAL_RGB(MTLPixelFormatRGB8Unorm)||p==ANNEAL_RGB(MTLPixelFormatRGB8Snorm)||p==ANNEAL_RGB(MTLPixelFormatRGB8Uint)||p==ANNEAL_RGB(MTLPixelFormatRGB8Sint))return 3;
    if(p==ANNEAL_RGB(MTLPixelFormatRGB16Float)||p==ANNEAL_RGB(MTLPixelFormatRGB16Uint)||p==ANNEAL_RGB(MTLPixelFormatRGB16Sint)||p==ANNEAL_RGB(MTLPixelFormatRGB16Unorm)||p==ANNEAL_RGB(MTLPixelFormatRGB16Snorm))return 6;
    if(p==ANNEAL_RGB(MTLPixelFormatRGB32Float)||p==ANNEAL_RGB(MTLPixelFormatRGB32Uint)||p==ANNEAL_RGB(MTLPixelFormatRGB32Sint))return 12;
    return 4;
}
#pragma clang diagnostic pop
static MTLBlendFactor factor(int f){
    static const MTLBlendFactor a[]={MTLBlendFactorBlendAlpha,MTLBlendFactorBlendColor,MTLBlendFactorDestinationAlpha,MTLBlendFactorDestinationColor,MTLBlendFactorOne,MTLBlendFactorOneMinusBlendAlpha,MTLBlendFactorOneMinusBlendColor,MTLBlendFactorOneMinusDestinationAlpha,MTLBlendFactorOneMinusDestinationColor,MTLBlendFactorOneMinusSourceAlpha,MTLBlendFactorOneMinusSourceColor,MTLBlendFactorSourceAlpha,MTLBlendFactorSourceAlphaSaturated,MTLBlendFactorSourceColor,MTLBlendFactorZero};return a[f];
}
static MTLCompareFunction compare(int f){static const MTLCompareFunction a[]={MTLCompareFunctionAlways,MTLCompareFunctionLess,MTLCompareFunctionLessEqual,MTLCompareFunctionEqual,MTLCompareFunctionNotEqual,MTLCompareFunctionGreaterEqual,MTLCompareFunctionGreater,MTLCompareFunctionNever};return a[f];}
static MTLPrimitiveType topology(int f){switch(f){case 1:return MTLPrimitiveTypeLine;case 2:return MTLPrimitiveTypeLineStrip;case 3:return MTLPrimitiveTypePoint;case 5:return MTLPrimitiveTypeTriangleStrip;default:return MTLPrimitiveTypeTriangle;}}
static id<MTLBuffer> fanBuffer(NSUInteger vertices){
    if(!fanIndices)fanIndices=[NSMutableDictionary new];id<MTLBuffer> result=fanIndices[@(vertices)];
    if(!result){result=[device newBufferWithLength:(vertices-2)*3*4 options:MTLResourceStorageModeShared];uint32_t *p=(uint32_t*)result.contents;for(NSUInteger i=0;i<vertices-2;i++){p[3*i]=0;p[3*i+1]=(uint32_t)i+1;p[3*i+2]=(uint32_t)i+2;}fanIndices[@(vertices)]=result;}return result;
}

static MTLStencilDescriptor *makeStencilFace(NSDictionary *d){
    if(!d)return nil;
    MTLStencilDescriptor *s=[MTLStencilDescriptor new];
    s.stencilFailureOperation=(MTLStencilOperation)[d[@"fail"] intValue];
    s.depthStencilPassOperation=(MTLStencilOperation)[d[@"pass"] intValue];
    s.depthFailureOperation=(MTLStencilOperation)[d[@"depthFail"] intValue];
    s.stencilCompareFunction=compare([d[@"compare"] intValue]);
    s.readMask=[d[@"compareMask"] unsignedIntValue]&0xFFu;
    s.writeMask=[d[@"writeMask"] unsignedIntValue]&0xFFu;
    return s;
}
static int slotFromMap(NSDictionary *map,NSString *key){
    NSNumber *v=map?map[key]:nil;
    return v?v.intValue:-1;
}

static AnnealPipeline *createPipeline(NSDictionary *info){
    MTLRenderPipelineDescriptor *desc=[MTLRenderPipelineDescriptor new];desc.label=info[@"name"];
    bool useGpuIndexedIcb=gpuIndexedIcb&&[desc.label containsString:@"terrain"]&&([desc.label hasSuffix:@"_multi_draw"]||[desc.label hasSuffix:@"_multidraw"]);
    desc.supportIndirectCommandBuffers=useGpuIndexedIcb;
    AnnealPipeline *p=[AnnealPipeline new];p.name=info[@"name"];p.gpuIndexedIcb=useGpuIndexedIcb;
    NSDictionary *uSlots=info[@"uniform_slots"];
    NSDictionary *sSlots=info[@"sampler_slots"];
    p.slotGlobals=slotFromMap(uSlots,@"Globals");
    p.slotProjection=slotFromMap(uSlots,@"Projection");
    p.slotTerrainUniform=slotFromMap(uSlots,@"TerrainUniform");
    p.slotFog=slotFromMap(uSlots,@"Fog");
    p.slotSampler0=slotFromMap(uSlots,@"Sampler0");
    p.slotSampler2=slotFromMap(uSlots,@"Sampler2");
    p.slotSkySampler=slotFromMap(uSlots,@"SkySampler");
    p.slotCloudsSampler=slotFromMap(uSlots,@"CloudsSampler");
    p.slotCloudsDepthSampler=slotFromMap(uSlots,@"CloudsDepthSampler");
    p.sampSampler0=slotFromMap(sSlots,@"Sampler0");
    p.sampSampler2=slotFromMap(sSlots,@"Sampler2");
    p.readsExternalDepth=(p.slotCloudsDepthSampler>=0)||(slotFromMap(uSlots,@"WaterMaskSampler")>=0);
    p.terrainFogMode=(p.slotCloudsSampler>=0&&p.slotCloudsDepthSampler>=0&&p.slotSkySampler>=0)?2:(p.slotSkySampler>=0?1:0);
    for(NSDictionary *shader in info[@"shaders"]){
        NSError *error=nil;
        NSString *source=shader[@"source"];
        if([shader[@"stage"] intValue]!=0)source=annealRewriteRgss(source);
        const char* fast=annealBundleValue("ANNEAL_GAME_FAST_FRAGMENT");
        bool fastFragment=[shader[@"stage"] intValue]!=0&&fast&&
            (!strcmp(fast,"all")||(!strcmp(fast,"translucent")&&([p.name containsString:@"translucent_terrain"]||[p.name containsString:@"terrain_translucent"])));
        id<MTLLibrary> lib=annealReferenceLibrary(device,source,&error,fastFragment);
        if(!lib)fail([NSString stringWithFormat:@"MSL compilation %@: %@",info[@"name"],error]);
        id<MTLFunction> fn=[lib newFunctionWithName:shader[@"entry"]];if(!fn)fail(@"MSL entry point missing");
        if([shader[@"stage"] intValue]==0){desc.vertexFunction=fn;p.vertexArguments=makeTextureArguments(fn,shader);}
        else{desc.fragmentFunction=fn;p.fragmentArguments=makeTextureArguments(fn,shader);}
    }
    MTLVertexDescriptor *vd=[MTLVertexDescriptor vertexDescriptor];
    for(NSDictionary *b in info[@"buffers"]){NSUInteger i=[b[@"slot"] unsignedIntegerValue];vd.layouts[i].stride=[b[@"stride"] unsignedIntegerValue];NSUInteger step=[b[@"step"] unsignedIntegerValue];vd.layouts[i].stepFunction=step?MTLVertexStepFunctionPerInstance:MTLVertexStepFunctionPerVertex;vd.layouts[i].stepRate=step?step:1;}
    for(NSDictionary *a in info[@"attributes"]){NSUInteger i=[a[@"location"] unsignedIntegerValue];vd.attributes[i].bufferIndex=[a[@"slot"] unsignedIntegerValue];vd.attributes[i].offset=[a[@"offset"] unsignedIntegerValue];vd.attributes[i].format=vertexFormat([a[@"format"] intValue]);}
    desc.vertexDescriptor=vd;
    NSUInteger i=0;for(id item in info[@"targets"]){if(item!=[NSNull null]){NSDictionary *c=item;auto ca=desc.colorAttachments[i];ca.pixelFormat=pixel([c[@"format"] intValue]);int mask=[c[@"mask"] intValue];ca.writeMask=(MTLColorWriteMask)(((mask&1)?8:0)|((mask&2)?4:0)|((mask&4)?2:0)|((mask&8)?1:0));NSArray *b=c[@"blend"];if(b){ca.blendingEnabled=YES;ca.sourceRGBBlendFactor=factor([b[0] intValue]);ca.destinationRGBBlendFactor=factor([b[1] intValue]);ca.rgbBlendOperation=(MTLBlendOperation)[b[2] intValue];ca.sourceAlphaBlendFactor=factor([b[3] intValue]);ca.destinationAlphaBlendFactor=factor([b[4] intValue]);ca.alphaBlendOperation=(MTLBlendOperation)[b[5] intValue];}}i++;}
    NSError *error=nil;
    int depthFmt=info[@"depthFormat"]?[info[@"depthFormat"] intValue]:-2;
    int stencilFmt=info[@"stencilFormat"]?[info[@"stencilFormat"] intValue]:-1;
    if(depthFmt>=0||stencilFmt>=0){
        desc.depthAttachmentPixelFormat=depthFmt>=0?pixel(depthFmt):MTLPixelFormatInvalid;
        desc.stencilAttachmentPixelFormat=stencilFmt>=0?pixel(stencilFmt):MTLPixelFormatInvalid;
        p.withDepth=[device newRenderPipelineStateWithDescriptor:desc error:&error];
        if(!p.withDepth)fail([NSString stringWithFormat:@"Metal pipeline %@: %@",desc.label,error]);
        p.withoutDepth=nil;
        p.hasFixedDepthFormat=true;
    }else if(depthFmt==-1){
        desc.depthAttachmentPixelFormat=MTLPixelFormatInvalid;
        desc.stencilAttachmentPixelFormat=MTLPixelFormatInvalid;
        p.withoutDepth=[device newRenderPipelineStateWithDescriptor:desc error:&error];
        if(!p.withoutDepth)fail([NSString stringWithFormat:@"Metal pipeline without depth %@: %@",desc.label,error]);
        if(AnnealPassFusion::mode()>=3){
            desc.depthAttachmentPixelFormat=MTLPixelFormatDepth32Float;
            p.withDepth=[device newRenderPipelineStateWithDescriptor:desc error:&error];
            if(!p.withDepth)fail([NSString stringWithFormat:@"Metal pipeline with retained depth %@: %@",desc.label,error]);
        }
        p.hasFixedDepthFormat=false;
    }else{
        desc.depthAttachmentPixelFormat=MTLPixelFormatDepth32Float;
        p.withDepth=[device newRenderPipelineStateWithDescriptor:desc error:&error];
        if(!p.withDepth)fail([NSString stringWithFormat:@"Metal pipeline %@: %@",desc.label,error]);
        // The occluder pipeline (OcclusionShader) has no colour target and no fragment stage; it only renders depth.
        if(!info[@"occluder_depth_abi"]){desc.depthAttachmentPixelFormat=MTLPixelFormatInvalid;p.withoutDepth=[device newRenderPipelineStateWithDescriptor:desc error:&error];if(!p.withoutDepth)fail([NSString stringWithFormat:@"Metal pipeline without depth %@: %@",desc.label,error]);}
        p.hasFixedDepthFormat=false;
    }
#if ANNEAL_DEVELOPMENT
    AnnealFramePacket::pipelinePair(p.withDepth,p.withoutDepth);
#endif
    MTLDepthStencilDescriptor *ds=[MTLDepthStencilDescriptor new];bool depth=[info[@"depth"] boolValue];ds.depthCompareFunction=depth?compare([info[@"compare"] intValue]):MTLCompareFunctionAlways;ds.depthWriteEnabled=depth&&[info[@"writeDepth"] boolValue];
    NSDictionary *stencil=info[@"stencil"];
    if(stencil){
        ds.frontFaceStencil=makeStencilFace(stencil[@"front"]);
        ds.backFaceStencil=makeStencilFace(stencil[@"back"]);
        p.hasStencil=true;
        p.stencilFrontRef=[stencil[@"front"][@"reference"] unsignedIntValue]&0xFFu;
        p.stencilBackRef=[stencil[@"back"][@"reference"] unsignedIntValue]&0xFFu;
    }
    p.depth=[device newDepthStencilStateWithDescriptor:ds];
    MTLDepthStencilDescriptor *nds=[MTLDepthStencilDescriptor new];
    nds.depthCompareFunction=MTLCompareFunctionAlways;nds.depthWriteEnabled=NO;p.noDepth=[device newDepthStencilStateWithDescriptor:nds];
    if(!p.depth||!p.noDepth)throw std::runtime_error("depth state creation failed");
    p.cull=[info[@"cull"] boolValue]?MTLCullModeBack:MTLCullModeNone;p.fill=[info[@"wireframe"] boolValue]?MTLTriangleFillModeLines:MTLTriangleFillModeFill;p.primitive=topology([info[@"topology"] intValue]);p.triangleFan=[info[@"topology"] intValue]==6;p.bias=[info[@"bias"] floatValue];p.slope=[info[@"slope"] floatValue];return p;
}


static bool isNativeTerrainCandidate(AnnealPipeline *p){
    if(!terrainLiveConfigured||!p)return false;
    if([p.name containsString:@"wireframe"]||[p.name containsString:@"oit_"])return false;
    return [p.name containsString:@"terrain_solid"]||[p.name containsString:@"solid_terrain"]
        ||[p.name containsString:@"terrain_cutout"]||[p.name containsString:@"cutout_terrain"];
}

// SOLID/CUTOUT are owned by the native scene; other layers use ordinary draws.
static bool terrainLiveDraw(){
    if(!isNativeTerrainCandidate(currentPipeline))return false;
    const bool solid=[currentPipeline.name containsString:@"terrain_solid"]||[currentPipeline.name containsString:@"solid_terrain"];
    if(terrainLiveDrawn)return true;
    if(!livePass||!passDepth||passColorFormat0==MTLPixelFormatInvalid||!solid){
        terrainLiveConfigured=false;
        if(AnnealPassFusion::bandPass&&currentPipeline.readsExternalDepth)restoreLogicalDepth();
        throw AnnealTerrainFailure("Terrain pass is not compatible with the native engine");
    }
    if(AnnealPassFusion::bandPass&&AnnealPassFusion::bandPhase!=0)restoreLogicalDepth();
    AnnealTerrainLiveInputs input{};
    input.version=3;input.command=command;input.color=livePass.colorAttachments[0].texture;
    input.depth=livePass.depthAttachment.texture;input.frame=terrainLiveFrame;input.scissor=liveScissor;
    auto bindBuf=[&](int dst,int slot){if(slot>=0&&slot<16){input.uniforms[dst]=liveBindings[slot];input.offsets[dst]=liveOffsets[slot];}};
    if(currentPipeline.slotGlobals>=0){
        bindBuf(0,currentPipeline.slotGlobals);
        bindBuf(1,currentPipeline.slotProjection);
        bindBuf(2,currentPipeline.slotTerrainUniform);
        bindBuf(3,currentPipeline.slotFog);
    }else{
        for(int i=0;i<4;i++){input.uniforms[i]=liveBindings[i];input.offsets[i]=liveOffsets[i];}
    }
    if(currentPipeline.slotSampler0>=0&&currentPipeline.slotSampler2>=0){
        input.textures[0]=textureBindings[currentPipeline.slotSampler2];
        input.samplers[0]=currentPipeline.sampSampler2>=0?samplerBindings[currentPipeline.sampSampler2]:nil;
        input.textures[1]=textureBindings[currentPipeline.slotSampler0];
        input.samplers[1]=currentPipeline.sampSampler0>=0?samplerBindings[currentPipeline.sampSampler0]:nil;
    }else{
        for(int i=0;i<2;i++){input.textures[i]=textureBindings[i+4];input.samplers[i]=samplerBindings[i+4];}
    }
    input.improvedFog=currentPipeline.terrainFogMode>=1;
    input.cloudsInFog=currentPipeline.terrainFogMode>=2;
    input.skyTexture=currentPipeline.slotSkySampler>=0?textureBindings[currentPipeline.slotSkySampler]:nil;
    input.cloudsTexture=currentPipeline.slotCloudsSampler>=0?textureBindings[currentPipeline.slotCloudsSampler]:nil;
    input.cloudsDepthTexture=currentPipeline.slotCloudsDepthSampler>=0?textureBindings[currentPipeline.slotCloudsDepthSampler]:nil;
    bool bindingsOk=input.uniforms[0]&&input.uniforms[1]&&input.uniforms[2]&&input.uniforms[3]
        &&input.textures[0]&&input.samplers[0]&&input.textures[1]&&input.samplers[1]
        &&(!input.improvedFog||input.skyTexture!=nil)
        &&(!input.cloudsInFog||(input.cloudsTexture!=nil&&input.cloudsDepthTexture!=nil));
    if(!bindingsOk){
        terrainLiveConfigured=false;
        if(AnnealPassFusion::bandPass&&currentPipeline.readsExternalDepth)restoreLogicalDepth();
        throw AnnealTerrainFailure("Terrain uniforms or fog textures are missing for native engine");
    }
    bool keptEncoder=false;
    std::string terrainFailure;
    try {
        input.encoder=render;keptEncoder=liveSceneRenderer.encode(device,liveSections,input);
        if(liveSceneRenderer.continuationEncoder){
            // The old encoder was ended by the hierarchy. Restore normal game
            // bindings below on its final survivor encoder instead of a new pass.
            render=liveSceneRenderer.continuationEncoder;
            AnnealPassFusion::resumed=false;
        }else if(!keptEncoder)render=nil;
    }catch(const std::exception& error){
        terrainFailure=error.what();
        liveSceneRenderer.abortEncoding();
        terrainLiveConfigured=false;
        render=nil;keptEncoder=false;
    }
    if(!keptEncoder){
    AnnealPassFusion::resumed=false;
    MTLRenderPassDescriptor* restored=[livePass copy];
    for(int i=0;i<8;i++)if(restored.colorAttachments[i].texture)restored.colorAttachments[i].loadAction=MTLLoadActionLoad;
    restored.depthAttachment.loadAction=MTLLoadActionLoad;
    if(restored.stencilAttachment.texture)restored.stencilAttachment.loadAction=MTLLoadActionLoad;
    render=AnnealGpuStages::render(command,restored,"game-after-native-terrain");
    if(!render)throw std::runtime_error("Private terrain pass restore failed");
    }
    [render setViewport:AnnealPassFusion::viewport(liveViewport)];
    [render setScissorRect:liveScissor];[render setFrontFacingWinding:MTLWindingClockwise];
    auto p=currentPipeline;[render setRenderPipelineState:p.withDepth];[render setDepthStencilState:p.depth];
    if(p.hasStencil)[render setStencilFrontReferenceValue:p.stencilFrontRef backReferenceValue:p.stencilBackRef];
    [render setCullMode:p.cull];[render setTriangleFillMode:p.fill];[render setDepthBias:p.bias slopeScale:p.slope clamp:0];
    for(int i=0;i<32;i++)if(liveBindings[i]){
        [render setVertexBuffer:liveBindings[i] offset:liveOffsets[i] atIndex:i];
        if(i<16)[render setFragmentBuffer:liveBindings[i] offset:liveOffsets[i] atIndex:i];
    }
    for(int i=0;i<32;i++)if(textureBindings[i]){
        [render setVertexTexture:textureBindings[i] atIndex:i];[render setFragmentTexture:textureBindings[i] atIndex:i];
    }
    for(int i=0;i<16;i++)if(samplerBindings[i]){
        [render setVertexSamplerState:samplerBindings[i] atIndex:i];[render setFragmentSamplerState:samplerBindings[i] atIndex:i];
    }
    if(livePushConstants.length){
        [render setVertexBytes:livePushConstants.bytes length:livePushConstants.length atIndex:30];
        [render setFragmentBytes:livePushConstants.bytes length:livePushConstants.length atIndex:30];
    }
    liveSceneRenderer.encoding=nil;
    if(!terrainFailure.empty()){
        if(AnnealPassFusion::bandPass&&currentPipeline.readsExternalDepth)restoreLogicalDepth();
        throw AnnealTerrainFailure(terrainFailure);
    }
    terrainLiveDrawn=true;return true;
}

static void prepareSurfaceBlit(){
    if(!surfaceBlitPipeline){
        NSString *msl=@"#include <metal_stdlib>\nusing namespace metal; struct Out {float4 p [[position]];float2 uv;}; vertex Out vs(uint i [[vertex_id]]){float2 uv=float2((i<<1)&2,i&2);return {float4(uv.x*2-1,1-uv.y*2,0,1),uv};} fragment float4 fs(Out in [[stage_in]],texture2d<float> tex [[texture(0)]]){constexpr sampler s(filter::nearest,address::clamp_to_edge);return tex.sample(s,float2(in.uv.x,1-in.uv.y));}";
        NSError *err=nil;id<MTLLibrary> lib=annealReferenceLibrary(device,msl,&err);if(!lib)fail(err.description);
        MTLRenderPipelineDescriptor *pd=[MTLRenderPipelineDescriptor new];pd.vertexFunction=[lib newFunctionWithName:@"vs"];pd.fragmentFunction=[lib newFunctionWithName:@"fs"];pd.colorAttachments[0].pixelFormat=MTLPixelFormatBGRA8Unorm;surfaceBlitPipeline=[device newRenderPipelineStateWithDescriptor:pd error:&err];if(!surfaceBlitPipeline)fail(err.description);
    }
}
static void surfaceBlit(id<MTLTexture> source){
    endPass();ensureCommand();
    id<MTLTexture> target=drawable.texture;
    if(!target)throw std::runtime_error("No acquired Metal output target");
    if(!surfaceBlitPipeline)throw std::runtime_error("Required surface blit pipeline was not prewarmed");
    MTLRenderPassDescriptor *rp=[MTLRenderPassDescriptor renderPassDescriptor];rp.colorAttachments[0].texture=target;rp.colorAttachments[0].loadAction=MTLLoadActionDontCare;rp.colorAttachments[0].storeAction=MTLStoreActionStore;
    id<MTLRenderCommandEncoder> enc=AnnealGpuStages::render(command,rp,"game-render-pass");[enc setRenderPipelineState:surfaceBlitPipeline];[enc setFragmentTexture:source atIndex:0];[enc drawPrimitives:MTLPrimitiveTypeTriangle vertexStart:0 vertexCount:3];[enc endEncoding];metricDraws(1);
    endPass();
    gpuKeepWarm.notePresent(device);   // gpu_keep_warm pauses when no frame reached this point for 500 ms
    if(gpuKeepWarm.autoMode.load(std::memory_order_relaxed)){   // render (main) thread: the window's screen is safe to read here
        static int64_t lastHzCheck=0;int64_t t=AnnealGpuKeepWarm::nowNs();
        if(t-lastHzCheck>1000000000){lastHzCheck=t;gpuKeepWarm.displayHz.store(surfaceView&&surfaceView.window?(int)surfaceView.window.screen.maximumFramesPerSecond:0);}
        gpuKeepWarm.uncapped.store(uncappedPreview||(layer&&!layer.displaySyncEnabled),std::memory_order_relaxed);   // VSync off runs uncapped too
    }
    if(asyncSubmission){
        [command presentDrawable:drawable];
        presentQueued=true;
    }
}

extern "C" JNIEXPORT jstring JNICALL Java_dev_anneal_client_metal_MetalNative_deviceName(JNIEnv *env,jclass){return env->NewStringUTF(device.name.UTF8String);}
// On-demand report data. Call only on the render thread. This allocates CPU
// bookkeeping, but introduces no GPU allocation, wait, flush or per-frame work.
extern "C" JNIEXPORT jstring JNICALL Java_dev_anneal_client_metal_MetalNative_terrainInfo(JNIEnv *env,jclass){
    @autoreleasepool {
        if(!NSThread.isMainThread)return env->NewStringUTF("{\"available\":false,\"reason\":\"render_thread_required\"}");
        uint64_t source=0,linear=0,remap=0,bounds=0,directory=0,groups=0;
        std::unordered_set<uintptr_t> seen;
        auto size=[&](id<MTLBuffer> value)->uint64_t{
            if(!value||!seen.insert((uintptr_t)(__bridge void*)value).second)return 0;
            return value.length;
        };
        for(const auto& entry:liveSections.pages){
            const auto& page=entry.second;
            for(int layer=0;layer<2;layer++){
                source+=size(page.vertices[layer]);bounds+=size(page.bounds[layer]);
                uint64_t faces=size(page.faces[layer]);
                uint64_t indexBytes=std::min(faces,(uint64_t(page.quads[layer])*4u+15u)&~uint64_t(15u));
                remap+=indexBytes;linear+=faces-indexBytes;
            }
        }
        for(int layer=0;layer<2;layer++){
            directory+=size(liveSceneRenderer.directories[layer])+size(liveSceneRenderer.arguments[layer])
                +size(liveSceneRenderer.objectBounds[layer])+size(liveSceneRenderer.unitHistories[layer]);
            for(int bank=0;bank<2;bank++)groups+=size(liveSceneRenderer.visibleGroups[layer][bank]);
            groups+=size(liveSceneRenderer.survivingGroups[layer]);
        }
        {
            auto pool=liveSceneRenderer.groupBanks.state;
            std::lock_guard guard(pool->mutex);
            for(const auto& frame:pool->banks)if(frame)for(int layer=0;layer<2;layer++)
                groups+=size(frame->visible[layer])+size(frame->surviving[layer]);
        }
        uint64_t pyramid=liveSceneRenderer.pyramid?liveSceneRenderer.pyramid->texture.allocatedSize:0;
        const bool hierarchyPath=liveSceneRenderer.forcedStrategy>=0
            ?liveSceneRenderer.forcedStrategy==1:liveSceneRenderer.selector.previousPlan.hierarchy;
        NSDictionary* info=@{
            @"available":@YES,@"epoch":@(liveSections.epoch),
            @"sections":@(liveSections.pages.size()),@"active_sections":@(liveSections.activeIds.size()),
            @"quads":@(liveSections.residentQuads),@"publications":@(liveSections.publications),
            @"scene_revisions":@(liveSections.updates),@"directory_rebuilds":@(liveSceneRenderer.rebuilds),
            @"picker":@{
                @"active_path":hierarchyPath?@"hierarchy":@"forward",
                @"calibrating":@(liveSceneRenderer.selector.active),
                @"trained":@(liveSceneRenderer.selector.trained),
                @"failed":@(liveSceneRenderer.selector.failed()),
                @"decisions":@(liveSceneRenderer.selector.decisions),
                @"generation":@(liveSceneRenderer.selector.generation),
                @"stage":@(liveSceneRenderer.selector.stage),
                @"forward_interval_ms":std::isfinite(liveSceneRenderer.selector.lastForwardMs)
                    ?@(liveSceneRenderer.selector.lastForwardMs):(id)NSNull.null,
                @"hierarchy_interval_ms":std::isfinite(liveSceneRenderer.selector.lastHierarchyMs)
                    ?@(liveSceneRenderer.selector.lastHierarchyMs):(id)NSNull.null,
                @"scope":@"On-demand state of the most recent terrain selection. Intervals include CPU and GPU overlap; they are not GPU durations."
            },
            @"immutable_source_bytes":@(source),@"cluster_geometry_bytes":@(linear),
            @"face_index_bytes":@(remap),@"cluster_bounds_bytes":@(bounds),
            @"directory_and_history_bytes":@(directory),@"group_pool_bytes":@(groups),
            @"pyramid_allocated_bytes":@(pyramid),
            @"active_engine_buffer_bytes":@(source+linear+remap+bounds+directory+groups),
            @"vanilla_opaque_payload_bytes":@(liveSections.residentQuads*128u),
            @"device_allocated_bytes":@(device.currentAllocatedSize),
            @"scope":@"Current engine-owned buffers. Vanilla payload is a lower bound, not arena capacity. Retired resources still held by in-flight commands are included only in device allocation."
        };
        NSData* json=[NSJSONSerialization dataWithJSONObject:info options:0 error:nil];
        if(!json)return env->NewStringUTF("{\"available\":false,\"reason\":\"serialization_failed\"}");
        return env->NewStringUTF([[NSString alloc] initWithData:json encoding:NSUTF8StringEncoding].UTF8String);
    }
}

extern "C" JNIEXPORT jstring JNICALL Java_dev_anneal_client_metal_MetalNative_systemInfo(JNIEnv *env,jclass){
    @autoreleasepool {
        NSProcessInfo *process=NSProcessInfo.processInfo;
        qos_class_t qos=QOS_CLASS_UNSPECIFIED;int relative=0;pthread_get_qos_class_np(pthread_self(),&qos,&relative);
        NSMutableDictionary *info=[@{@"thermal_state":@((NSInteger)process.thermalState),@"low_power_mode":@(process.lowPowerModeEnabled),
            @"thread_qos":@((unsigned)qos),@"buffer_allocations":@(bufferAllocations),
            @"device_current_allocated_bytes":@(device.currentAllocatedSize),@"device_recommended_working_set_bytes":@(device.recommendedMaxWorkingSetSize)} mutableCopy];
        const char* fastFragments=annealBundleValue("ANNEAL_GAME_FAST_FRAGMENT");
        NSString* renderPolicy=fastFragments&&!strcmp(fastFragments,"all")?@"precise-vertex-fast-fragment-v1":
            fastFragments&&!strcmp(fastFragments,"translucent")?@"precise-vertex-fast-translucent-fragment-v1":AnnealArithmeticPolicy;
        info[@"shader_preparation"]=@{@"arithmetic_policy":renderPolicy,@"internal_arithmetic_policy":AnnealArithmeticPolicy,
            @"library_hits":@(annealLibraryHits.load()),@"library_misses":@(annealLibraryMisses.load()),@"surface_blit_ready":@(surfaceBlitPipeline!=nil)};
        info[@"rgss_early_out"]=@{@"enabled":@(annealRgssEarlyOut),@"rewritten_fragment_shaders":@(annealRgssRewritten.load()),
            @"unmatched_rgss_shaders":@(annealRgssUnmatched.load())};
        info[@"buffer_renaming"]=@{@"renamed_writes":@(renamedWrites),@"allocations":@(renamedAllocations),@"reuses":@(renamedReuses),
            @"dropped":@(renamedDropped),@"retired_pending":@(retiredBackings.size()),@"free_bytes":@(freeBackingBytes),
            @"command_serial":@(commandSerialCounter),@"completed_serial":@(annealCompletedSerial()),
            @"scope":@"Lifetime counters for CPU-written uniform buffers that received a fresh backing instead of a GPU blit."};
        int64_t ring[kAnnealIcbRingStatCount]={};gpuIndexedCommands.writeStats(ring,kAnnealIcbRingStatCount);
        info[@"gpu_indexed_icb"]=@{@"enabled":@(gpuIndexedIcb),@"preparations":@(gpuIndexedCommands.preparations),@"encoded_groups":@(gpuIndexedCommands.encodedGroups),@"encoded_draws":@(gpuIndexedCommands.encodedDraws),@"executions":@(gpuIndexedCommands.executions),@"logical_draws":@(gpuIndexedCommands.logicalDraws),@"allocations":@(gpuIndexedCommands.allocations),@"pool_slots":@(gpuIndexedCommands.size()),@"retained_bytes":@(gpuIndexedCommands.retainedBytes),@"fallback_frames":@(gpuIndexedCommands.fallbackFrames),@"fallback_draws":@(gpuIndexedCommands.fallbackDraws),@"trimmed_slots":@(gpuIndexedCommands.trimmedSlots),@"invalid_index_ranges_at_last_gpu_wait":@(completedGpuIndexedErrors),
            @"ring":@{@"depth":@(ring[kAnnealIcbRingDepth]),@"applied_depth":@(ring[kAnnealIcbRingApplied]),@"sets":@(ring[kAnnealIcbRingSets]),
                @"sets_in_use":@(ring[kAnnealIcbRingInUse]),@"max_sets_in_use":@(ring[kAnnealIcbRingMaxInUse]),@"fresh_sets":@(ring[kAnnealIcbRingFreshSets]),
                @"resets_in_use":@(ring[kAnnealIcbRingResetsInUse]),@"frames":@(ring[kAnnealIcbRingFrames]),@"retained_bytes":@(ring[kAnnealIcbRingRetainedBytes]),
                @"execute_mismatches":@(ring[kAnnealIcbRingExecuteMismatches]),@"released_sets":@(ring[kAnnealIcbRingReleasedSets]),
                @"scope":@"Three-set GPU ICB ring. resets_in_use: frames that reset a set an unfinished frame still executes after the pool limit, so the GPU serialized them. fresh_sets: lifetime count of sets added because every set was in use; released_sets: fresh sets that gave their memory back after sitting idle. execute_mismatches: times a set was executed in another command buffer than the one that prepared it (ownership moved to the executing one)."}};
        info[@"uncapped_preview"]=@{@"enabled":@(uncappedPreview),@"frames":@(previewFrames),@"presented":@(previewPresented),
            @"skipped":@(previewSkipped),@"queue_resets":@(previewResets),
            @"queued_current_epoch":@(previewQueue.count()),
            @"scope":@"Frames rendered while uncapped preview was on; presented ones went through VSync presentation, skipped ones had no drawable. Queued tickets cover the current epoch; resets do not prove physical completion."};
        auto warm=gpuKeepWarm.startup.snapshot();
        info[@"gpu_keep_warm_start"]=@{@"enabled":@(warm.enabled),@"worker_ready":@(warm.ready),@"auto":@(warm.automatic),
            @"failure_kind":@(warm.failure),@"system_error":@(warm.systemError),@"failures":@(warm.failures),
            @"cleanup_failures":@(warm.cleanupFailures),@"thread_attribute_cleanup_errors":@(gpuKeepWarm.threadAttributeCleanupErrors.load())};
        info[@"texture_argument_allocations"]=@(argumentTableAllocations);
        info[@"finite_fence_wait"]=@"command_completion_notification";
        info[@"metal_device_class"]=NSStringFromClass([(id)device class]);
        info[@"validation_effective"]=[NSNumber numberWithBool:[NSStringFromClass([(id)device class]) containsString:@"Debug"]];
        // Read only Anneal's own SDL view and window, to distinguish GPU throughput
        // from an actually visible presentation surface. Never changes window focus.
        if(layer){
            NSView *view=surfaceView;NSWindow *window=view.window;
            NSMutableArray *siblings=[NSMutableArray new];
            for(NSView *sibling in view.superview.subviews)[siblings addObject:@{@"class":NSStringFromClass(sibling.class),@"is_anneal":@(sibling==view),@"hidden":@(sibling.hidden),@"frame":NSStringFromRect(sibling.frame),@"layer_class":sibling.layer?NSStringFromClass(sibling.layer.class):@"none"}];
            info[@"window_screen"]=@{@"name":window.screen.localizedName?:@"none",@"display_id":window.screen.deviceDescription[@"NSScreenNumber"]?:@0,@"maximum_frames_per_second":@(window.screen.maximumFramesPerSecond),@"frame":NSStringFromRect(window.frame)};
            info[@"surface"]=@{@"display_sync_enabled":@(layer.displaySyncEnabled),@"drawable_width":@(layer.drawableSize.width),@"drawable_height":@(layer.drawableSize.height),@"contents_scale":@(layer.contentsScale),@"layer_bounds":NSStringFromRect(layer.bounds),@"layer_hidden":@(layer.hidden),@"layer_opacity":@(layer.opacity),@"layer_has_superlayer":@(layer.superlayer!=nil),@"presents_with_transaction":@(layer.presentsWithTransaction),@"maximum_drawable_count":@(layer.maximumDrawableCount),@"view_frame":view?NSStringFromRect(view.frame):@"none",@"view_bounds":view?NSStringFromRect(view.bounds):@"none",@"view_hidden":@(view.hidden),@"view_hidden_ancestor":@(view.hiddenOrHasHiddenAncestor),@"window_attached":@(window!=nil),@"window_visible":@(window.visible),@"window_occlusion_visible":@((window.occlusionState&NSWindowOcclusionStateVisible)!=0),@"window_minimized":@(window.miniaturized),@"window_key":@(window.keyWindow),@"application_active":@(NSApp.active),@"main_thread":@(NSThread.isMainThread),@"siblings":siblings};
        }
        if(layer){
            NSView *view=surfaceView;NSWindow *window=view.window;
            CALayer *root=layer;while(root.superlayer)root=root.superlayer;
            CALayer *windowRoot=window.contentView.layer;while(windowRoot.superlayer)windowRoot=windowRoot.superlayer;
            NSMutableDictionary *surface=[info[@"surface"] mutableCopy];
            surface[@"layer_matches_view"]=@(layer==view.layer);
            surface[@"layer_root_matches_window_root"]=@(root==windowRoot);
            surface[@"window_content_view_class"]=window.contentView?NSStringFromClass(window.contentView.class):@"none";
            surface[@"view_layer_class"]=view.layer?NSStringFromClass(view.layer.class):@"none";
            surface[@"layer_opaque"]=@(layer.opaque);
            surface[@"bundle_identifier"]=NSBundle.mainBundle.bundleIdentifier?:@"none";
            NSMutableArray *chain=[NSMutableArray new];
            for(CALayer *item=layer;item;item=item.superlayer)[chain addObject:@{@"class":NSStringFromClass(item.class),@"hidden":@(item.hidden),@"opacity":@(item.opacity),@"bounds":NSStringFromRect(item.bounds),@"position":NSStringFromPoint(item.position)}];
            surface[@"layer_ancestors"]=chain;info[@"surface"]=surface;
        }
        NSData *data=[NSJSONSerialization dataWithJSONObject:info options:0 error:nil];NSString *json=[[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding];return env->NewStringUTF(json.UTF8String);
    }
}
#if ANNEAL_DEVELOPMENT
extern "C" JNIEXPORT jlongArray JNICALL Java_dev_anneal_client_metal_MetalNative_metricSamples(JNIEnv *env,jclass){
    @autoreleasepool {try {submit();std::lock_guard<std::mutex> guard(metricsMutex);recordingMetrics=false;recordPresentations=false;jlongArray result=env->NewLongArray((jsize)metricValues.size());if(result)env->SetLongArrayRegion(result,0,(jsize)metricValues.size(),metricValues.data());return result;}
    catch(const std::exception& ex){env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),ex.what());return nullptr;}}
}
// Discard ownership even when submission or export failed. No submission, allocation or row mutation;
// a stale full-capture release must never stop a presentation-only observer.
extern "C" JNIEXPORT void JNICALL Java_dev_anneal_client_metal_MetalNative_stopMetricCapture(JNIEnv *env,jclass){
    try{std::lock_guard<std::mutex> guard(metricsMutex);if(!recordingMetrics)return;recordingMetrics=false;recordPresentations=false;}
    catch(const std::exception& ex){env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),ex.what());}
}
extern "C" JNIEXPORT jlongArray JNICALL Java_dev_anneal_client_metal_MetalNative_cpuSamples(JNIEnv *env,jclass){
    flushCpuFrame();jlongArray result=env->NewLongArray((jsize)cpuMetricValues.size());
    if(result&&!cpuMetricValues.empty())env->SetLongArrayRegion(result,0,(jsize)cpuMetricValues.size(),cpuMetricValues.data());return result;
}
#endif
// Continuous recording: hand over completed rows and keep recording. Command-buffer rows are
// appended by completion handlers under metricsMutex; frame-scope rows only on the render
// thread, which is the only caller of drainCpuSamples.
static jlongArray annealLongArray(JNIEnv *env,const std::vector<jlong>& values){
    jlongArray result=env->NewLongArray((jsize)values.size());
    if(result&&!values.empty())env->SetLongArrayRegion(result,0,(jsize)values.size(),values.data());
    return result;
}
#if ANNEAL_DEVELOPMENT
extern "C" JNIEXPORT jlongArray JNICALL Java_dev_anneal_client_metal_MetalNative_drainMetricSamples(JNIEnv *env,jclass){
    std::vector<jlong> drained;
    {std::lock_guard<std::mutex> guard(metricsMutex);drained.swap(metricValues);}
    return annealLongArray(env,drained);
}
extern "C" JNIEXPORT jlongArray JNICALL Java_dev_anneal_client_metal_MetalNative_drainCpuSamples(JNIEnv *env,jclass){
    std::vector<jlong> drained;drained.swap(cpuMetricValues);
    return annealLongArray(env,drained);
}
#endif
// Hands over presentation rows older than the newest 32, whose callbacks have normally
// arrived; a row still without a callback is exported with callback_received=0.
extern "C" JNIEXPORT jlongArray JNICALL Java_dev_anneal_client_metal_MetalNative_drainPresentationSamples(JNIEnv *env,jclass){
    constexpr size_t stride=14,keep=32;
    std::vector<jlong> drained;
    {
        std::lock_guard<std::mutex> guard(metricsMutex);
        size_t rows=presentationValues.size()/stride;
        if(rows>keep){
            size_t take=(rows-keep)*stride;
            drained.assign(presentationValues.begin(),presentationValues.begin()+(std::ptrdiff_t)take);
            presentationValues.erase(presentationValues.begin(),presentationValues.begin()+(std::ptrdiff_t)take);
            presentationBase+=take;
        }
    }
    return annealLongArray(env,drained);
}
// Windows on screen above the game's window that overlap it (they make macOS composite the game instead of showing it
// directly): owner application, pid, layer, bounds and alpha as JSON. Window titles are never read. Any thread.
extern "C" JNIEXPORT jstring JNICALL Java_dev_anneal_client_metal_MetalNative_overlayWindows(JNIEnv *env,jclass){
    @autoreleasepool {
        try {
            int64_t number=gameWindowNumber.load(std::memory_order_relaxed);
            annealRequireOverlay(number>0&&number<=std::numeric_limits<std::uint32_t>::max(),"Game window identity is unavailable");
            AnnealOwnedWindowList own(CGWindowListCopyWindowInfo(kCGWindowListOptionIncludingWindow,(CGWindowID)number));
            CGRect game=annealGameWindowBounds(static_cast<std::uint32_t>(number),own.value);
            AnnealOwnedWindowList above(CGWindowListCopyWindowInfo(kCGWindowListOptionOnScreenAboveWindow|kCGWindowListExcludeDesktopElements,(CGWindowID)number));
            NSArray* out=annealOverlappingWindows(game,above.value);
            NSData* data=[NSJSONSerialization dataWithJSONObject:out options:0 error:nil];
            NSString* json=data?[[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding]:nil;
            annealRequireOverlay(json!=nil,"Window query JSON encoding failed");
            return env->NewStringUTF(json.UTF8String);
        } catch(const std::exception& error) {
            if(!env->ExceptionCheck())env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),error.what());
            return nullptr;
        }
    }
}
extern "C" JNIEXPORT jlongArray JNICALL Java_dev_anneal_client_metal_MetalNative_presentationSamples(JNIEnv *env,jclass){
    std::lock_guard<std::mutex> guard(metricsMutex);jlongArray result=env->NewLongArray((jsize)presentationValues.size());
    if(result&&!presentationValues.empty())env->SetLongArrayRegion(result,0,(jsize)presentationValues.size(),presentationValues.data());return result;
}
extern "C" JNIEXPORT jlong JNICALL Java_dev_anneal_client_metal_MetalNative_pipeline(JNIEnv *env,jclass,jstring json){
    @autoreleasepool {try {
        const char *chars=env->GetStringUTFChars(json,nullptr);NSData *data=[[NSString stringWithUTF8String:chars] dataUsingEncoding:NSUTF8StringEncoding];env->ReleaseStringUTFChars(json,chars);
        NSError *error=nil;NSDictionary *info=[NSJSONSerialization JSONObjectWithData:data options:0 error:&error];if(!info)fail(error.description);return retainObject(createPipeline(info));
    }catch(const std::exception& e){env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),e.what());return 0;}}
}

extern "C" JNIEXPORT jlong JNICALL Java_dev_anneal_client_metal_MetalNative_call(JNIEnv *env,jclass,jint op,jlong a,jlong b,jlong c,jlong d,jlong e,jlong f){
    @autoreleasepool {try {
    switch(op){
    case 0:
        // This game reconstructs its window and world itself. Ignore Cocoa's crash-restoration prompt
        // for this process only; registerDefaults does not change global/user preferences.
        [[NSUserDefaults standardUserDefaults] registerDefaults:@{@"NSQuitAlwaysKeepsWindows":@NO,@"ApplePersistenceIgnoreState":@YES}];
        if(a)setenv("MTL_DEBUG_LAYER","1",1);device=MTLCreateSystemDefaultDevice();if(!device)throw std::runtime_error("No native Metal device");queue=[device newCommandQueue];return 1;
    case 1:if(a){annealEvictTexelViews((uintptr_t)a);id released=CFBridgingRelease((void*)a);(void)released;}return 0;
    case 2:{jlong start=metricStart();bufferAllocations++;NSUInteger allocated=((NSUInteger)a+255)&~255ULL;MTLResourceOptions options=MTLResourceStorageModeShared;
        id<MTLBuffer> buffer=[device newBufferWithLength:allocated options:options];if(buffer&&allocated>(NSUInteger)a)memset((char*)buffer.contents+a,0,allocated-a);metricSpan(start,3,4);return retainObject(buffer);}
    case 3:return (jlong)[(id<MTLBuffer>)object(a) contents];
    case 4:{MTLTextureDescriptor *td=[MTLTextureDescriptor new];td.pixelFormat=pixel((int)a);td.width=b;td.height=c;td.mipmapLevelCount=e;td.storageMode=MTLStorageModePrivate;
        MTLTextureUsage usage=((f&4)?MTLTextureUsageShaderRead:0)|((f&8)?MTLTextureUsageRenderTarget:0);
        // Same-format views (op 5) need no PixelFormatView usage; that flag disables lossless compression.
        // Copy-only textures would otherwise be MTLTextureUsageUnknown, which also disables optimizations.
        if(usage==0)usage=MTLTextureUsageShaderRead;
        td.usage=usage;
        if(f&16){td.textureType=MTLTextureTypeCube;td.arrayLength=d/6;}else if(d>1){td.textureType=MTLTextureType2DArray;td.arrayLength=d;}else td.textureType=MTLTextureType2D;return retainObject([device newTextureWithDescriptor:td]);}
    case 5:{id<MTLTexture> t=object(a);NSUInteger slices=(t.textureType==MTLTextureTypeCube)?6*t.arrayLength:t.arrayLength;return retainObject([t newTextureViewWithPixelFormat:t.pixelFormat textureType:t.textureType levels:NSMakeRange(b,c) slices:NSMakeRange(0,slices)]);}
    case 6:return retainObject(annealCreateSampler(a,b,c,d,e,dbl(f)));
    case 7:layer=object(a);surfaceView=object(b);gameWindowNumber.store(surfaceView&&surfaceView.window?(int64_t)surfaceView.window.windowNumber:0,std::memory_order_relaxed);layer.device=device;layer.pixelFormat=MTLPixelFormatBGRA8Unorm;layer.framebufferOnly=YES;layer.maximumDrawableCount=3;layer.presentsWithTransaction=NO;return 0;
    case 8:{
        // c: the player's VSync choice. Returns 1 when unsynchronized.
        bool sync=c!=0;
        previewQueue.reset();previewSkip=false;
        layer.drawableSize=CGSizeMake(a,b);layer.displaySyncEnabled=sync;return layer.displaySyncEnabled?0:1;}
    case 9:checkGpuError();presentQueued=false;terrainLiveDrawn=false;
        if(uncappedPreview&&!lateDrawable){
            previewFrames++;
            // Keep at most three frames in flight on the GPU.
            id<MTLCommandBuffer> oldest=previewInflight[previewSlot];
            if(oldest){jlong start=metricStart();[oldest waitUntilCompleted];metricSpan(start,1,0);}
            // A drawable without a callback must not stall preview forever.
            if(previewQueue.watchdog(CACurrentMediaTime()))previewResets++;
            int queued=previewQueue.count();
            if(queued>=2){previewSkip=true;previewSkipped++;currentPresentationIndex=SIZE_MAX;return 0;}
            previewSkip=false;previewPresented++;
        }
        if(lateDrawable)drawablePending=true;else acquireDrawable();return 0;
    case 10:
        if(previewSkip){previewSkip=false;drawable=nil;presentQueued=false;return 0;}
        if(drawablePending)acquireDrawable();
        if(!presentQueued){
            if(asyncSubmission&&lastSubmitted)[lastSubmitted waitUntilScheduled];
            [drawable present];
        }
        drawable=nil;presentQueued=false;return 0;
    case 11:if(previewSkip)return 0;
        if(drawablePending){if(submitBeforeDrawable)submit(false);acquireDrawable();}surfaceBlit(object(a));return 0;
    case 12:submit(!asyncSubmission);terrainLiveDrawn=false;terrainLiveFrame++;
        if(uncappedPreview){previewInflight[previewSlot]=lastSubmitted;previewSlot=(previewSlot+1)%3;}
        return 0;
    case 13:{
        jlong *p=(jlong*)a;
        if(render)throw std::runtime_error("Nested Metal render pass");
        if(!p||p[0]<0||p[0]>8)throw std::runtime_error("Render pass color attachment count");ensureCommand();
        auto decodeLoad=[](jlong code)->MTLLoadAction{
            switch(code&3){case 1:return MTLLoadActionClear;case 2:return MTLLoadActionDontCare;default:return MTLLoadActionLoad;}
        };
        MTLRenderPassDescriptor *rp=[MTLRenderPassDescriptor renderPassDescriptor];
        bool anyDontCareStore=false;
        for(int i=0;i<p[0];i++){
            jlong *x=p+8+6*i;if(!x[0])continue;
            auto ca=rp.colorAttachments[i];
            ca.texture=object(x[0]);
            ca.loadAction=decodeLoad(x[1]);
            bool dontStore=(x[1]&4)!=0;
            ca.storeAction=dontStore?MTLStoreActionDontCare:MTLStoreActionStore;
            anyDontCareStore|=dontStore;
            ca.clearColor=MTLClearColorMake(dbl(x[2]),dbl(x[3]),dbl(x[4]),dbl(x[5]));
        }
        jlong df=p[6];
        bool noDepthAspect=(df&(1LL<<16))!=0;
        passDepth=(p[5]!=0)&&!noDepthAspect;
        passStencil=(p[5]!=0)&&((df&8)!=0);
        passNoPark=((df&(1LL<<17))!=0)||passStencil;
        if(passDepth){
            rp.depthAttachment.texture=object(p[5]);
            rp.depthAttachment.loadAction=decodeLoad(df);
            bool dontStore=(df&4)!=0;
            rp.depthAttachment.storeAction=dontStore?MTLStoreActionDontCare:MTLStoreActionStore;
            anyDontCareStore|=dontStore;
            rp.depthAttachment.clearDepth=dbl(p[7]);
        }
        if(passStencil){
            rp.stencilAttachment.texture=object(p[5]);
            rp.stencilAttachment.loadAction=decodeLoad(df>>4);
            bool dontStore=(df&64)!=0;
            rp.stencilAttachment.storeAction=dontStore?MTLStoreActionDontCare:MTLStoreActionStore;
            anyDontCareStore|=dontStore;
            rp.stencilAttachment.clearStencil=(uint32_t)((df>>8)&0xFF);
        }
        passNoPark|=anyDontCareStore;
        id<MTLTexture> target=rp.depthAttachment.texture?:rp.stencilAttachment.texture;
        for(int i=0;i<p[0];i++)if(rp.colorAttachments[i].texture)target=rp.colorAttachments[i].texture;
        passColorFormat0=rp.colorAttachments[0].texture?rp.colorAttachments[0].texture.pixelFormat:MTLPixelFormatInvalid;
        passDepthFormat=passDepth?rp.depthAttachment.texture.pixelFormat:MTLPixelFormatInvalid;
        passStencilFormat=passStencil?rp.stencilAttachment.texture.pixelFormat:MTLPixelFormatInvalid;
        if(!target)throw std::runtime_error("Render pass has no attachments");passWidth=target.width;passHeight=target.height;
        MTLScissorRect area=annealClipRect(p[3],p[4],p[1],p[2],passWidth,passHeight);
        bool partial=area.x||area.y||area.width!=passWidth||area.height!=passHeight;
        AnnealPassFusion::prepareBands(device,command,rp,area);
        if(partial){
            AnnealPassFusion::flush();
            for(int i=0;i<p[0];i++){auto ca=rp.colorAttachments[i];if(ca.texture&&ca.loadAction==MTLLoadActionClear){auto c=ca.clearColor;annealScopedClear(device,command,ca.texture,nil,area,(simd_float4){(float)c.red,(float)c.green,(float)c.blue,(float)c.alpha},0);ca.loadAction=MTLLoadActionLoad;}}
            if(passDepth&&rp.depthAttachment.loadAction==MTLLoadActionClear){annealScopedClear(device,command,nil,rp.depthAttachment.texture,area,(simd_float4){0,0,0,0},rp.depthAttachment.clearDepth);rp.depthAttachment.loadAction=MTLLoadActionLoad;}
            if(passStencil&&rp.stencilAttachment.loadAction==MTLLoadActionClear){annealScopedClearStencil(device,command,rp.stencilAttachment.texture,area,rp.stencilAttachment.clearStencil);rp.stencilAttachment.loadAction=MTLLoadActionLoad;}
        }
        livePass=rp;liveScissor=area;
        liveViewport=MTLViewport{0,0,double(passWidth),double(passHeight),0.0,1.0};
        render=AnnealPassFusion::begin(device,rp,area);
        if(!render)render=AnnealGpuStages::render(command,rp,"game-render-pass");
        if(!render)throw std::runtime_error("Failed to begin Metal render pass");
        passDepthFormat=rp.depthAttachment.texture?rp.depthAttachment.texture.pixelFormat:MTLPixelFormatInvalid;
        [render setViewport:AnnealPassFusion::viewport(liveViewport)];[render setScissorRect:area];[render setFrontFacingWinding:MTLWindingClockwise];
        return 0;
    }
    case 14:logicalEndPass();return 0;
    case 15:{requireRender();AnnealPipeline *p=object(a);currentPipeline=p;
        if(AnnealPassFusion::bandPass&&((passDepth&&(p.bias!=0||p.slope!=0))||(p.readsExternalDepth&&!isNativeTerrainCandidate(p))))restoreLogicalDepth();
#if ANNEAL_DEVELOPMENT
        int ko=privateArenaKnockout();privateArenaDropDraw=(ko>=1&&ko<=3&&ko==privateArenaPassKind)||
            (ko==5&&privateArenaPassKind!=0)||(ko==4&&[p.name isEqualToString:@"minecraft:pipeline/vignette"]);
#endif
        AnnealGpuStages::pipeline(render,p.name);
        id<MTLRenderPipelineState> rps=p.hasFixedDepthFormat?p.withDepth:(livePass.depthAttachment.texture?p.withDepth:p.withoutDepth);
        [render setRenderPipelineState:rps];
        [render setDepthStencilState:(passDepth||passStencil)?p.depth:p.noDepth];
        if(p.hasStencil)[render setStencilFrontReferenceValue:p.stencilFrontRef backReferenceValue:p.stencilBackRef];
        [render setCullMode:p.cull];[render setTriangleFillMode:p.fill];[render setDepthBias:p.bias slopeScale:p.slope clamp:0];primitive=p.primitive;triangleFan=p.triangleFan;
        return 0;}
    case 16:requireRender();if(a<0||a>=16)throw std::runtime_error("Uniform binding exceeds native table");
        liveBindings[a]=object(b);liveOffsets[a]=c;
        [render setVertexBuffer:object(b) offset:c atIndex:a];[render setFragmentBuffer:object(b) offset:c atIndex:a];return 0;
    case 17:{requireRender();if(a<0||a>=32)throw std::runtime_error("Texture binding exceeds native table");
        id<MTLTexture> tex=splitFusedAttachmentRead(object(b));
        textureBindings[a]=tex;
        [render setVertexTexture:tex atIndex:a];[render setFragmentTexture:tex atIndex:a];
        if(c){
            jlong sSlot=d>0?(d-1):a;
            if(sSlot<0||sSlot>=16)throw std::runtime_error("Sampler binding exceeds native table");
            id<MTLSamplerState> samp=object(c);
            samplerBindings[sSlot]=samp;
            [render setVertexSamplerState:samp atIndex:sSlot];[render setFragmentSamplerState:samp atIndex:sSlot];
        }
        return 0;}
    case 18:requireRender();if(a<16||a>=32)throw std::runtime_error("Vertex binding exceeds native table");liveBindings[a]=object(b);liveOffsets[a]=c;[render setVertexBuffer:object(b) offset:c atIndex:a];return 0;
    case 19:requireRender();indexBuffer=object(a);indexBytes=b;indexType=b==2?MTLIndexTypeUInt16:MTLIndexTypeUInt32;return 0;
    case 20:requireRender();if(skipArenaDraw())return 0;if(terrainLiveDraw())return 0;metricDraws(1);if(triangleFan)throw std::runtime_error("Indexed triangle fan needs index remapping");if(a&&b)[render drawIndexedPrimitives:primitive indexCount:a indexType:indexType indexBuffer:indexBuffer indexBufferOffset:c*indexBytes instanceCount:b baseVertex:d baseInstance:e];return 0;
    case 21:requireRender();if(skipArenaDraw())return 0;metricDraws(1);if(a&&b){if(triangleFan){if(a>=3)[render drawIndexedPrimitives:MTLPrimitiveTypeTriangle indexCount:(a-2)*3 indexType:MTLIndexTypeUInt32 indexBuffer:fanBuffer(a) indexBufferOffset:0 instanceCount:b baseVertex:c baseInstance:d];}else [render drawPrimitives:primitive vertexStart:c vertexCount:a instanceCount:b baseInstance:d];}return 0;
    case 22:requireRender();liveScissor=annealClipRect(a,b,c,d,passWidth,passHeight);[render setScissorRect:liveScissor];return 0;
    case 23:requireRender();if(terrainLiveConfigured||AnnealPassFusion::mode())livePushConstants=[NSData dataWithBytes:(void*)a length:b];[render setVertexBytes:(void*)a length:b atIndex:30];[render setFragmentBytes:(void*)a length:b atIndex:30];return 0;
    // WRITE_BUFFER(buffer, offset, source, length) and COPY_BUFFER(source, offset, destination, offset, length).
    case 24:{jlong start=metricStart();
        id<MTLBuffer> staging=[device newBufferWithBytes:(void*)c length:d options:MTLResourceStorageModeShared];auto enc=blitBytes("buffer-upload",d);[enc copyFromBuffer:staging sourceOffset:0 toBuffer:object(a) destinationOffset:b size:d];[enc endEncoding];
        metricSpan(start,5,6);return 0;}
    case 25:{
        auto enc=blitBytes("buffer-copy",e);[enc copyFromBuffer:object(a) sourceOffset:b toBuffer:object(c) destinationOffset:d size:e];[enc endEncoding];
        return 0;}
    case 26:{jlong *p=(jlong*)a;id<MTLTexture> dst=object(p[0]);
        if(dst.pixelFormat==MTLPixelFormatDepth32Float_Stencil8||dst.pixelFormat==MTLPixelFormatDepth24Unorm_Stencil8)throw std::runtime_error("Combined depth-stencil texture upload is not supported");
        NSUInteger rowBytes=(NSUInteger)p[6]*bytesPerPixel(dst.pixelFormat);
        if(p[6]>0&&p[7]>0&&(NSUInteger)p[8]<rowBytes)throw std::runtime_error("Texture upload row stride is smaller than physical pixel width");
        NSUInteger aligned=(rowBytes+255)&~255ULL;id<MTLBuffer> src;NSUInteger offset=0,sourceRow=aligned;if(p[9]){src=object(p[9]);offset=p[10];sourceRow=p[8];}else{src=[device newBufferWithLength:aligned*p[7] options:MTLResourceStorageModeShared];for(int y=0;y<p[7];y++)memcpy((char*)src.contents+y*aligned,(char*)p[1]+y*p[8],rowBytes);}auto enc=blitBytes("texture-upload",rowBytes*p[7]);[enc copyFromBuffer:src sourceOffset:offset sourceBytesPerRow:sourceRow sourceBytesPerImage:sourceRow*p[7] sourceSize:MTLSizeMake(p[6],p[7],1) toTexture:dst destinationSlice:p[3] destinationLevel:p[2] destinationOrigin:MTLOriginMake(p[4],p[5],0)];[enc endEncoding];return 0;}
    case 27:{jlong *p=(jlong*)a;id<MTLTexture> srcTex=object(p[0]);
        if(srcTex.pixelFormat==MTLPixelFormatDepth32Float_Stencil8||srcTex.pixelFormat==MTLPixelFormatDepth24Unorm_Stencil8)throw std::runtime_error("Combined depth-stencil texture readback is not supported");
        if((NSUInteger)p[8]!=(NSUInteger)bytesPerPixel(srcTex.pixelFormat))throw std::runtime_error("Texture readback pixel width does not match physical format");
        if(AnnealPassFusion::bandsTexture(srcTex)){ensureCommand();AnnealPassFusion::materializeBands(device,command);}NSUInteger row=(NSUInteger)p[6]*(NSUInteger)p[8],aligned=(row+255)&~255ULL;id<MTLBuffer> temp=[device newBufferWithLength:aligned*p[7] options:MTLResourceStorageModeShared];auto enc=blitBytes("texture-readback",row*p[7]);[enc copyFromTexture:srcTex sourceSlice:0 sourceLevel:p[3] sourceOrigin:MTLOriginMake(p[4],p[5],0) sourceSize:MTLSizeMake(p[6],p[7],1) toBuffer:temp destinationOffset:0 destinationBytesPerRow:aligned destinationBytesPerImage:aligned*p[7]];[enc endEncoding];submit();id<MTLBuffer> dst=object(p[1]);for(int y=0;y<p[7];y++)memcpy((char*)dst.contents+p[2]+y*row,(char*)temp.contents+y*aligned,row);return 0;}
    case 28:{jlong *p=(jlong*)a;if(AnnealPassFusion::bandsTexture(object(p[0]))||AnnealPassFusion::bandsTexture(object(p[1]))){ensureCommand();AnnealPassFusion::materializeBands(device,command);}
        auto enc=blitBytes("texture-copy",p[7]*p[8]*bytesPerPixel([(id<MTLTexture>)object(p[0]) pixelFormat]));[enc copyFromTexture:object(p[0]) sourceSlice:0 sourceLevel:p[2] sourceOrigin:MTLOriginMake(p[5],p[6],0) sourceSize:MTLSizeMake(p[7],p[8],1) toTexture:object(p[1]) destinationSlice:0 destinationLevel:p[2] destinationOrigin:MTLOriginMake(p[3],p[4],0)];[enc endEncoding];return 0;}
    case 29:{requireRender();if(a<0||a>=32)throw std::runtime_error("Texel buffer binding exceeds native table");
        MTLPixelFormat fmt=pixel((int)e);
        AnnealTexelViewKey key{(uintptr_t)b,fmt,(NSUInteger)c,(NSUInteger)d};
        id<MTLTexture> texture=nil;
        for(const auto& item:texelViewCache)if(item.first==key){texture=item.second;break;}
        if(!texture){
            id<MTLBuffer> buf=(id<MTLBuffer>)object(b);
            NSUInteger bpp=(NSUInteger)bytesPerPixel(fmt);
            NSUInteger width=(NSUInteger)d/bpp;
            NSUInteger align=[device minimumLinearTextureAlignmentForPixelFormat:fmt];
            NSUInteger rowBytes=align>1?(((NSUInteger)d+align-1)&~(align-1)):(NSUInteger)d;
            if((NSUInteger)c+rowBytes>buf.length)rowBytes=(NSUInteger)d;
            MTLTextureDescriptor *td=[MTLTextureDescriptor textureBufferDescriptorWithPixelFormat:fmt width:width resourceOptions:buf.resourceOptions usage:MTLTextureUsageShaderRead];
            texture=[buf newTextureWithDescriptor:td offset:(NSUInteger)c bytesPerRow:rowBytes];
            if(!texture)throw std::runtime_error("Failed to create native texel buffer view");
            if(texelViewCache.size()>=128)texelViewCache.erase(texelViewCache.begin());
            texelViewCache.push_back({key,texture});
        }
        textureBindings[a]=texture;
        [render setVertexTexture:texture atIndex:a];[render setFragmentTexture:texture atIndex:a];return 0;}
    case 30:submit();return 0;
    case 31:previewQueue.reset(true);endPass();submit();texelViewCache.clear();
#if ANNEAL_DEVELOPMENT
        if(annealDiagnosticValue("ANNEAL_ARENA_KNOCKOUT"))fprintf(stderr,"ANNEAL_ARENA_KNOCKOUT mode=%d skipped_other=%llu sky=%llu hand=%llu hud=%llu\n",privateArenaKnockout(),(unsigned long long)privateArenaSkipped[0],(unsigned long long)privateArenaSkipped[1],(unsigned long long)privateArenaSkipped[2],(unsigned long long)privateArenaSkipped[3]);
#endif
        AnnealPassFusion::report();annealReportCompletionFences();
        AnnealPassFusion::resetBands();AnnealLivePyramid::clearPrograms();liveSections.report();liveSceneRenderer.report();liveSceneRenderer=AnnealLiveSceneRenderer{};liveSections.pages.clear();annealClearBackings();annealClearDepthState=nil;annealClearStencilState=nil;gpuIndexedCommands.clear();occlusion.clear();annealClearPipelines=nil;annealClearLibrary=nil;fprintf(stderr,"Anneal native totals: buffer_allocations=%llu\n",(unsigned long long)bufferAllocations);surfaceBlitPipeline=nil;annealClearLibraries();drawable=nil;layer=nil;lastSubmitted=nil;commandFence=nil;lastSubmittedFence=nil;queue=nil;device=nil;return 0;
    case 32:requireRender();if(skipArenaDraw())return 0;metricDraws(c);for(int i=0;i<c;i++)[render drawPrimitives:primitive indirectBuffer:object(a) indirectBufferOffset:b+16*i];return 0;
    case 33:requireRender();if(skipArenaDraw())return 0;if(c>0&&terrainLiveDraw())return 0;metricDraws(c);
        if(currentPipeline.gpuIndexedIcb&&gpuIndexedIcb&&c>0){
            bindTextureArguments(currentPipeline.vertexArguments,false);
            bindTextureArguments(currentPipeline.fragmentArguments,true);
            if(!gpuIndexedCommands.execute(command,render,object(a),b,c,indexBuffer,indexType,primitive))
                for(int i=0;i<c;i++)[render drawIndexedPrimitives:primitive indexType:indexType indexBuffer:indexBuffer indexBufferOffset:0 indirectBuffer:object(a) indirectBufferOffset:b+20*i];
        }else for(int i=0;i<c;i++)[render drawIndexedPrimitives:primitive indexType:indexType indexBuffer:indexBuffer indexBufferOffset:0 indirectBuffer:object(a) indirectBufferOffset:b+20*i];return 0;
#if ANNEAL_DEVELOPMENT
    case 34:{
        annealBeginMetricCapture(metricValues,cpuMetricValues,presentationValues,a!=0,cpuMetricStride,metricsMutex,
            []{submit();},[a]() noexcept {
                metricGeneration++;
                std::fill(frameCpu,frameCpu+7,0);
                presentationBase=0;presentationGeneration++;
                currentPresentationIndex=SIZE_MAX;currentPresentationGeneration=0;currentFrameHost=0;
                recordPresentations=a!=0;currentFrame=0;submissionNumber=0;recordingMetrics=true;
            });
        return 0;}
    case 35:flushCpuFrame();currentFrame=a;if(recordPresentations)currentFrameHost=(jlong)(CACurrentMediaTime()*1e9);return 0;
#endif
    case 36:submit();asyncSubmission=a!=0;return 0;
    case 37:
        // A fence can conservatively cover the rest of its command buffer. Merely creating
        // one need not force an early commit. A blocking CPU wait below guarantees progress.
        if(deferFences)return command?retainObject(commandFence):(lastSubmittedFence?retainObject(lastSubmittedFence):0);
        submit(!asyncSubmission);return lastSubmittedFence?retainObject(lastSubmittedFence):0;
    case 38:{
        jlong start=b!=0?metricStart():0;
        AnnealCompletionFence *fence=object(a);id<MTLCommandBuffer> cb=fence->buffer;
        if(b!=0&&cb.status<MTLCommandBufferStatusCommitted){
            if(cb!=command)throw std::runtime_error("Fence references an unknown uncommitted command buffer");
            submit(false);
        }
        bool completed;
        if(b<0){[cb waitUntilCompleted];completed=cb.status==MTLCommandBufferStatusCompleted;}
        else completed=annealAwaitCompletionFence(fence,b);
        metricSpan(start,1,0);
        if(cb.error)fail(cb.error.description);return completed?1:0;
    }
    case 39:requireRender();liveViewport=MTLViewport{double(a),double(b),double(c),double(d),0.0,1.0};[render setViewport:AnnealPassFusion::viewport(liveViewport)];return 0;
    case 41:submit();deferFences=a!=0;return 0;
    case 44:{
        bool wasLate=lateDrawable;
        lateDrawable=a!=0;submitBeforeDrawable=b!=0;
        if(submitBeforeDrawable&&!lateDrawable)throw std::runtime_error("Pre-drawable submission requires late acquisition");
        // Live switch to early acquisition (c=1, called at a frame boundary): late acquisition keeps
        // one more frame queued, and early acquisition stays at that depth unless the queue empties.
        // Wait for the GPU, then let the display show what is queued, as at launch.
        if(wasLate&&!lateDrawable&&c!=0&&!drawablePending&&!drawable){
            if(lastSubmitted)[lastSubmitted waitUntilCompleted];
            NSInteger fps=surfaceView&&surfaceView.window?surfaceView.window.screen.maximumFramesPerSecond:0;
            [NSThread sleepForTimeInterval:2.5/(double)(fps>0?fps:60)];
            checkGpuError();
        }
        return 0;
    }
    case 52:if(layer)throw std::runtime_error("Select GPU indexed ICBs before surface creation");gpuIndexedIcb=a!=0;gpuIndexedCommands.clear();return 0;
    case 53:AnnealPassFusion::flush();if(!gpuIndexedIcb)throw std::runtime_error("GPU indexed ICBs are disabled");if(render)throw std::runtime_error("GPU command generation inside render pass");ensureCommand();gpuIndexedCommands.prepare(device,command,(const AnnealGpuIndexedRequest*)a,b);return 0;
    case 56:{
        // Startup: compile what would otherwise compile on first use in the middle of a frame (measured 18 ms).
        prepareSurfaceBlit();if(gpuIndexedIcb)gpuIndexedCommands.prewarm(device);
        // Optional extras: a failure here only means a later first-use compile (which reports its own error), never
        // a failed game start.
        auto optional=[](const char* what,auto&& work){
            @try{try{work();}catch(const std::exception& e){fprintf(stderr,"Anneal prewarm %s failed: %s\n",what,e.what());}}
            @catch(NSException* e){fprintf(stderr,"Anneal prewarm %s failed: %s\n",what,e.reason.UTF8String);}
        };
#if ANNEAL_DEVELOPMENT
        optional("occlusion",[&]{occlusion.initialize(device);});
#endif
        optional("scoped clears",[&]{annealScopedClearPrewarm(device);});
        return 0;}
    case 57:{endPass();ensureCommand();jlong* p=(jlong*)a;if(AnnealPassFusion::bandsTexture(object(p[1])))AnnealPassFusion::materializeBands(device,command);id<MTLTexture> color=object(p[0]),depth=object(p[1]);id<MTLTexture> target=color?:depth;if(!target)throw std::runtime_error("No partial clear target");annealScopedClear(device,command,color,depth,annealClipRect(p[2],p[3],p[4],p[5],target.width,target.height),(simd_float4){(float)dbl(p[6]),(float)dbl(p[7]),(float)dbl(p[8]),(float)dbl(p[9])},dbl(p[10]));return 0;}
    case 84:{
        // RENAME_WRITE(handle, offset, source, length): returns a new retained
        // backing holding the old contents plus the written range. Only valid
        // for shared buffers whose contents are CPU-authoritative (never GPU-written).
        id<MTLBuffer> old=object(a);
        if(!old||b<0||d<0||(NSUInteger)b>old.length||(NSUInteger)d>old.length-(NSUInteger)b)throw std::runtime_error("Buffer rename range");
        if(old.storageMode!=MTLStorageModeShared)throw std::runtime_error("Buffer rename requires shared storage");
        if(d&&!c)throw std::runtime_error("Buffer rename source");
        jlong start=metricStart();
        id<MTLBuffer> fresh=annealTakeBacking(old.length,old.resourceOptions);
        if(b!=0||(NSUInteger)d!=old.length)memcpy(fresh.contents,old.contents,old.length);
        if(d)memcpy((char*)fresh.contents+b,(const void*)c,(size_t)d);
        jlong handle=retainObject(fresh);
        annealEvictTexelViews((uintptr_t)a);
        id<MTLBuffer> released=CFBridgingRelease((void*)a);
        annealRetireBacking(released);
        renamedWrites++;
        metricSpan(start,5,6);
        return handle;
    }
    case 93:{
        AnnealPassFusion::flush();
        // OCCLUSION(request, occluder pipeline): occluder depth, pyramid and cull, encoded before the main pass.
        if(render)throw std::runtime_error("Occlusion inside a render pass");
        if(!a||!b)throw std::runtime_error("Occlusion request");
        AnnealPipeline* p=object(b);
        if(![p.name isEqualToString:@"anneal:pipeline/solid_occluder_depth_v1"]||!p.withDepth)throw std::runtime_error("Occluder pipeline identity");
        ensureCommand();
        occlusion.run(device,command,*(const AnnealOcclusionRequest*)a,p.withDepth,p.depth,p.cull);
        return 0;
    }
    case 100:{   // THERMAL_STATE: NSProcessInfo thermal state (0..3) | low power mode << 8
        NSProcessInfo* info=[NSProcessInfo processInfo];
        return (jlong)info.thermalState|(info.lowPowerModeEnabled?256:0);
    }
    case 94:{
        // Occlusion counters: frames; totals of draws tested/culled, quads tested/culled, occluder draws/quads;
        // the last completed frame's draws tested/culled, quads tested/culled, occluder draws/quads.
        if(!a)return 0;jlong *out=(jlong*)a;
        jlong values[]={(jlong)occlusion.frames.load(),(jlong)occlusion.tested.load(),(jlong)occlusion.culled.load(),
            (jlong)occlusion.testedQuads.load(),(jlong)occlusion.culledQuads.load(),(jlong)occlusion.occluderDraws.load(),(jlong)occlusion.occluderQuads.load(),
            (jlong)occlusion.lastTested.load(),(jlong)occlusion.lastCulled.load(),(jlong)occlusion.lastTestedQuads.load(),(jlong)occlusion.lastCulledQuads.load(),
            (jlong)occlusion.lastOccluderDraws.load(),(jlong)occlusion.lastOccluderQuads.load()};
        std::copy(values,values+13,out);return 13;
    }
    case 91:{
        // Uncapped preview on/off (render thread, between frames). Requires early acquisition.
        if(a&&lateDrawable)throw std::runtime_error("Uncapped preview needs early drawable acquisition");
        uncappedPreview=a!=0;previewSkip=false;previewQueue.reset();
        for(auto& cb:previewInflight)cb=nil;previewSlot=0;
        return 0;
    }
    case 92:{
        if(!a)return 0;jlong *out=(jlong*)a;
        jlong values[]={(jlong)uncappedPreview,(jlong)previewFrames,(jlong)previewPresented,(jlong)previewSkipped,(jlong)previewResets,(jlong)previewQueue.count()};
        std::copy(values,values+6,out);return 6;
    }
    case 86:annealRgssEarlyOut=a!=0;return 0;
    // GPU_ICB_RING(out, capacity): the fixed-depth ring's kAnnealIcbRing* counters. Render thread.
    case 150:if(!a||b<=0)return 0;return (jlong)gpuIndexedCommands.writeStats((int64_t*)a,(size_t)b);
    // GPU_KEEP_WARM_CONFIG(on, auto): fixed-period keep-warm (anneal_gpu_keep_warm.h),
    // Any thread. Returns 1 when applied (0 when kernel/worker startup failed; the native policy then stays off).
    case 170:return gpuKeepWarm.configure(device,a!=0,b!=0);
    // GPU_KEEP_WARM_STATS(out, capacity): lifetime counters in the kWarm* layout; returns how many were written. Any thread.
    case 171:if(!a||b<=0)return 0;return (jlong)gpuKeepWarm.stats((int64_t*)a,(size_t)b);
    // OVERLAP_SERIAL(which): direct_uploads quarantine clock. CPU-only.
    case 151:return a==0?(jlong)(command?commandSerial:lastCommittedSerial):a==1?(jlong)annealCompletedSerial():-1;
    // DEVICE_MEMORY: MTLDevice.currentAllocatedSize (leak_watch's gpu.allocated). CPU-only, any thread: MTLDevice is
    // thread-safe and nothing of the encoder or command buffer is touched.
    case 240:return device?(jlong)device.currentAllocatedSize:-1;
    case 241:{
        std::lock_guard<std::mutex> guard(metricsMutex);
        if(recordingMetrics)return 0;
        if(a==2){
            if(!recordPresentations)return 0;
            currentFrame=b;currentFrameHost=(jlong)(CACurrentMediaTime()*1e9);
            return 1;
        }
        if(a!=0)presentationValues.reserve(14*presentationObserverRows);
        presentationGeneration++;
        presentationValues.clear();presentationBase=0;currentPresentationIndex=SIZE_MAX;
        recordPresentations=a!=0;
        return 1;
    }
    case 280:{
        struct PublishTiming {bool enabled;uint64_t start;~PublishTiming(){liveSections.publishNanos=enabled?uint64_t(cpuNanos())-start:0;}} timing{liveSceneRenderer.cpuTiming,liveSceneRenderer.cpuTiming?uint64_t(cpuNanos()):0};
        if(!a||b<0||b>64||d<0||d>UINT32_MAX)throw std::runtime_error("Native scene batch extent");
        liveSections.frameNow=uint64_t(c);liveSections.fadeMillis=uint64_t(d);liveSections.sampleNanos=uint64_t(e);liveSections.extendedColors=f!=0;
        if(b==0)return 0;
        struct EndBlit {id<MTLBlitCommandEncoder> value;~EndBlit(){[value endEncoding];}};
        bool needsCopies=!liveSections.sparseUpdates;
        if(liveSections.sparseUpdates)for(jlong row=0;row<b;++row){
            const int64_t* values=(const int64_t*)a+row*16;
            if(values[12]==0&&(values[8]>0||values[11]>0)){needsCopies=true;break;}
        }
        EndBlit scope{needsCopies?blit():nil};
        for(jlong row=0;row<b;++row)liveSections.publish(device,scope.value,(const int64_t*)a+row*16);
        return 0;
    }
    case 283:
#if ANNEAL_DEVELOPMENT
        privateArenaPassKind=(int)a;
#endif
        return 0; // Development pass label; opcode retained.
    case 281:
        if(uint64_t(a)>liveSections.epoch){
            liveSceneRenderer.clearWorld();
            liveSections.reset(uint64_t(a));
        }
        return 0; // Resource owners held by earlier command buffers remain alive.
    case 284:return liveSceneRenderer.selector.failed()?1:0; // Read-only picker status.
    case 285:
        // Indirect mesh dispatch is an Apple9 hardware capability, independent of OS version.
        if(a==2)return device&&[device supportsFamily:MTLGPUFamilyApple9]?1:0;
        if(a==0){terrainLiveConfigured=false;liveSceneRenderer.clearWorld();liveSections.clearWorld();return 0;}
        if(a!=1)throw std::runtime_error("Terrain control operation");
        if(!terrainSceneConfigured||!terrainLiveConfigured)return 0;
        if(!device||![device supportsFamily:MTLGPUFamilyApple9])
            throw std::runtime_error("Terrain indirect mesh dispatch is unavailable on this GPU");
        if(!liveSceneRenderer.prepareView)liveSceneRenderer.initialize(device);
        AnnealLivePyramid::prewarm(device);
        return 1;


    case 270:{   // VSYNC_DISPLAY(longs, capacity): built-in, display ID, synchronized. CPU-only.
        NSScreen *screen=surfaceView&&surfaceView.window?surfaceView.window.screen:nil;
        NSNumber *number=screen?screen.deviceDescription[@"NSScreenNumber"]:nil;
        CGDirectDisplayID display=number?(CGDirectDisplayID)number.unsignedIntValue:0;
        jlong values[3]={display&&CGDisplayIsBuiltin(display)?1:0,(jlong)display,
            layer&&!layer.displaySyncEnabled?0:1};
        if(a&&b>0)std::memcpy((void*)a,values,sizeof(jlong)*std::min<size_t>(3,(size_t)b));
        return 0;}
    default:throw std::runtime_error("Unknown Anneal native operation");
    }}catch(const AnnealTerrainFailure& ex){
        env->ThrowNew(env->FindClass("dev/anneal/client/metal/TerrainEncodingException"),ex.what());return 0;
    }catch(const std::exception& ex){env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),ex.what());return 0;}}
}
