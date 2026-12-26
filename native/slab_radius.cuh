#pragma once
#include "diffusion.cuh"
#include "slab_radius_data.h"

// Scattered component only, conditional on exiting within one block.
// A shell shares the same profile across its seams, edges and side walls.
// Interpolate the parameters before evaluating both the target and the
// proposal. This keeps the inverse and the density exact between rows.
namespace diffusion {
SG RadiusFit blendRadius(RadiusFit a,RadiusFit b,float u) {
    return {a.scale+(b.scale-a.scale)*u,a.single+(b.single-a.single)*u};
}
SG RadiusFit radiusFit(float row,float nm) {
    const int i=int(row)-1;
    const float v=row-float(i+1);
    const float u=clampf(nm<540.f?(nm-450.f)/90.f:1.f+(nm-540.f)/50.f,0.f,4.f);
    const int j=min(3,int(u));
    const auto a=blendRadius(iceRadii[i][j],iceRadii[i+1][j],v);
    const auto b=blendRadius(iceRadii[i][j+1],iceRadii[i+1][j+1],v);
    return blendRadius(a,b,u-float(j));
}

// U is a normalized, truncated exponential CDF. Mix one draw with the
// maximum of two such draws: F = w U + (1-w) U^2. Density is w.r.t. dr.
SG Radial iceDistribution(float r,RadiusFit fit) {
    const float m=mass(fit.scale);
    const float e=expf(-r/fit.scale),u=sat((1.f-e)/m);
    const float a=(1.f-fit.single)*u;
    return {(fit.single+2.f*a)*e/(fit.scale*m),(fit.single+a)*u};
}
SG float iceRadius(float xi,RadiusFit fit) {
    // Rationalized quadratic inverse, also regular at w=1.
    const float w=fit.single;
    const float u=2.f*xi/(w+sqrtf(w*w+4.f*(1.f-w)*xi));
    return fminf(SUPPORT,-fit.scale*log1pf(-fminf(1.f,u)*mass(fit.scale)));
}
} // namespace diffusion
