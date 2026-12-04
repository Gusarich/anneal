#pragma once
#include "anneal_compat.h"
#import <Foundation/Foundation.h>
#import <Metal/Metal.h>
#include <mutex>
#include <atomic>

// Vertex shaders and reference kernels retain conservative arithmetic.
// Render fragments can use the separately cached fast policy.
static NSString* const AnnealArithmeticPolicy=@"safe-precise-no-contract-v1";
static MTLCompileOptions* annealReferenceOptions(){
    MTLCompileOptions* options=[MTLCompileOptions new];
    options.languageVersion=MTLLanguageVersion3_1;
    annealSetMath(options,0,false);
    options.preserveInvariance=YES;
    return options;
}
static std::mutex annealLibraryMutex;
static NSMutableDictionary<NSString*,id<MTLLibrary>>* annealLibraries;
static NSMutableArray<NSString*>* annealLibraryOrder;
static NSUInteger annealLibrarySourceBytes=0;
static std::atomic<uint64_t> annealLibraryHits=0,annealLibraryMisses=0;
static void annealClearLibraries(){
    std::lock_guard<std::mutex> lock(annealLibraryMutex);
    annealLibraries=nil;annealLibraryOrder=nil;annealLibrarySourceBytes=0;
}
// Per-device cache of immutable reference libraries, keyed by policy and source text.
static id<MTLLibrary> annealReferenceLibrary(id<MTLDevice> device,NSString* source,NSError** error,bool fastFragment=false){
    std::lock_guard<std::mutex> lock(annealLibraryMutex);
    if(!annealLibraries){annealLibraries=[NSMutableDictionary new];annealLibraryOrder=[NSMutableArray new];}
    NSString* key=[NSString stringWithFormat:@"%@\n%@",fastFragment?@"fast-fragment-v1":AnnealArithmeticPolicy,source];
    id<MTLLibrary> library=annealLibraries[key];
    if(library){annealLibraryHits++;return library;}
    annealLibraryMisses++;
    NSString* controlled=[(fastFragment?@"#pragma METAL fp contract(on)\n":@"#pragma METAL fp contract(off)\n") stringByAppendingString:source];
    auto options=annealReferenceOptions();
    if(fastFragment){annealSetMath(options,2,true);options.preserveInvariance=NO;}
    library=[device newLibraryWithSource:controlled options:options error:error];
    if(!library)return nil;
    NSUInteger bytes=key.length*sizeof(unichar);
    constexpr NSUInteger limit=64*1024*1024;
    if(bytes<=limit){
        while(annealLibraryOrder.count&&(annealLibraries.count>=256||annealLibrarySourceBytes+bytes>limit)){
            NSString* oldest=annealLibraryOrder.firstObject;
            annealLibrarySourceBytes-=oldest.length*sizeof(unichar);
            [annealLibraries removeObjectForKey:oldest];[annealLibraryOrder removeObjectAtIndex:0];
        }
        annealLibraries[key]=library;[annealLibraryOrder addObject:key];annealLibrarySourceBytes+=bytes;
    }
    return library;
}
