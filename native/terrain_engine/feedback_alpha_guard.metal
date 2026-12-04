// Narrow coverage repair for the measured fast-fragment threshold failure.
// This margin covers measured discrepancies, not a proved all-input error bound.
// Source semantics: Apple MSL 2026-06-04, sections 1.6.3 and 6.6.
namespace FeedbackPrecise {
#pragma METAL fp math_mode(safe)
#pragma METAL fp contract(off)
float4 nearestOriginal(texture2d<float> atlas,sampler state,float2 uv,float2 pixelSize,float2 du,float2 dv,float2 footprint){
    float2 texel=uv/pixelSize,center=round(texel)-0.5f;
    float2 offset=(((texel-center-0.5f)*pixelSize)/footprint)+0.5f;
    uv=(center+fast::clamp(offset,float2(0),float2(1)))*pixelSize;
    return atlas.sample(state,uv,gradient2d(du,dv));
}
float4 filterOriginal(texture2d<float> atlas,sampler state,float2 uv,float2 pixelSize,float2 du,float2 dv,bool rgss){
    float2 footprint=precise::sqrt(du*du+dv*dv);float smallest=fast::min(pixelSize.x,pixelSize.y);
    float blend=smoothstep(smallest,smallest*2.0f,fast::max(footprint.x,footprint.y));
    float4 nearest=nearestOriginal(atlas,state,uv,pixelSize,du,dv,footprint);
    if(!rgss||blend==0.0f)return nearest;
    float a=precise::length(du),b=precise::length(dv),effective=precise::sqrt(fast::min(a,b)*fast::max(a,b));
    float exact=fast::max(0.0f,precise::log2(effective/smallest)),low=floor(exact),high=low+1.0f,fraction=fract(exact);
    const float2 offsets[4]={float2(.125,.375),float2(-.125,-.375),float2(.375,-.125),float2(-.375,.125)};
    float4 l=0,h=0;for(uint i=0;i<4u;i++){float2 sampleUV=uv+offsets[i]*pixelSize;l+=atlas.sample(state,sampleUV,level(low));h+=atlas.sample(state,sampleUV,level(high));}
    l*=0.25f;h*=0.25f;return mix(nearest,mix(l,h,float4(fraction)),float4(blend));
}

float alpha(Interpolants in,texture2d<float> atlas,sampler state,
 constant EngineGlobals& g,constant EngineTerrain& terrain,constant EngineFog& fog){
 float4 color=filterOriginal(atlas,state,in.uv,1.0f/float2(terrain.textureSize),in.du,in.dv,g.rgss==1)*in.color;
 color=mix(fog.color*float4(1,1,1,color.w),color,float4(in.visibility));return color.w;
}
}
float feedbackGuardAlpha(float value,Interpolants in,texture2d<float> atlas,sampler state,
 constant EngineGlobals& g,constant EngineTerrain& terrain,constant EngineFog& fog){
 if(abs(value-0.5f)<=1.0f/1024.0f)return FeedbackPrecise::alpha(in,atlas,state,g,terrain,fog);
 return value;
}
