#pragma once
#include "../lamp_mask.h"

namespace lampImage {
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
#define SG_LAMP_Z __host__ __device__ inline
#else
#define SG_LAMP_Z inline
#endif

// The source pass is one row per launch. The second pass visits the
// sparse table once, after display and before the GL depth test.
constexpr unsigned depthRows=2;
SG_LAMP_Z float torchDepth(unsigned material,float z,float previous) {
    // The stem retains the torch mask but has zero emitted radiance.
    // Never promote a foreground wall, a neighbouring sky pixel, or
    // an unrelated bright material to the depth of a nearby light.
    if((material&255u)!=5u || lamp::mode(material)!=(lamp::Torch|lamp::Cutout)) return previous;
    return z>0.f && z<previous?z:previous;
}
#undef SG_LAMP_Z
} // namespace lampImage
