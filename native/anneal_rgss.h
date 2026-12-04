#pragma once
#import <Foundation/Foundation.h>
#include <atomic>

// Exact RGSS shortcut for vanilla's terrain fragment shader.
//
// Vanilla's sampleRGSS always takes eight explicit-LOD samples plus one gradient
// sample, then returns mix(nearestColor, rgssColor, blendFactor). MSL defines
// mix(x, y, a) as x + (y - x) * a, so for blendFactor == 0 and finite samples the
// result is exactly nearestColor. Atlas texels are finite, non-negative UNORM
// values, so the sign of zero is preserved too. blendFactor is a smoothstep that
// returns exactly 0 whenever a texel covers at least one screen pixel.
//
// The rewrite returns the same sampleNearest call, with the same arguments, before
// the RGSS loop. Derivatives are computed above the branch, and every sample uses an
// explicit LOD or explicit gradients, so non-uniform control flow cannot change them.
// Sources that do not match the expected text exactly are compiled unchanged.
static bool annealRgssEarlyOut=true;
static std::atomic<uint64_t> annealRgssRewritten{0},annealRgssUnmatched{0};

static NSUInteger annealCountOccurrences(NSString* text,NSString* pattern){
    NSUInteger count=0;
    NSRange search=NSMakeRange(0,text.length);
    while(true){
        NSRange found=[text rangeOfString:pattern options:NSLiteralSearch range:search];
        if(found.location==NSNotFound)return count;
        count++;
        NSUInteger next=found.location+found.length;
        search=NSMakeRange(next,text.length-next);
    }
}

static NSString* annealRewriteRgss(NSString* source){
    if(!annealRgssEarlyOut||[source rangeOfString:@"sampleRGSS("].location==NSNotFound)return source;
    NSString* signature=@"float4 sampleRGSS(texture2d<float> source, sampler sourceSmplr, thread const float2& uv, thread const float2& pixelSize)\n{\n";
    NSString* nearest=@"float4 sampleNearest(texture2d<float> source, sampler sourceSmplr, thread float2& uv, thread const float2& pixelSize, thread const float2& du, thread const float2& dv, thread const float2& texelScreenSize)\n";
    NSString* anchor=@"    float blendFactor = smoothstep(transitionStart, transitionEnd, maxTexelSize);\n";
    NSString* mixLine=@"    return mix(nearestColor, rgssColor, float4(blendFactor));\n";
    if(annealCountOccurrences(source,signature)!=1||annealCountOccurrences(source,nearest)!=1
        ||annealCountOccurrences(source,anchor)!=1||annealCountOccurrences(source,mixLine)!=1){
        annealRgssUnmatched++;
        return source;
    }
    NSRange function=[source rangeOfString:signature options:NSLiteralSearch];
    NSRange line=[source rangeOfString:anchor options:NSLiteralSearch];
    NSRange result=[source rangeOfString:mixLine options:NSLiteralSearch];
    if(line.location<function.location||result.location<line.location){
        annealRgssUnmatched++;
        return source;
    }
    NSString* shortcut=[anchor stringByAppendingString:
        @"    if (blendFactor == 0.0)\n"
         "    {\n"
         "        float2 anneal_nearest_uv = uv;\n"
         "        return sampleNearest(source, sourceSmplr, anneal_nearest_uv, pixelSize, du, dv, texelScreenSize);\n"
         "    }\n"];
    annealRgssRewritten++;
    return [source stringByReplacingCharactersInRange:line withString:shortcut];
}
