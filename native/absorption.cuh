#pragma once
// A positive partition of unity. Constant absorption is preserved exactly,
// and the derivative of a transmitting slab agrees with the RGB material
// under illuminant E. The same coefficient is used at every path length.
namespace absorption {
struct Band { float4 red,green; };
#include "absorption_table.h"
SG float cubic(float4 p,float f) {
    return ((p.x*f+p.y)*f+p.z)*f+p.w;
}
SG float coefficient(V rgb,float nm) {
    const float u=clampf((nm-370.f)*.2f,0.f,74.f);
    const unsigned i=min(73u,unsigned(u));
    const auto& p=absorptionBasis[i];
    const float r=sat(cubic(p.red,u-i));
    const float g=clampf(cubic(p.green,u-i),0.f,1.f-r);
    return fmaxf(0.f,rgb.z+r*(rgb.x-rgb.z)+g*(rgb.y-rgb.z));
}
SG SP spectrum(V rgb,const Wavelengths& w) {
    SP s;
    for(int i=0;i<NW;++i) s.v[i]=coefficient(rgb,w.l[i]);
    return s;
}
} // namespace absorption
