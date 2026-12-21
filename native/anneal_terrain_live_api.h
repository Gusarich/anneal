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
    id<MTLBuffer> uniforms[4]; // 0=Globals, 1=Projection, 2=TerrainUniform, 3=Fog
    NSUInteger offsets[4];
    id<MTLTexture> textures[2]; // 0=Sampler2 (lightmap), 1=Sampler0 (block atlas)
    id<MTLSamplerState> samplers[2];
    id<MTLTexture> skyTexture;
    id<MTLTexture> cloudsTexture;
    id<MTLTexture> cloudsDepthTexture;
    bool improvedFog;
    bool cloudsInFog;
    uint64_t frame;
    MTLScissorRect scissor;
    id<MTLRenderCommandEncoder> encoder; // Current compatible game render pass.
};
