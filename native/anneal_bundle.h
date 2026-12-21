#pragma once
#include <cstdlib>
#include <cstring>

// Release values are compiled into the library. Only development builds read
// process overrides while the retained candidates are being measured.
#ifndef ANNEAL_DEVELOPMENT
#define ANNEAL_DEVELOPMENT 1
#endif
static inline const char* annealDiagnosticValue(const char* name){
#if ANNEAL_DEVELOPMENT
    return std::getenv(name);
#else
    (void)name;return nullptr;
#endif
}
static inline bool annealBundleEnabled(){
#if !ANNEAL_DEVELOPMENT
    return true;
#else
    static const bool enabled=[] {const char* value=std::getenv("ANNEAL_NATIVE_BUNDLE");
        return value&&std::strcmp(value,"1")==0;}();
    return enabled;
#endif
}
static inline const char* annealBundleValue(const char* name){
    if(const char* value=annealDiagnosticValue(name))return value;
    if(!annealBundleEnabled())return nullptr;
    struct Entry{const char* name;const char* value;};
    static constexpr Entry defaults[]={
        {"ANNEAL_TERRAIN_SCENE_RENDER","1"},
        {"ANNEAL_TERRAIN_SCENE_SPARSE_UPDATES","1"},
        {"ANNEAL_PASS_FUSION","retain-depth"},
        {"ANNEAL_PASS_FUSION_CLEAR","vertex"},
#if !ANNEAL_DEVELOPMENT
        // Selected player shader policy and conservative depth pyramid.
        {"ANNEAL_GAME_FAST_FRAGMENT","all"},
        {"ANNEAL_TERRAIN_SCENE_PYRAMID_SIMD","1"},
#endif
    };
    for(const auto& item:defaults)if(std::strcmp(name,item.name)==0)return item.value;
    return nullptr;
}
