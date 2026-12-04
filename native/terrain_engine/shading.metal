#include <metal_stdlib>
using namespace metal;
struct EngineGlobals {packed_int3 camera;float glint;packed_float3 offset;float time;float2 screen;int blur,rgss;};
struct EngineTerrain {float4x4 modelView;int2 textureSize;};
struct EngineFog {float4 color;float environmentalStart,environmentalEnd,renderStart,renderEnd,skyEnd,cloudsEnd;};
struct Interpolants {float2 uv,du,dv;float4 color;float spherical,cylindrical,visibility;};
float4 nearestOriginal(texture2d<float> atlas,sampler state,float2 uv,float2 pixelSize,float2 du,float2 dv,float2 footprint){
    float2 texel=uv/pixelSize,center=round(texel)-0.5f;
    float2 offset=(((texel-center-0.5f)*pixelSize)/footprint)+0.5f;
    uv=(center+fast::clamp(offset,float2(0),float2(1)))*pixelSize;
    return atlas.sample(state,uv,gradient2d(du,dv));
}
float fogAmount(float distance,float start,float end){if(distance<=start)return 0.0f;if(distance>=end)return 1.0f;return (distance-start)/(end-start);}
float4 shadeOriginal(Interpolants in,float4 sampled,constant EngineFog& fog){
    float4 color=sampled*in.color;color=mix(fog.color*float4(1,1,1,color.w),color,float4(in.visibility));
    float amount=fast::max(fogAmount(in.spherical,fog.environmentalStart,fog.environmentalEnd),fogAmount(in.cylindrical,fog.renderStart,fog.renderEnd));
    return float4(mix(color.xyz,fog.color.xyz,float3(amount*fog.color.w)),color.w);
}
