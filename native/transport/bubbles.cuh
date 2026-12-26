#pragma once
// Dilute entrained air. Store dP/dq on a coarse grid in the back
// hemisphere and a logarithmic grid under the forward diffraction peak.
// q = sin^2(theta/2), dOmega = 4*pi*dq after averaging in azimuth.
namespace bubble {
#include "bubble_curve.h"
static_assert(count<=513,"Increase the quantile search depth");

SG float cosine(float nm) {
    const float x=clampf((nm-start)/step,0.f,float(wavelengths-1));
    const int k=min(int(x),wavelengths-2);
    return means[k]+(x-k)*(means[k+1]-means[k]);
}

struct Phase {
    int i;
    float t;

    // The common proposal is an envelope of all wavelengths. Its segment
    // masses must agree with the stored float CDF even in the weak tail.
    inline float pdf() const {
        const Knot& a=knots[i];
        const Knot& b=knots[i+1];
        const float slope=(b.cdf-a.cdf)/(b.q-a.q);
        const float p=a.proposal+t*(b.proposal-a.proposal);
        return (slope/(2.f*PI))*p/(a.proposal+b.proposal);
    }
    inline float value(float nm) const {
        const float x=clampf((nm-start)/step,0.f,float(wavelengths-1));
        const int k=min(int(x),wavelengths-2);
        const float* a=knots[i].density;
        const float* b=knots[i+1].density;
        const float l=a[k]+(x-k)*(a[k+1]-a[k]);
        const float r=b[k]+(x-k)*(b[k+1]-b[k]);
        return (l+t*(r-l))/(4.f*PI);
    }
};
SG Phase locate(float q) {
    const int i=q>=knots[join].q ? min(count-2,join+int(256.f*q)-4)
        : q<knots[1].q ? 0 : min(join-1,1+int((30.f+log2f(q))*perOctave));
    const float a=knots[i].q;
    return {i,sat((q-a)/(knots[i+1].q-a))};
}
// Use the same floating-point contraction for the forward phase and
// the reverse PDF. Separate inlined chord evaluations can disagree
// near a steep side lobe in the offline GPU walk.
SG_OPTICAL Phase phase(V in,V out) {
    const V d=in-out;
    return locate(.25f*dot3(d,d));
}
SG_OPTICAL float quantile(float u) {
    int lo=0,hi=count-1;
    #pragma unroll
    for(int k=0;k<9;k++) {
        const int m=(lo+hi)/2;
        if(knots[m].cdf<=u) lo=m;
        else hi=m;
    }
    const Knot& a=knots[lo];
    const Knot& b=knots[lo+1];
    const float area=sat((u-a.cdf)/(b.cdf-a.cdf))*(a.proposal+b.proposal);
    const float root=sqrtf(fmaxf(0.f,a.proposal*a.proposal+(b.proposal-a.proposal)*area));
    return a.q+(b.q-a.q)*(area/(a.proposal+root));
}
SG V sample(V direction,unsigned& seed) {
    const float q=quantile(random01(seed));
    const float r=2.f*sqrtf(fmaxf(0.f,q*(1.f-q)));
    float s,c;
    sincosf(2.f*PI*random01(seed),&s,&c);
    return toWorld(frameOf(direction),vec(r*c,r*s,1.f-2.f*q));
}
} // namespace bubble
