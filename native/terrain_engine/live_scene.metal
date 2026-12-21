#define ANNEAL_LIVE_SPATIAL_SHIFT 3
#define ANNEAL_LIVE_MESH_QUADS 32
#define ANNEAL_LIVE_CLUSTER_QUADS 32
// A cluster owns at most 32 sequential quads. Immutable geometry remains
// resident until every referencing command buffer completes.
struct LiveJob {ulong vertices,bounds;int4 origin;uint4 span;};

struct LiveView {float4x4 vp;float4 camera;float4 planes[7];};
using LiveRGB=half3;
struct LiveVertex {float4 position[[position]];float2 uv;LiveRGB colorRGB;float colorAlpha;float spherical,cylindrical,visibility;
};
void liveSetColor(thread LiveVertex& out,float4 color){out.colorRGB=LiveRGB(color.rgb);out.colorAlpha=color.a;
}
float4 liveGetColor(LiveVertex in){return float4(float3(in.colorRGB),in.colorAlpha);}
struct LivePrimitive {uint unused;};
float3 livePosition(device const uint* v,uint corner){return as_type<float3>(uint3(v[corner*8u],v[corner*8u+1u],v[corner*8u+2u]));}

// Preserve vanilla 26.4.1 light-map sampling (/ 255.0f) and its FP32 result.
float4 liveLight(texture2d<float> light,sampler state,uint lm){
 float2 uv=float2(lm&255u,(lm>>8u)&255u)/255.0f;
 return light.sample(state,fast::clamp(uv+0.03125f,float2(0.03125f),float2(0.96875f)),level(0));
}

kernel void live_prepare_view(constant float4x4& projection[[buffer(1)]],constant EngineTerrain& terrain[[buffer(2)]],device LiveView& out[[buffer(7)]]){
 out.vp=projection*terrain.modelView;
 float4 r0=float4(out.vp[0].x,out.vp[1].x,out.vp[2].x,out.vp[3].x);
 float4 r1=float4(out.vp[0].y,out.vp[1].y,out.vp[2].y,out.vp[3].y);
 float4 r2=float4(out.vp[0].z,out.vp[1].z,out.vp[2].z,out.vp[3].z);
 float4 r3=float4(out.vp[0].w,out.vp[1].w,out.vp[2].w,out.vp[3].w);
 out.planes[0]=r3+r0;out.planes[1]=r3-r0;out.planes[2]=r3+r1;
 out.planes[3]=r3-r1;out.planes[4]=r2;out.planes[5]=r3-r2;out.planes[6]=r3;

 float3 a=terrain.modelView[0].xyz,b=terrain.modelView[1].xyz,c=terrain.modelView[2].xyz,t=terrain.modelView[3].xyz;
 float determinant=dot(a,cross(b,c));
 out.camera=float4(float3(-dot(cross(b,c),t),-dot(cross(c,a),t),-dot(cross(a,b),t))/determinant,1);
}
// Deliberately retain the compute entry's arithmetic. The standalone
// producer/barrier/consumer diagnostic compares all 48 output components.
[[object]] void live_prepare_view_object(constant float4x4& projection[[buffer(1)]],constant EngineTerrain& terrain[[buffer(2)]],device LiveView& out[[buffer(7)]],mesh_grid_properties grid){
 out.vp=projection*terrain.modelView;
 float4 r0=float4(out.vp[0].x,out.vp[1].x,out.vp[2].x,out.vp[3].x);
 float4 r1=float4(out.vp[0].y,out.vp[1].y,out.vp[2].y,out.vp[3].y);
 float4 r2=float4(out.vp[0].z,out.vp[1].z,out.vp[2].z,out.vp[3].z);
 float4 r3=float4(out.vp[0].w,out.vp[1].w,out.vp[2].w,out.vp[3].w);
 out.planes[0]=r3+r0;out.planes[1]=r3-r0;out.planes[2]=r3+r1;
 out.planes[3]=r3-r1;out.planes[4]=r2;out.planes[5]=r3-r2;out.planes[6]=r3;

 float3 a=terrain.modelView[0].xyz,b=terrain.modelView[1].xyz,c=terrain.modelView[2].xyz,t=terrain.modelView[3].xyz;
 float determinant=dot(a,cross(b,c));
 out.camera=float4(float3(-dot(cross(b,c),t),-dot(cross(c,a),t),-dot(cross(a,b),t))/determinant,1);
 grid.set_threadgroups_per_grid(uint3(0));
}
struct LiveViewEmptyVertex {float4 position [[position]];};
struct LiveViewEmptyPrimitive {uint unused;};
using LiveViewEmptyMesh=mesh<LiveViewEmptyVertex,LiveViewEmptyPrimitive,3,1,topology::triangle>;
[[mesh]] void live_view_empty_mesh(LiveViewEmptyMesh output){output.set_primitive_count(0);}

