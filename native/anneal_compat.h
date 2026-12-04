// Shader math policy for the macOS 15 minimum.
#pragma once
#import <Metal/Metal.h>

static inline void annealSetMath(MTLCompileOptions* o,int mode,bool fastFunctions){
    o.mathMode=mode==0?MTLMathModeSafe:mode==1?MTLMathModeRelaxed:MTLMathModeFast;
    o.mathFloatingPointFunctions=fastFunctions?MTLMathFloatingPointFunctionsFast:MTLMathFloatingPointFunctionsPrecise;
}
