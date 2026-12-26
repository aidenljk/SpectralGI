#pragma once
// One aperture measure on host and device. The stochastic transport
// samplers and the fixed weather quadrature use different point sets.
#include "shared.h"
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
#define SG_PUPIL static __forceinline__ __device__
#else
#include <cmath>
#define SG_PUPIL static inline
#endif
namespace pupil {
constexpr float PI=3.14159265358979323846f;
struct Point { float x,y; };
SG_PUPIL Point map(const Lens& l,float u,float v) {
    const float r=sqrtf(u);
    float x,y;
    if(l.blades) {
        // One of n equal triangles. Sample the opposite edge uniformly,
        // then sample its area with sqrt(u) in the radial coordinate.
        const float t=v*l.blades, sector=floorf(t);
        const float h=PI/l.blades, a=l.rotation+(2.f*sector+1.f)*h;
        const float q=cosf(h), b=(2.f*(t-sector)-1.f)*sinf(h);
        x=q*cosf(a)-b*sinf(a);
        y=q*sinf(a)+b*cosf(a);
    } else {
        const float phi=2.f*PI*v;
        x=cosf(phi); y=sinf(phi);
    }
    return {l.radiusX*r*x,l.radiusY*r*y};
}

// Equal counts per triangle for a polygon. For the disk use four
// rotations of each point. This centres the aperture exactly and
// keeps both axes equally sharp before optional squeeze.
SG_PUPIL int samples(const Lens& lens) {
    if(!(lens.invFocus>0.f)) return 1;
    const int sectors=lens.blades?lens.blades:4;
    return ((64+sectors-1)/sectors)*sectors;
}
SG_PUPIL Point quadrature(const Lens& lens,int index) {
    if(!(lens.invFocus>0.f)) return {};
    const int sectors=lens.blades?lens.blades:4;
    const int points=samples(lens)/sectors;
    const int j=index/sectors;
    float phase=.5f+.61803398875f*j;
    phase-=floorf(phase);
    if(lens.blades) {
        // An odd coprime stride pairs j and P-1-j with opposite edge
        // coordinates. Their radial squared weights add to one. Scaling
        // the midpoints by P/sqrt(P^2-1) then integrates b^2 exactly.
        int step=int(.61803398875f*points)|1;
        for(;step>1;step-=2) {
            int a=step,b=points;
            while(b) { const int r=a%b; a=b; b=r; }
            if(a==1) break;
        }
        const int k=(step*j+(step-1)/2)%points;
        phase=.5f+(k+.5f-.5f*points)/sqrtf(float(points*points-1));
    }
    return map(lens,(j+.5f)/points,((index%sectors)+phase)/sectors);
}
} // namespace pupil
#undef SG_PUPIL