bool liveInView(float3 lo,float3 hi,constant LiveView& view){
 float3 center=(lo+hi)*0.5f,extent=(hi-lo)*0.5f;
 float4 rowW=view.planes[6];
 float maximumW=abs(dot(rowW.xyz,center)+rowW.w)+dot(abs(rowW.xyz),extent);
 float clipEpsilon=1e-5f*max(1.0f,maximumW);
 for(uint plane=0u;plane<6u;plane++){
  float4 p=view.planes[plane];
  float distance=dot(p.xyz,center)+p.w,radius=dot(abs(p.xyz),extent);
  float magnitude=dot(abs(p.xyz),abs(center)+extent)+abs(p.w);
  // Accept uncertain boundaries: this is a broad phase, never a visibility oracle.
  float epsilon=clipEpsilon+1e-4f+8.0f*1.1920928955078125e-7f*magnitude;
  if(distance+radius < -epsilon)return false;
 }
 return true;
}

// One immutable bounding box for 32 consecutive cluster jobs. Built only at
// scene publication, with every model's actual bounds. No visibility history.
struct LiveObjectBounds {float4 lo,hi;int4 origin;};
kernel void live_build_object_bounds(device const LiveJob* jobs[[buffer(0)]],
 constant uint& totalJobs[[buffer(9)]],device LiveObjectBounds* out[[buffer(15)]],
 uint lane[[thread_index_in_threadgroup]],uint3 group[[threadgroup_position_in_grid]]){
 uint first=group.x*32u;if(first>=totalJobs)return;
 int4 origin=jobs[first].origin;
 float3 lo=INFINITY,hi=-INFINITY;
 uint i=first+lane;
 if(i<totalJobs){
  LiveJob job=jobs[i];device const float4* b=reinterpret_cast<device const float4*>(job.bounds);
  float3 delta=float3(job.origin.xyz-origin.xyz);
  lo=b[0].xyz+delta;hi=b[1].xyz+delta;
 }
 lo=simd_min(lo);hi=simd_max(hi);
 if(lane==0u)out[group.x]=LiveObjectBounds{float4(lo-1e-3f,0),float4(hi+1e-3f,0),origin};
}
bool liveObjectInView(uint group,uint lane,device const LiveObjectBounds* broad,
 constant EngineGlobals& g,constant LiveView& view){
 bool keep=true;
 if(lane==0u){
  LiveObjectBounds b=broad[group];
  float3 offset=float3(b.origin.xyz-int3(g.camera))+float3(g.offset);
  keep=liveInView(b.lo.xyz+offset,b.hi.xyz+offset,view);
 }
 keep=simd_broadcast_first(uint(keep))!=0u;
 return keep;
}

// The output is a small list of object-group IDs, not per-quad geometry.
// All lanes participate in SIMD allocation, including invalid tail lanes.
kernel void live_cull_object_groups(device const LiveObjectBounds* bounds[[buffer(15)]],
 constant uint& totalJobs[[buffer(9)]],constant EngineGlobals& g[[buffer(2)]],
 constant LiveView& view[[buffer(7)]],constant uint4& params[[buffer(10)]],
 texture2d<float,access::read> pyramid[[texture(0)]],device atomic_uint* output[[buffer(19)]],
 uint id[[thread_position_in_grid]],uint lane[[thread_index_in_simdgroup]]){
 bool keep=false;
 if(id<(totalJobs+31u)/32u){
  LiveObjectBounds b=bounds[id];
  float3 offset=float3(b.origin.xyz-int3(g.camera))+float3(g.offset);
  float3 lo=b.lo.xyz+offset,hi=b.hi.xyz+offset;
  keep=liveInView(lo,hi,view)&&!anneal_occlusion_hidden(lo,hi,view.vp,params,0u,pyramid);
 }
 uint offset=simd_prefix_exclusive_sum(uint(keep)),count=simd_sum(uint(keep)),base=0u;
 if(lane==0u&&count)base=atomic_fetch_add_explicit(output,count,memory_order_relaxed);
 base=simd_broadcast_first(base);
 if(keep)atomic_store_explicit(output+4u+base+offset,id,memory_order_relaxed);
}

