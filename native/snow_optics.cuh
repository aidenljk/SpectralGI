#pragma once
#include "ice_optics_data.h"

// A thin snow layer above a diffuse backing. Use snow water
// equivalent (mm = kg/m^2), not geometric depth. The two integrated
// coefficients S and K are dimensionless.
namespace snowFilm {
constexpr float IceDensity=917.f, Asymmetry=.85f, Enhancement=1.6f;
constexpr float Transport=.75f*(1.f-Asymmetry)*.5f;

SG iceOptics::Sample ice(float nm) {
    const float x=clampf((nm-360.f)*.1f,0.f,47.f);
    const int i=min(46,int(x));
    const auto a=iceOptics::table[i],b=iceOptics::table[i+1];
    return {a.index+(b.index-a.index)*(x-i),a.absorption+(b.absorption-a.absorption)*(x-i)};
}

// Specific surface area of spheres with the effective optical radius.
SG float area(float microns) { return 3.e6f/(IceDensity*microns); }
SG float scattering(float mass,float microns) { return Transport*mass*area(microns); }
SG float absorption(float mass,float nm) { return (2.f*Enhancement/IceDensity)*mass*ice(nm).absorption; }

// x coth(x) with the removable singularity at zero. The small branch
// also covers most visible wavelengths and needs no transcendental.
SG float transfer(float x2) {
    if(x2<.09f) return 1.f+x2*(1.f/3.f-x2*(1.f/45.f-x2*(2.f/945.f-x2/4725.f)));
    const float x=sqrtf(x2);
    return x+2.f*x/expm1f(2.f*x);
}

// Eliminate the internal fluxes of a two-flux slab. This includes all
// returns from the backing. At K=0 the denominator is 1+S(1-b).
SG float reflected(float b,float S,float K) {
    const float h=transfer(K*(K+2.f*S));
    const float scatter=(1.f-b)*S;
    return sat((b*(h-K)+scatter)/(h+K+scatter));
}
// A thin leaf with reflected and transmitted flux r,t receives every
// internal return. x/sinh(x) = sqrt(h^2-x^2) in the supported range
// (x < 2.13). A photon can only leave through the leaf once.
struct Flux { float r,t; };
SG Flux canopy(float r,float t,float S,float K) {
    const float x2=K*(K+2.f*S),h=transfer(x2);
    const float scatter=(1.f-r)*S,inv=1.f/(h+K+scatter);
    const float through=sqrtf(fmaxf(0.f,h*h-x2));
    return {(r*(h-K)+scatter)*inv,t*through*inv};
}
// Total return for an uncoloured split at K=0. For a leaf t is the
// fraction of the bare diffuse budget allocated to transmission.
SG float proxy(float d,float S,float t=0.f) {
    const float scatter=(1.f-(1.f-t)*d)*S;
    return (d+scatter)/(1.f+scatter);
}
SG float backing(float a,float S,float t=0.f) {
    const float b=(1.f-a)*S;
    return sat((a-b)/fmaxf(1.f-(1.f-t)*b,1.e-6f));
}
} // namespace snowFilm
