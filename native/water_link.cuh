#pragma once
#include "optics.cuh"

// A finite connection between a point in air and a point in water through
// a horizontal interface. Directions always follow the receiver -> light
// convention. Only the RGB real-time estimator substitutes the mean plane
// for the local wave normal. The reference walk follows actual interfaces.
namespace waterLink {
struct Segment {
    V start,end;
    float spread;         // solid angle at the receiver per area normal to end
    float transmission;   // radiance measure, includes (n_start / n_end)^2
};
SG_OPTICAL Segment solve(V p,V light,float level,float n) {
    const bool wet=p.y<level;
    const float a=(wet?light.y:p.y)-level,b=level-(wet?p.y:light.y);
    const V side=vec(light.x-p.x,0.f,light.z-p.z);
    const float reach=sqrtf(dot3(side,side));
    // t=tan(theta_air), tan(theta_water)=t/r. The horizontal separation
    // a*t+b*t/r is monotone even for a light just above the water.
    // Start below the root using the paraxial ray and the maximum sideways
    // displacement in water. plane() bounds both heights away from zero.
    // A safeguarded Halley step retains the accuracy of the grazing solution
    // when a thin layer of air meets the critical angle. g = b/r and
    // f' = a + z, f'' = -3*z*(n^2-1)*t/r^2 for f(t) = t*(a + g) - reach.
    const float n2=n*n,c=n2-1.f;
    float t=fmaxf(reach/(a+b/n),(reach-b*rsqrtf(c))/a);
    #pragma unroll 1
    for(int i=0,steps=a<b*.02f?10:6;i<steps;++i) {
        const float ir=rsqrtf(n2+c*t*t),g=b*ir,z=g*n2*(ir*ir),d=a+z;
        const float error=fmaf(t,g,fmaf(a,t,-reach));
        if(fabsf(error)<=3.e-7f*t*d) break;
        const float denom=d*d+1.5f*error*z*c*t*(ir*ir);
        t=fmaxf(0.f,t-error*d/fmaxf(.5f*d*d,denom));
    }
    const float r=sqrtf(n2+c*t*t);
    const float ca=rsqrtf(1.f+t*t),cw=ca*r/n;
    const V axis=vec(0.f,wet?1.f:-1.f,0.f);
    const V tangent=side*(ca*t/fmaxf(reach,1.e-12f));
    const V air=tangent+axis*ca,water=tangent*(1.f/n)+axis*cw;
    // dOmega_w / dOmega_a = cos_a / (n^2 * cos_w) = 1/(n*r).
    // When the endpoint is submerged, convert its projected area by
    // cos_a / cos_w instead. Both directions obey etendue reciprocity.
    const float ir=1.f/r,g=b*ir,d=a+g*n2*(ir*ir);
    const float spread=(wet?ir/n:n*ir)/(fmaxf((a+g)*d,1.e-12f)*(1.f+t*t));
    const float rs=(1.f-r)/(1.f+r),rp=(n*n-r)/(n*n+r);
    const float pass=1.f-.5f*(rs*rs+rp*rp);
    return {wet?water:air,wet?air:water,spread,pass*(wet?n*n:1.f/(n*n))};
}
// Do not assume that a low lamp is submerged. A torch in a cave under
// a lake is in air. The emitter records the block touching that face.
SG bool plane(const SurfaceGrid& grid,V p,V target,bool wet,bool submerged,float& level) {
    if(wet==submerged) return false;
    const V low=wet?p:target;
    const int cell=columnAt(grid,low);
    if(cell<0) return false;
    level=grid.columns[cell].water;
    return level>low.y+.0005f && level<(wet?target.y:p.y)-.0005f;
}
} // namespace waterLink