// Spatial metadata is built when a section revision is published.

uint livePackedCount(LiveJob j){
 return reinterpret_cast<device const uint4*>(j.bounds)[2].z;
}
uint livePackedQuad(LiveJob j,uint q){
 return q;
}
bool livePackedFacing(LiveJob j,float3 camera){
 device const float4* b=reinterpret_cast<device const float4*>(j.bounds);
 uint d=reinterpret_cast<device const uint4*>(j.bounds)[2].w;
 if(d<6u){uint axis=d/2u;return (d&1u)?camera[axis]<=b[1][axis]+1e-4f:camera[axis]>=b[0][axis]-1e-4f;}
 return true;
}

// Preserve the four RGSS sample positions in each of two mip levels.
// Only LOD arithmetic is simplified. CUTOUT retains the precise alpha guard.
float4 liveRewrittenFilter(texture2d<float> atlas,sampler state,float2 uv,float2 pixelSize,float2 du,float2 dv,bool rgss){
 float2 footprint=sqrt(du*du+dv*dv);float smallest=min(pixelSize.x,pixelSize.y);
 float blend=smoothstep(smallest,smallest*2.0f,max(footprint.x,footprint.y));
 if(!rgss||blend==0.0f)return nearestOriginal(atlas,state,uv,pixelSize,du,dv,footprint);
 // A full RGSS blend has no nearest contribution. Do not launch a ninth texture
 // lookup or its coordinate reconstruction for those pixels.
 float lod;
 // sqrt(length(du)*length(dv)) = (dot(du,du)*dot(dv,dv))^(1/4).
 // Same filter and sample offsets; last-bit LOD rounding can differ.
 lod=max(0.0f,0.25f*log2(dot(du,du)*dot(dv,dv))-log2(smallest));
 const float2 offsets[4]={float2(.125,.375),float2(-.125,-.375),float2(.375,-.125),float2(-.375,.125)};
 float4 filtered=0;
 float low=floor(lod),high=low+1.0f,fraction=fract(lod);float4 l=0,h=0;
 for(uint i=0;i<4u;i++){float2 at=uv+offsets[i]*pixelSize;l+=atlas.sample(state,at,level(low));h+=atlas.sample(state,at,level(high));}
 filtered=mix(l*0.25f,h*0.25f,float4(fraction));
 if(blend==1.0f)return filtered;
 float4 nearest=nearestOriginal(atlas,state,uv,pixelSize,du,dv,footprint);
 return mix(nearest,filtered,float4(blend));
}
float4 liveFilter(texture2d<float> atlas,sampler state,float2 uv,float2 pixelSize,float2 du,float2 dv,bool rgss){
 return liveRewrittenFilter(atlas,state,uv,pixelSize,du,dv,rgss);
}
using LiveTerrainColor=float4;
LiveTerrainColor liveTerrainResult(float4 color,LiveVertex in){return color;}
fragment LiveTerrainColor live_solid(LiveVertex in[[stage_in]],constant EngineGlobals& g[[buffer(0)]],constant EngineTerrain& terrain[[buffer(2)]],constant EngineFog& fog[[buffer(3)]],constant float& depthDecode[[buffer(4)]],texture2d<float> atlas[[texture(5)]],sampler state[[sampler(5)]],texture2d<float> skyTex[[texture(6)]],texture2d<float> cloudsTex[[texture(7)]],texture2d<float> cloudsDepthTex[[texture(8)]]){
 float2 du=dfdx(in.uv),dv=dfdy(in.uv);
 Interpolants a={in.uv,du,dv,liveGetColor(in),in.spherical,in.cylindrical,in.visibility};
 float4 color=liveFilter(atlas,state,in.uv,1.0f/float2(terrain.textureSize),du,dv,g.rgss==1)*a.color;
 return liveTerrainResult(shadeOriginal(a,color,fog,in.position,depthDecode,skyTex,cloudsTex,cloudsDepthTex),in);
}
fragment LiveTerrainColor live_cutout(LiveVertex in[[stage_in]],constant EngineGlobals& g[[buffer(0)]],constant EngineTerrain& terrain[[buffer(2)]],constant EngineFog& fog[[buffer(3)]],constant float& depthDecode[[buffer(4)]],texture2d<float> atlas[[texture(5)]],sampler state[[sampler(5)]],texture2d<float> skyTex[[texture(6)]],texture2d<float> cloudsTex[[texture(7)]],texture2d<float> cloudsDepthTex[[texture(8)]]){
 // Derivatives are evaluated before any early rejection, including helper lanes.
 float2 cutoutDu=dfdx(in.uv),cutoutDv=dfdy(in.uv);
 Interpolants a={in.uv,cutoutDu,cutoutDv,liveGetColor(in),in.spherical,in.cylindrical,in.visibility};
 float4 color=liveFilter(atlas,state,in.uv,1.0f/float2(terrain.textureSize),cutoutDu,cutoutDv,g.rgss==1)*a.color;
#ifdef ANNEAL_LIVE_FAST_FRAGMENT
 if(feedbackGuardAlpha(color.a,a,atlas,state,g,terrain,fog)<0.5f)discard_fragment();
#else
 if(color.a<0.5f)discard_fragment();
#endif
 return liveTerrainResult(shadeOriginal(a,color,fog,in.position,depthDecode,skyTex,cloudsTex,cloudsDepthTex),in);
}

