#pragma once
#include "fresnel_lut.h"

// A submerged solid is a boundary between the incident medium and the
// material, not an air interface with a water coat added above it. Keep
// F0 in air as the source parameter. In particular, a shader can supply a
// coloured F0 and a spectral walk can use its own index for each lane.
namespace immersion {
// Filling pores reduces the contrast at grain boundaries. Use a
// two-flux half-space with K/S'=(1-R)^2/(2R). K stays fixed, the
// pore-dependent part of S' changes. The smooth-grain transport cross
// section in water relative to air is ~0.209 for n=1.50. Porosity here
// is the artist's fraction of scattering exposed to the liquid.
// See tests/native/pore_transport.cpp for an independent ray integral.
constexpr float FilledRatio=.208558f;
SG float saturated(float r,float scattering) {
    // Solve for the new reflectance without a reciprocal at black or
    // cancellation in dark tones. The outside interface is separate.
    const float a=1.f-r, b=2.f*scattering*r;
    return b/(b+a*(a+sqrtf(a*a+2.f*b)));
}
SG V saturated(V dry,unsigned pores) {
    const float s=1.f-((1.f-FilledRatio)/64.f)*pores;
    return vec(saturated(dry.x,s),saturated(dry.y,s),saturated(dry.z,s));
}
struct Response { float F, diffuse; };
SG_OPTICAL Response response(float airF0,float host,float alpha,float nv,float nl,float vh) {
    using namespace boundaryLut;
    const float eta=relative(airF0,host);
    const float a=clampf(alpha,Minimum*Minimum,1.f);
    const float y=yIndex(a),z=zIndex(eta);
    const float x=xIndex(sat(nv),a,eta);
    const float l=nl<0.f?float(Cosines):xIndex(sat(nl),a,eta);
    return {fresnel(vh,eta),lookup(x,y,z)*lookup(l,y,z)};
}
SG float f0(float airF0,float host) {
    const float eta=boundaryLut::relative(airF0,host);
    const float r=(eta-1.f)/(eta+1.f);
    return r*r;
}
// Representative F0 for denoiser inputs, termination and neural-cache
// factorization only. The scattering value never uses a fitted guide.
SG V normal(const Bsdf& m) {
    if(!m.exterior) return m.f0;
    const float n=indexOf(m.exterior,1);
    if(!metalId(m)) return vec(f0(m.f0.x,n),f0(m.f0.y,n),f0(m.f0.z,n));
    if(metalId(m)!=255) return angularMetal(metalId(m),conductorTint(metalId(m),m.f0),1.f,m.exterior);
    const V x=artisticConstants(m.f0.x),y=artisticConstants(m.f0.y),z=artisticConstants(m.f0.z);
    return vec(conductorFresnel(1.f,x.x/n,x.y/n),conductorFresnel(1.f,y.x/n,y.y/n),
               conductorFresnel(1.f,z.x/n,z.y/n));
}
SG V diffuse(const Bsdf& m,float nv,float nl) {
    const float host=indexOf(m.exterior,1);
    const float x=response(m.f0.x,host,m.alpha,nv,nl,1.f).diffuse;
    const V d=foliage::rgb(m,1.f);
    if(m.f0.x==m.f0.y && m.f0.x==m.f0.z) return d*(x/PI);
    return d*vec(x,response(m.f0.y,host,m.alpha,nv,nl,1.f).diffuse,
                         response(m.f0.z,host,m.alpha,nv,nl,1.f).diffuse)*(1.f/PI);
}
} // namespace immersion
