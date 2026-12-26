#pragma once
// Streaks are deposited outside path history. Sample their incoming
// sources at the particle, using the same spectral code as a camera ray.
#if defined(SG_PRIMARY) || defined(SG_PREPARE)
#include "readout.cuh"
#define OFF (*params.offline)
#include "radiance.cuh"
#undef OFF
#else
#include "light_source.h"
#endif

namespace precipitation {
SG bool spectralReadout() {
#if defined(SG_PRIMARY) || defined(SG_PREPARE)
    return (params.shaders.mask & graphics::ParticleSpectra)!=0;
#else
    return false;
#endif
}

#if defined(SG_PRIMARY) || defined(SG_PREPARE)
// Keep the shift fixed for a moving particle and all points on the pupil.
// A separate stream never resamples the area light or moves the silhouette.
static __device__ __noinline__ V detect(V rgb,V dir,SpectralSource source,EmitterSite site,float floorLight,unsigned key) {
    const auto& program=params.shaders;
    const auto offset=program.mask&graphics::bit(graphics::Wavelength)?program.offset[graphics::Wavelength]:0;
    const auto* cdf=offset?program.words+offset+512:nullptr;
    // Resolve at least one stratum per nm in an offline exposure, even
    // in the half with no importance assigned by a spectral hook.
    const int groups=params.rain.samples>0?(cdf?236:118):8;
    const float shift=float(hash32(key^0xbd76b1a7u)>>8)*(1.f/16777216.f);
    V value=gray(0.f);
    #pragma unroll 1
    for(int j=0;j<groups;++j) {
        Wavelengths w;
        #pragma unroll 1
        for(int i=0;i<NW;++i)
            readout::wavelength(w.l[i],w.pdf[i],(float(j*NW+i)+shift)/float(groups*NW),cdf);
        const SP s=sourceSpectrum(rgb,w,dir,source,site)+sp(floorLight);
        value=value+filmRgb(s,w);
    }
    return value*(1.f/groups);
}
#else
SG V detect(V rgb,V,SpectralSource,EmitterSite,float floorLight,unsigned) { return rgb+gray(floorLight); }
#endif
} // namespace precipitation