// One SIMD lane tests one bounds record. A workgroup packs up to 32 jobs.
constant uint LIVE_MESH_QUADS=ANNEAL_LIVE_MESH_QUADS;
using LivePackedMesh=metal::mesh<LiveVertex,LivePrimitive,LIVE_MESH_QUADS*4u,LIVE_MESH_QUADS*2u,topology::triangle>;
struct LivePackedPayload {uint count,records;uint jobs[32],ends[32];
};

[[object]] void live_packed_object(object_data LivePackedPayload& payload[[payload]],mesh_grid_properties grid,uint lane[[thread_index_in_threadgroup]],uint3 group[[threadgroup_position_in_grid]],
 device const LiveJob* jobs[[buffer(0)]],constant EngineGlobals& g[[buffer(2)]],constant LiveView& view[[buffer(7)]],constant uint& totalJobs[[buffer(9)]],constant uint4& frame[[buffer(8)]],device const LiveObjectBounds* broad[[buffer(15)]]){
 if(!liveObjectInView(group.x,lane,broad,g,view)){if(lane==0u)grid.set_threadgroups_per_grid(uint3(0,1,1));return;}
 uint i=group.x*32u+lane;uint n=0u;
 if(i<totalJobs){LiveJob j=jobs[i];device const float4* bounds=reinterpret_cast<device const float4*>(j.bounds);float3 offset=float3(j.origin.xyz-int3(g.camera))+float3(g.offset);
  if(livePackedCount(j)&&livePackedFacing(j,view.camera.xyz-offset)&&liveInView(bounds[0].xyz+offset,bounds[1].xyz+offset,view))n=livePackedCount(j);
 }
 uint at=simd_prefix_exclusive_sum(n),count=simd_sum(n),record=simd_prefix_exclusive_sum(uint(n!=0u)),records=simd_sum(uint(n!=0u));
 if(n){payload.jobs[record]=i;payload.ends[record]=at+n;
 }
 if(lane==0u){payload.count=count;payload.records=records;
  grid.set_threadgroups_per_grid(uint3((count+LIVE_MESH_QUADS-1u)/LIVE_MESH_QUADS,1,1));
 }
}

