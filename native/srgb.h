#pragma once
// sRGB to linear light on [0,1]. Keep the linear segment for dark
// Minecraft textures. Light selection and hit evaluation share this curve.
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
static __forceinline__ __device__
#else
#include <cmath>
static inline
#endif
float srgbToLinear(float x) {
    if(x<=.04045f) return x*(1.f/12.92f);
    const float a=(x+.055f)*(1.f/1.055f);
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
    return exp2f(2.4f*log2f(a));
#else
    return std::pow(a,2.4f);
#endif
}
