#pragma once
#include "shared.h"
#include "live/reconstruction.cuh"
#include "atmosphere/lunar_print.h"

// One kernel argument layout for driver-side launches and CUDA. The host only needs device addresses.
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
using BloomPixel = float4;
using HistoryPixel = ushort4;
#else
using BloomPixel = F4;
using HistoryPixel = unsigned long long;
#endif

// Light look inputs of the display pass.
struct LookArgs {
    float bloom, night, foot;            // strengths (0 = off)
    int adapt;
    F4 balance;                       // display-linear camera gains, before pack grading
    const BloomPixel* bloomSum;              // summed bloom pyramid at half display size (display-relative), or null
    int gw, gh;
    const unsigned* bloomAny;            // != 0: some pixel of this frame is above the bloom threshold
};
struct LunarDisplay {
    lunar::Print region;
    float camera[14];
    LunarDisc disc;
    CloudShadow shadow;
    const F4* key;
    const F4* returns;
    lunar::Print reflected;
};
struct DisplayArgs {
    unsigned long long dlssTex;          // display-size DLSS output (texture object), or 0
    const F4* denoised;                  // classic path (render size == output size)
    const F4* albedo;                    // w: vanilla blend coverage
    unsigned* histogram;                 // EXPOSURE_SLOTS
    const float* exposureState;          // EXPOSURE_STATE_FLOATS
    float manual;                        // > 0: manual exposure
    unsigned* output;                    // RGBA8, bottom-up, premultiplied alpha (composite: ONE, ONE_MINUS_SRC_ALPHA)
    float* outputDepth;                  // optional depth plane after the image
    const float* compositeDepth;         // render-size first-hit view depth
    int width, height, outW, outH;
    LookArgs look;
    float dlssScale;                     // the DLSS output is pre-exposed (radiance x this)
    unsigned long long diffuseTex, specularTex;   // render-size DLSS albedo guides (NGX rows: top down), or 0
    int reflected;                       // 1: meter reflected luminance (SPECTRALGI_METER=reflected, tests)
    int staticFrames;
    const PixelInfo* pixels;
    HistoryPixel* still;                       // stationary display history, premultiplied RGBA16
    TurnResolve turn;
    TerrainFog fog;
    int atmosphere;
    float rolloff;
    int perceptual;
    const F4* precipitation;
    graphics::View shaders;
    reconstruction::Space colorSpace;
    graphics::PostView view;
    const float* waterPath;
    LunarDisplay moon;
};

// The camera block prefix ends at the sun direction (inclusive). Only used
// when a miss is a deterministic lookup, independent of the sampled path.
struct DomeDisplay {
    SkyDome sky;
    const float* depth;
    int width,height,outW,outH;
    float preExposure;
    float manual;
    const float* exposure;
    unsigned long long surface;
    float camera[17];
    MistField mist;
    reconstruction::Space colorSpace;
};