[[object]] void live_packed_hierarchy_object(object_data LivePackedPayload& payload[[payload]],mesh_grid_properties grid,uint lane[[thread_index_in_threadgroup]],uint3 group[[threadgroup_position_in_grid]],
 device const LiveJob* jobs[[buffer(0)]],constant EngineGlobals& g[[buffer(2)]],constant LiveView& view[[buffer(7)]],constant uint& totalJobs[[buffer(9)]],constant uint4& frame[[buffer(8)]],constant uint4& params[[buffer(10)]],texture2d<float,access::read> pyramid[[texture(0)]],device const LiveObjectBounds* broad[[buffer(15)]],device uint* denseHistory[[buffer(16)]],device const uint* priorGroups[[buffer(17)]],device atomic_uint* nextGroups[[buffer(18)]],device const uint* survivorGroups[[buffer(19)]],constant uint2& historyStamps[[buffer(20)]]){
 uint phaseIndex=frame.w&255u,groupId=group.x;
 bool nextVisible=false;
 if(phaseIndex==1u)groupId=priorGroups[group.x];
 if(phaseIndex==2u)groupId=survivorGroups[group.x];
 if(!liveObjectInView(groupId,lane,broad,g,view)){
  if(lane==0u)grid.set_threadgroups_per_grid(uint3(0,1,1));return;
 }

 uint i=groupId*32u+lane;uint n=0u;
 if(i<totalJobs){LiveJob j=jobs[i];device const float4* bounds=reinterpret_cast<device const float4*>(j.bounds);float3 offset=float3(j.origin.xyz-int3(g.camera))+float3(g.offset);
  bool inView=livePackedCount(j)&&livePackedFacing(j,view.camera.xyz-offset)&&liveInView(bounds[0].xyz+offset,bounds[1].xyz+offset,view);
   device uint* history=denseHistory+i*2u;
  uint phase=frame.w&255u;
  if(phase==1u){
   bool prior=historyStamps.y!=0u&&history[0]==historyStamps.y;
   inView=inView&&prior;}
  else {
   // The previous list contains exactly every group with a set history bit.
   // With the same current camera, this is exactly phase one's draw decision.
   bool first=historyStamps.y!=0u&&history[0]==historyStamps.y;
   // Phase one already drew "first". Re-test it only to seed the next frame:
   // stale visibility is a hint, never permission to omit current geometry.
   bool visibleNow=inView&&!anneal_occlusion_hidden(bounds[0].xyz+offset-1e-4f,bounds[1].xyz+offset+1e-4f,view.vp,params,0u,pyramid);
   nextVisible=visibleNow;
   history[0]=visibleNow?historyStamps.x:0u;
   inView=visibleNow&&!first;
  }
  if(inView)n=livePackedCount(j);
 }
 bool keepGroup=simd_any(nextVisible);
 if(phaseIndex==2u&&keepGroup&&lane==0u){
  // One record per object group, bounded by the original dispatch count.
  uint at=atomic_fetch_add_explicit(nextGroups,1u,memory_order_relaxed);
  atomic_store_explicit(nextGroups+4u+at,groupId,memory_order_relaxed);
 }
 uint at=simd_prefix_exclusive_sum(n),count=simd_sum(n),record=simd_prefix_exclusive_sum(uint(n!=0u)),records=simd_sum(uint(n!=0u));
 if(n){payload.jobs[record]=i;payload.ends[record]=at+n;
 }
 if(lane==0u){payload.count=count;payload.records=records;
  grid.set_threadgroups_per_grid(uint3((count+LIVE_MESH_QUADS-1u)/LIVE_MESH_QUADS,1,1));
 }
}
[[mesh]] void live_packed_mesh(LivePackedMesh output,const object_data LivePackedPayload& payload[[payload]],uint lane[[thread_index_in_threadgroup]],uint3 group[[threadgroup_position_in_grid]],
 device const LiveJob* jobs[[buffer(0)]],constant EngineGlobals& g[[buffer(2)]],constant LiveView& view[[buffer(7)]],constant uint4& frame[[buffer(8)]],texture2d<float> light[[texture(4)]],sampler state[[sampler(4)]]
){
 uint quad=lane/4u,c=lane&3u;
 uint base=group.x*LIVE_MESH_QUADS,count=min(LIVE_MESH_QUADS,payload.count-base);
 if(lane==0u)output.set_primitive_count(count*2u);uint jobId=0u,localQuad=0u;
 if(c==0u&&quad<count){
  uint at=base+quad,lo=0u,hi=payload.records;while(lo<hi){uint m=(lo+hi)/2u;if(payload.ends[m]<=at)lo=m+1u;else hi=m;}
  jobId=payload.jobs[lo];localQuad=at-(lo?payload.ends[lo-1u]:0u);
 }
 jobId=simd_shuffle(jobId,(lane&31u)&~3u);localQuad=simd_shuffle(localQuad,(lane&31u)&~3u);if(quad>=count)return;
 LiveJob job=jobs[jobId];uint pageQuad=0u;if(c==0u)pageQuad=livePackedQuad(job,localQuad);pageQuad=simd_shuffle(pageQuad,(lane&31u)&~3u);
 device const uint* v=reinterpret_cast<device const uint*>(job.vertices)+pageQuad*32u;
 float3 p=(livePosition(v,c)+float3(job.origin.xyz-int3(g.camera)))+float3(g.offset);
 LiveVertex out;out.position=view.vp*float4(p,1);out.position.y=-out.position.y;
 out.uv=as_type<float2>(uint2(v[c*8u+4u],v[c*8u+5u]));
 uint colorPacked=v[c*8u+3u],lmB=v[c*8u+6u],cornerPacked=v[c*8u+7u];
 float4 faceColor=float4(colorPacked&255u,(colorPacked>>8u)&255u,(colorPacked>>16u)&255u,(colorPacked>>24u)&255u)/255.0f;
 float brightness=float((lmB>>16u)&255u)/255.0f;
 float4 cornerColor=float4(cornerPacked&255u,(cornerPacked>>8u)&255u,(cornerPacked>>16u)&255u,(cornerPacked>>24u)&255u)/255.0f;
 liveSetColor(out,float4(faceColor.yzw*brightness,faceColor.x)*cornerColor*liveLight(light,state,lmB&0xFFFFu));
 out.spherical=length(p);out.cylindrical=fast::max(length(p.xz),abs(p.y));uint elapsed=frame.x-job.span.z;
 float visibility=frame.y==0u||elapsed>=frame.y?1.0f:float(elapsed)/float(frame.y);
 out.visibility=mix(1.0f,visibility,fast::clamp((out.spherical-16.0f)/16.0f,0.0f,1.0f));
 output.set_vertex(lane,out);
 const uint split[6]={0u,1u,2u,2u,3u,0u};output.set_index(quad*6u+c,quad*4u+split[c]);
 if(c<2u){output.set_index(quad*6u+4u+c,quad*4u+split[4u+c]);output.set_primitive(quad*2u+c,LivePrimitive{0u});}
}

