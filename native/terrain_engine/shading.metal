#include <metal_stdlib>
using namespace metal;
constant bool kImprovedFog [[function_constant(0)]];
constant bool kCloudsInFog [[function_constant(1)]];
struct EngineGlobals {packed_int3 camera;float glint;packed_float3 offset;float time;float2 screen;int blur,rgss;};
struct EngineTerrain {float4x4 modelView;int2 textureSize;};
struct EngineFog {float4 color;float environmentalStart,environmentalEnd,renderStart,renderEnd;};
struct Interpolants {float2 uv,du,dv;float4 color;float spherical,cylindrical,visibility;};
float4 nearestOriginal(texture2d<float> atlas,sampler state,float2 uv,float2 pixelSize,float2 du,float2 dv,float2 footprint){
    float2 texel=uv/pixelSize,center=round(texel)-0.5f;
    float2 offset=(((texel-center-0.5f)*pixelSize)/footprint)+0.5f;
    uv=(center+fast::clamp(offset,float2(0),float2(1)))*pixelSize;
    return atlas.sample(state,uv,gradient2d(du,dv));
}
float fogAmount(float distance,float start,float end){if(distance<=start)return 0.0f;if(distance>=end)return 1.0f;return (distance-start)/(end-start);}
float4 shadeOriginal(Interpolants in,float4 color,constant EngineFog& fog,float4 fragPos,float depthDecode,
                     texture2d<float> skyTex,texture2d<float> cloudsTex,texture2d<float> cloudsDepthTex){
    float envVal=fogAmount(in.spherical,fog.environmentalStart,fog.environmentalEnd);
    float rdVal=fogAmount(in.cylindrical,fog.renderStart,fog.renderEnd);
    float envBgVal=smoothstep(0.9f,1.0f,envVal);
    float fogValue=fast::max(envVal,rdVal);
    float bgFogVal=fast::max(envBgVal,rdVal);
    if(bgFogVal>0.0f||in.visibility<1.0f){
        float3 backgroundColor;
        float3 targetColor;
        if(kImprovedFog){
            uint2 px=uint2(fragPos.xy);
            float3 skyColor=skyTex.read(px,0).rgb;
            if(kCloudsInFog){
                float4 cloudColor=cloudsTex.read(px,0);
                float cloudDepth=cloudsDepthTex.read(px,0).r;
                float cloudsBehind=step(cloudDepth,fragPos.z*depthDecode);
                float3 unpremul=cloudColor.rgb/(cloudColor.a>0.0f?cloudColor.a:1.0f);
                backgroundColor=mix(skyColor,unpremul,cloudColor.a*cloudsBehind);
            }else{
                backgroundColor=skyColor;
            }
            targetColor=mix(fog.color.rgb,backgroundColor,bgFogVal);
        }else{
            backgroundColor=fog.color.rgb;
            targetColor=backgroundColor;
        }
        float3 foggedColor=mix(color.rgb,targetColor,fogValue);
        float3 foggedFadedColor=mix(backgroundColor,foggedColor,in.visibility);
        return float4(foggedFadedColor,color.a);
    }
    return float4(mix(color.rgb,fog.color.rgb,fogValue),color.a);
}
