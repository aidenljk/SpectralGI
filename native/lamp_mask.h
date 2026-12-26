#pragma once

// Kind 5, excluding uniform emitters. Atlas modes are independent of
// the radiance scale. LabPBR alpha takes priority over either fallback.
namespace lamp {
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
#define SG_LAMP __host__ __device__ inline
#else
#define SG_LAMP inline
#endif
constexpr unsigned Cutout=1, Authored=2, Uniform=4, Torch=8;
SG_LAMP unsigned mode(unsigned material) {
    const unsigned bits=material>>16;
    return bits&Uniform ? Uniform : bits&(Cutout|Authored|Torch);
}
SG_LAMP float threshold(unsigned mode) { return mode&Torch?.64f:.55f; }
SG_LAMP float mask(float peak,unsigned mode,unsigned alpha) {
    if(mode&Authored) return alpha<255?alpha*(1.f/254.f):0.f;
    if(!(mode&Cutout)) return 1.f;
    // A pale side of a wooden handle can reach 159/255. Keep it
    // reflective even next to the coloured core of a dim soul torch.
    const float t=(peak-threshold(mode))*(mode&Torch?1.f/.16f:1.f/.30f);
    return t<=0.f?0.f:t>=1.f?1.f:t*t*(3.f-2.f*t);
}
#undef SG_LAMP
} // namespace lamp