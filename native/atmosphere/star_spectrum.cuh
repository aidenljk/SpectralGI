#pragma once
namespace stellar {
#if defined(SPECTRALGI_OPTIX)
static __device__ __noinline__
#else
SG
#endif
SP spectrum(V d,const Wavelengths w) {
    const auto& sky=params.sky;
    SP result=sp(0.f);
    if(!observe(sky.stars,d,0.f,[&](const StarEntry& a,float weight) {
        const float amount=a.radiance.w*weight;
        for(int k=0;k<NW;k++)
            result.v[k]+=amount*graphics::thermal(w.l[k],a.direction.w);
    })) return result;
    return result*(extinction(d)*sky.stars.intensity*through(sky,d));
}
} // namespace stellar
