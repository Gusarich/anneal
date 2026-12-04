#pragma once
#import <Foundation/Foundation.h>
#import <CoreGraphics/CoreGraphics.h>
#include <cmath>
#include <cstdint>
#include <limits>
#include <stdexcept>

struct AnnealOwnedWindowList {
    CFArrayRef value;
    explicit AnnealOwnedWindowList(CFArrayRef value) noexcept:value(value){}
    AnnealOwnedWindowList(const AnnealOwnedWindowList&)=delete;
    AnnealOwnedWindowList& operator=(const AnnealOwnedWindowList&)=delete;
    ~AnnealOwnedWindowList() noexcept{if(value)CFRelease(value);}
};

inline void annealRequireOverlay(bool valid,const char* error){if(!valid)throw std::runtime_error(error);}
inline bool annealOverlayNumber(id value){return value&&[value isKindOfClass:[NSNumber class]]&&CFGetTypeID((__bridge CFTypeRef)value)==CFNumberGetTypeID();}
inline NSDictionary* annealOverlayDictionary(CFTypeRef value){
    annealRequireOverlay(value&&CFGetTypeID(value)==CFDictionaryGetTypeID(),"Window query returned invalid metadata");
    return (__bridge NSDictionary*)value;
}
inline CGRect annealOverlayBounds(id value){
    annealRequireOverlay(value&&[value isKindOfClass:[NSDictionary class]],"Window query returned missing bounds");
    CGRect bounds=CGRectNull;
    annealRequireOverlay(CGRectMakeWithDictionaryRepresentation((__bridge CFDictionaryRef)value,&bounds)
        &&std::isfinite(bounds.origin.x)&&std::isfinite(bounds.origin.y)
        &&std::isfinite(bounds.size.width)&&std::isfinite(bounds.size.height)
        &&bounds.size.width>0&&bounds.size.height>0
        &&std::isfinite(CGRectGetMaxX(bounds))&&std::isfinite(CGRectGetMaxY(bounds)),"Window query returned invalid bounds");
    return bounds;
}
inline void annealOverlayArray(CFArrayRef array){
    annealRequireOverlay(array&&CFGetTypeID(array)==CFArrayGetTypeID(),"Window query is unavailable");
}
inline CGRect annealGameWindowBounds(std::uint32_t number,CFArrayRef own){
    annealRequireOverlay(number>0,"Game window identity is unavailable");
    annealOverlayArray(own);
    CGRect game=CGRectNull;bool found=false;
    for(CFIndex i=0;i<CFArrayGetCount(own);++i){
        NSDictionary* entry=annealOverlayDictionary(CFArrayGetValueAtIndex(own,i));
        id candidate=entry[(__bridge NSString*)kCGWindowNumber];
        annealRequireOverlay(annealOverlayNumber(candidate),"Window query returned an invalid window identity");
        double identity=[candidate doubleValue];
        annealRequireOverlay(std::isfinite(identity)&&identity>=1&&identity<=std::numeric_limits<std::uint32_t>::max()
            &&std::trunc(identity)==identity,"Window query returned an invalid window identity");
        if(static_cast<std::uint32_t>(identity)!=number)continue;
        annealRequireOverlay(!found,"Game window identity is ambiguous");
        game=annealOverlayBounds(entry[(__bridge NSString*)kCGWindowBounds]);found=true;
    }
    annealRequireOverlay(found,"Game window bounds are unavailable");
    return game;
}
inline NSArray* annealOverlappingWindows(CGRect game,CFArrayRef above){
    annealOverlayArray(above);
    NSMutableArray* result=[NSMutableArray new];
    for(CFIndex i=0;i<CFArrayGetCount(above);++i){
        NSDictionary* entry=annealOverlayDictionary(CFArrayGetValueAtIndex(above,i));
        id alphaValue=entry[(__bridge NSString*)kCGWindowAlpha];
        annealRequireOverlay(annealOverlayNumber(alphaValue),"Window query returned missing alpha");
        double alpha=[alphaValue doubleValue];
        annealRequireOverlay(std::isfinite(alpha)&&alpha>=0&&alpha<=1,"Window query returned invalid alpha");
        if(alpha==0)continue;
        CGRect bounds=annealOverlayBounds(entry[(__bridge NSString*)kCGWindowBounds]);
        if(!CGRectIntersectsRect(bounds,game))continue;
        id owner=entry[(__bridge NSString*)kCGWindowOwnerName];
        id pidValue=entry[(__bridge NSString*)kCGWindowOwnerPID];
        id layerValue=entry[(__bridge NSString*)kCGWindowLayer];
        annealRequireOverlay(owner&&[owner isKindOfClass:[NSString class]]&&[(NSString*)owner length]>0,"Window query returned missing owner");
        annealRequireOverlay(annealOverlayNumber(pidValue)&&annealOverlayNumber(layerValue),"Window query returned invalid owner metadata");
        double pid=[pidValue doubleValue],layer=[layerValue doubleValue];
        annealRequireOverlay(std::isfinite(pid)&&pid>=1&&pid<=std::numeric_limits<std::int32_t>::max()&&std::trunc(pid)==pid
            &&std::isfinite(layer)&&layer>=std::numeric_limits<std::int32_t>::min()&&layer<=std::numeric_limits<std::int32_t>::max()
            &&std::trunc(layer)==layer,"Window query returned invalid owner metadata");
        [result addObject:@{@"owner":owner,@"pid":pidValue,@"layer":layerValue,
            @"bounds":NSStringFromRect(NSRectFromCGRect(bounds)),@"alpha":alphaValue}];
    }
    return result;
}