// Built once per immutable section revision. GPU counting buckets partition by
// Eight-block cells and exact axis facing. Bounds cover the actual geometry.
// Face indices are reordered, never approximated; non-axis models use bucket 6.
constant uint LIVE_CLUSTER_QUADS=ANNEAL_LIVE_CLUSTER_QUADS;
constant uint LIVE_SPATIAL_DIM=16u>>ANNEAL_LIVE_SPATIAL_SHIFT;
constant uint LIVE_SPATIAL_BUCKETS=7u*LIVE_SPATIAL_DIM*LIVE_SPATIAL_DIM*LIVE_SPATIAL_DIM;
struct LiveSpatialJob {ulong vertices,bounds,faces;uint quads,capacity,bakedQuads,extendedColors;};
struct LiveSpatialBounds {float4 lo,hi;uint4 metadata,history;};
inline float3 liveUnpackBasePos(int packed){
 return float3((packed&0xFF)-7,((packed>>8)&0xFF)-7,((packed>>16)&0xFF)-7)/15.0f;
}
inline void liveDecodeQuadPositions(device const uint* raw,uint quads,uint bakedQuads,uint q,thread float3 p[4]){
 device const uint* face=raw+q*8u;
 float3 base=liveUnpackBasePos(int(face[0]));
 uint bIdx=min(face[5],bakedQuads-1u);
 device const uint* baked=raw+quads*8u+bIdx*32u;
 for(uint c=0u;c<4u;c++){
  device const uint* bc=baked+c*8u;
  p[c]=base+as_type<float3>(uint3(bc[0],bc[1],bc[2]));
 }
}
uint liveSpatialBucket(device const uint* raw,uint quads,uint bakedQuads,uint q){
 float3 p[4];
 liveDecodeQuadPositions(raw,quads,bakedQuads,q,p);
 float3 n0=cross(p[1]-p[0],p[2]-p[0]),n1=cross(p[3]-p[2],p[0]-p[2]);uint direction=6u;
 for(uint axis=0u;axis<3u;axis++){
  uint a=(axis+1u)%3u,b=(axis+2u)%3u;
  if(n0[a]==0.0f&&n0[b]==0.0f&&n1[a]==0.0f&&n1[b]==0.0f&&((n0[axis]>0.0f&&n1[axis]>0.0f)||(n0[axis]<0.0f&&n1[axis]<0.0f))){
   direction=axis*2u+uint(n0[axis]<0.0f);break;
  }
 }
 int3 cell=clamp(int3(floor((p[0]+p[1]+p[2]+p[3])*(1.0f/float(4u<<ANNEAL_LIVE_SPATIAL_SHIFT)))),int3(0),int3(LIVE_SPATIAL_DIM-1u));
 return uint(cell.x+int(LIVE_SPATIAL_DIM)*cell.y+int(LIVE_SPATIAL_DIM*LIVE_SPATIAL_DIM)*cell.z)*7u+direction;
}
kernel void live_build_spatial(device const LiveSpatialJob* jobs[[buffer(0)]],uint lane[[thread_index_in_threadgroup]],uint3 group[[threadgroup_position_in_grid]]){
 LiveSpatialJob job=jobs[group.x];device const uint* raw=reinterpret_cast<device const uint*>(job.vertices);
 device uint* faces=reinterpret_cast<device uint*>(job.faces);device LiveSpatialBounds* bounds=reinterpret_cast<device LiveSpatialBounds*>(job.bounds);
 threadgroup atomic_uint counts[LIVE_SPATIAL_BUCKETS],cursor[LIVE_SPATIAL_BUCKETS];threadgroup uint starts[LIVE_SPATIAL_BUCKETS],clusterStarts[LIVE_SPATIAL_BUCKETS],totalClusters;
 for(uint b=lane;b<LIVE_SPATIAL_BUCKETS;b+=256u){atomic_store_explicit(counts+b,0u,memory_order_relaxed);atomic_store_explicit(cursor+b,0u,memory_order_relaxed);}
 for(uint c=lane;c<job.capacity;c+=256u){bounds[c].lo=float4(0);bounds[c].hi=float4(0);bounds[c].metadata=uint4(0,0,0,6);bounds[c].history=uint4(0);}
 threadgroup_barrier(mem_flags::mem_threadgroup);
 for(uint q=lane;q<job.quads;q+=256u){uint b=liveSpatialBucket(raw,job.quads,job.bakedQuads,q);atomic_fetch_add_explicit(counts+b,1u,memory_order_relaxed);}
 threadgroup_barrier(mem_flags::mem_threadgroup);
 if(lane==0u){uint face=0u,cluster=0u;for(uint b=0u;b<LIVE_SPATIAL_BUCKETS;b++){uint n=atomic_load_explicit(counts+b,memory_order_relaxed);starts[b]=face;clusterStarts[b]=cluster;face+=n;cluster+=(n+LIVE_CLUSTER_QUADS-1u)/LIVE_CLUSTER_QUADS;}totalClusters=cluster;}
 threadgroup_barrier(mem_flags::mem_threadgroup);
 for(uint q=lane;q<job.quads;q+=256u){uint b=liveSpatialBucket(raw,job.quads,job.bakedQuads,q);uint at=atomic_fetch_add_explicit(cursor+b,1u,memory_order_relaxed);faces[starts[b]+at]=q;}
 threadgroup_barrier(mem_flags::mem_threadgroup|mem_flags::mem_device);
 for(uint b=lane;b<LIVE_SPATIAL_BUCKETS;b+=256u){
  uint n=atomic_load_explicit(counts+b,memory_order_relaxed),start=starts[b],cluster=clusterStarts[b];
  for(uint base=0u;base<n;base+=LIVE_CLUSTER_QUADS){uint count=min(LIVE_CLUSTER_QUADS,n-base);float3 lo=INFINITY,hi=-INFINITY;
   for(uint i=0u;i<count;i++){float3 p[4];liveDecodeQuadPositions(raw,job.quads,job.bakedQuads,faces[start+base+i],p);for(uint c=0u;c<4u;c++){lo=min(lo,p[c]);hi=max(hi,p[c]);}}
   uint index=cluster+base/LIVE_CLUSTER_QUADS;
   bounds[index].lo=float4(lo,0);bounds[index].hi=float4(hi,0);bounds[index].metadata=uint4(as_type<uint2>(job.faces+ulong(start+base)*4ul),count,b%7u);bounds[index].history=uint4(0);
  }
 }
 threadgroup_barrier(mem_flags::mem_device|mem_flags::mem_threadgroup);
 if(lane==0u){
 bounds[0].history.w=totalClusters;
}

 threadgroup_barrier(mem_flags::mem_device|mem_flags::mem_threadgroup);
 ulong offset=(ulong(job.quads)*4ul+15ul)&~15ul;
 device uint* ordered=reinterpret_cast<device uint*>(job.faces+offset);
 for(uint dstQ=lane;dstQ<job.quads;dstQ+=256u){
  uint srcQ=faces[dstQ];
  device const uint* face=raw+srcQ*8u;
  float3 base=liveUnpackBasePos(int(face[0]));
  uint faceColorPacked=job.extendedColors!=0u?face[1]:((face[1]&0xFFFFFF00u)|0xFFu);
  uint brightnessPacked=face[2];
  uint light01=face[3],light23=face[4];
  uint bIdx=min(face[5],job.bakedQuads-1u);
  device const uint* baked=raw+job.quads*8u+bIdx*32u;
  device uint* dst=ordered+dstQ*32u;
  for(uint c=0u;c<4u;c++){
   device const uint* bc=baked+c*8u;
   float3 pos=base+as_type<float3>(uint3(bc[0],bc[1],bc[2]));
   uint3 posBits=as_type<uint3>(pos);
   uint b_c=(brightnessPacked>>(8u*c))&0xFFu;
   uint lightWord=(c>=2u)?light23:light01;
   uint light_c=(lightWord>>(16u*(c&1u)))&0xFFFFu;
   dst[c*8u+0u]=posBits.x;
   dst[c*8u+1u]=posBits.y;
   dst[c*8u+2u]=posBits.z;
   dst[c*8u+3u]=faceColorPacked;
   dst[c*8u+4u]=bc[3];
   dst[c*8u+5u]=bc[4];
   dst[c*8u+6u]=light_c|(b_c<<16u);
   dst[c*8u+7u]=job.extendedColors!=0u?bc[5]:0xFFFFFFFFu;
  }
 }
}

