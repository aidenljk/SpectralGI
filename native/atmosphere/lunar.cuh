#pragma once
// The original profile uses orthographic disc coordinates. All paths retain
// the cone's uniform solid-angle density, including the unlit portion.
namespace lunar {
SG float aperture(float om) { return om>0.f?om:MOON_1MC; }
SG float lookup(const float* values,float x,float y) {
    constexpr int n=MOON_SIDE;
    const float u=clampf((x+1.f)*(.5f*n)-.5f,0.f,float(n-1));
    const float v=clampf((y+1.f)*(.5f*n)-.5f,0.f,float(n-1));
    const int i=min(int(u),n-2),j=min(int(v),n-2);
    const float* a=values+i+j*n;
    const float p=a[0]+(a[1]-a[0])*(u-i),q=a[n]+(a[n+1]-a[n])*(u-i);
    return p+(q-p)*(v-j);
}
#if defined(SPECTRALGI_OPTIX)
static __device__ __noinline__
#else
SG
#endif
float profile(const LunarDisc& disc,V d) {
    const V delta=d-color3(disc.axis);
    // Equal area for a resized disc: the squared texture radius is
    // (1-cos(theta)) / (1-cos(thetaMax)). A uniform solid angle then
    // integrates any phase to the same total incident flux. Preserve
    // the old orthographic mapping in existing resumable films.
    const float scale=disc.axis.w>0.f?disc.axis.w*(2.f-.5f*dot3(delta,delta)):MOON_1MC*(2.f-MOON_1MC);
    const V p=delta*rsqrtf(scale);
    return lookup(disc.values,dot3(p,color3(disc.east)),dot3(p,color3(disc.north)));
}
SG bool occulted(const LunarDisc& disc,V d) {
    if(!disc.values) return false;
    const V delta=d-color3(disc.axis);
    return dot3(delta,delta)<=2.f*aperture(disc.axis.w);
}
} // namespace lunar
