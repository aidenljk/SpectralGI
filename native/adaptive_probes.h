#pragma once
// Compact the *decision evidence*, never the film. One stable member of
// each 1 x (1 << shift) stratum is visited by both techniques, across all
// trials. Changing the member between iterations would count spatial
// contrast as path variance. Strata never cross a 16 x 16 tile. Partial
// strata carry their true pixel count. Image iterations still run every ray.
namespace adaptiveProbes {
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
#define SG_PROBE static __device__ __forceinline__
#else
#define SG_PROBE static inline
#endif

SG_PROBE int rows(int height,int shift) {
    return ((height-1)>>shift)+1;
}
SG_PROBE int span(int y,int height,int shift) {
    const int step=1<<shift;
    const int left=height-(y&-step);
    return left<step?left:step;
}
SG_PROBE int sample(int x,int y,int height,int shift,unsigned seed) {
    if (!shift) return y;
    const int top=(y>>shift)<<shift;
    unsigned key=seed^0xf13da795u^(unsigned(x)*0x91e10da5u)^(unsigned(top)*0xa641fa69u);
    key^=key>>16; key*=0x7feb352du; key^=key>>15; key*=0x846ca68bu; key^=key>>16;
    return top+int(((key>>16)*unsigned(span(y,height,shift)))>>16);
}
SG_PROBE int index(int x,int y,int width,int height,int shift,unsigned seed) {
    return sample(x,y,height,shift,seed)==y?(y>>shift)*width+x:-1;
}
#undef SG_PROBE
}