// Rebuilt only on section publication, never every stable frame.
// The GPU generates the exact populated directory length and mesh dispatch.
kernel void live_reset_mesh_arguments(device uint* args[[buffer(10)]]){args[0]=0u;args[1]=args[2]=1u;args[3]=0u;}
// Prefixes only rebuilt when the source changes or the camera crosses a section.
// All SIMD lanes carry the same running total. Output order follows the input pages.
kernel void live_order_directory(device LiveJob* pages[[buffer(0)]],constant uint& pageCount[[buffer(8)]],device uint* args[[buffer(10)]],uint lane[[thread_index_in_threadgroup]]){
 uint total=0u;
 for(uint base=0u;base<pageCount;base+=32u){
  uint index=base+lane,n=0u;
  if(index<pageCount)n=reinterpret_cast<device const LiveSpatialBounds*>(pages[index].bounds)[0].history.w;
  uint offset=simd_prefix_exclusive_sum(n);
  if(index<pageCount)pages[index].span.w=total+offset;
  total+=simd_sum(n);
 }
 if(lane==0u){args[0]=(total+31u)/32u;args[1]=args[2]=1u;args[3]=total;}
}
kernel void live_build_directory(device LiveJob* pages[[buffer(0)]],device LiveJob* output[[buffer(9)]],device atomic_uint* args[[buffer(10)]],
 uint lane[[thread_index_in_threadgroup]],uint3 group[[threadgroup_position_in_grid]]){
 LiveJob page=pages[group.x];device const LiveSpatialBounds* bounds=reinterpret_cast<device const LiveSpatialBounds*>(page.bounds);
 uint count=bounds[0].history.w,base=0u;
 base=page.span.w;
 for(uint c=lane;c<count;c+=32u){
  LiveJob j=page;j.bounds+=ulong(c)*64ul;
  ulong faceBase=page.vertices-((ulong(page.span.x)*4ul+15ul)&~15ul);
  ulong firstFace=as_type<ulong>(bounds[c].metadata.xy);
  j.vertices=page.vertices+((firstFace-faceBase)/4ul)*128ul;
  j.span.x=c;j.span.y=32u;output[base+c]=j;
 }
}
kernel void live_finalize_mesh_arguments(device uint* args[[buffer(10)]]){args[0]=(args[3]+31u)/32u;}
