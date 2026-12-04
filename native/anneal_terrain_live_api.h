#pragma once
#import <Metal/Metal.h>
#include <stddef.h>
#include <stdint.h>

// Frame resources passed from the Metal backend to the terrain engine.
struct AnnealTerrainLiveInputs {
    uint32_t version;
    id<MTLCommandBuffer> command;
    id<MTLTexture> color;
    id<MTLTexture> depth;
    id<MTLBuffer> uniforms[4];
    NSUInteger offsets[4];
    id<MTLTexture> textures[2];
    id<MTLSamplerState> samplers[2];
    uint64_t frame;
    MTLScissorRect scissor;
    id<MTLRenderCommandEncoder> encoder; // Current compatible game render pass.
};
