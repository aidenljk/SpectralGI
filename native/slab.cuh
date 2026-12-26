#pragma once
#include "slab_coefficients.cuh"
#include "slab_radius.cuh"
#include "ice_direction.cuh"

namespace diffusion {
// Let U be the rank of the lateral displacement in the normalized
// diffusion distribution. U is uniform. If T is the desired fraction
// on the far side, choosing P(far | U) = T p U^(p-1) integrates to T
// exactly. Its complement is non-negative for 1 <= p <= 1/T.
//
// The conditional mean rank p/(p+1) is T/2 + (1-T) P(r_far > r_near).
// Approximate the latter probability using optical thickness, with a
// reversal for thin forward-scattering ice. When the far exit is more
// compact, apply the same normalized law to the near exit and take its
// complement. See tools/materials/slab-walk.cpp for transport assumptions.
SG float farProbability(SlabCoefficients c,float d,float t,float u) {
    if(t<=0.f || t>=1.f) return t;
    const float g=c.attenuation,s=c.scattering;
    const float tau=(2.f/3.f)*d*(sqrtf(g*g+s*s)+s);
    const float b=7.7f/(1.f+.105f*fminf(6.f,g*d));
    // Fit to 2 Pr(rT > rR) - 1. The short-range term decays within
    // a few transport lengths. It leaves thick-slab diffusion unchanged.
    const float contrast=tau*tau/(tau*tau+b*tau+8.f)-1.12f*expf(-tau);
    const float mass=contrast<0.f?1.f-t:t;
    const float a=fminf(.999999f,fabsf(contrast)*(1.f-mass));
    const float p=fminf(1.f/mass,(1.f+a)/(1.f-a));
    if(p<=1.f) return t;
    const float tail=sat((p*mass)*powf(u,p-1.f));
    return contrast<0.f?1.f-tail:tail;
}

struct Slab {
    float depth;
    unsigned profile;
    bool through;
    float radiusRow{};
    iceDirection::Family family=iceDirection::Legacy;
};
SG float fraction(Slab slab,float nm,float rank) {
    if(!slab.profile) return 1.f;
    const auto c=coefficients(slab.profile,nm);
    const float t=iceDirection::partition(
        farProbability(c,slab.depth,partition(slab.profile,slab.depth,c),rank),slab.family);
    return slab.through?t:1.f-t;
}
SG float response(Slab slab,float nm,float distance,float scale) {
    const auto r=slab.radiusRow?iceDistribution(distance,radiusFit(slab.radiusRow,nm)):distribution(distance,scale);
    return r.pdf*fraction(slab,nm,r.cdf);
}

// Mirroring the entire verified chart through its midplane preserves
// area and commutes with the walk. A displacement may end on another
// tile of the incident plane. Apply the reflection at that exit tile.
SG Slab splitSlab(const Atlas& atlas,unsigned id,End& end,float distance,float xi,float& invPdf,
                  iceDirection::Family family=iceDirection::Legacy) {
    const Face& from=atlas.faces[id-1];
    const Slab lateral{0.f,0u,false,from.radiusRow};
    if(!from.opposite) return lateral;
    const Face& exit=atlas.faces[end.face-1];
    if(exit.normal!=from.normal || !exit.opposite) return lateral;
    const Face& back=atlas.faces[exit.opposite-1];
    const V delta=read3(back.low)-read3(exit.low);
    const V n=normal(from);
    const float depth=-dot3(n,delta);
    const unsigned profile=from.profile&255u;
    // Stratify the rarer exit a little more often. Use one decision
    // for the entire packet and correct every sampled wavelength.
    // A defensive marginal component keeps support where the red
    // and blue profiles assign very different ranks to the same walk.
    const auto c=coefficients(profile,490.f);
    const float marginal=partition(profile,depth,c);
    const float rank=from.radiusRow?iceDistribution(distance,radiusFit(from.radiusRow,490.f)).cdf:
        distribution(distance,wavelengthScale(model(profile).scale,490.f)).cdf;
    const float t=iceDirection::partition(.25f*marginal+.75f*farProbability(c,depth,marginal,rank),family);
    const float p=clampf(.75f*t+.25f*sqrtf(t),1.f/16777216.f,.8f);
    const float q=floorf(16777216.f*p+.5f)*(1.f/16777216.f);
    const bool through=xi<q;
    invPdf/=through?q:1.f-q;
    if(through) {
        end.face=exit.opposite;
        end.p=end.p+delta;
        end.wo=end.wo-n*(2.f*dot3(n,end.wo));
    }
    return {depth,profile,through,from.radiusRow,family};
}
} // namespace diffusion
