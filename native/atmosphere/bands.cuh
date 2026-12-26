#pragma once
#include "../optics.cuh"
#include "grid.h"

// Interpolate only atmospheric transfer. Narrow solar lines are applied at
// the actual sampled wavelength, after the smooth transport solve.
namespace atmosphere {
struct Basis { int first; F4 weight; };
SG Basis basis(float nm,int count) {
    const float q=sat((nm-360.f)*(1.f/470.f))*(count-1);
    const int i=min(int(q),count-2);
    const float f=q-i,a=.5f*f*(1.f-f);
    float left=-a*(1.f-f),right=-a*f;
    float u=1.f-f+a*(2.f-3.f*f),v=f+a*(3.f*f-1.f);
    // One-sided slopes at the spectral limits.
    if (i==0) return {0,{u+2.f*left,v-left,right,0.f}};
    if (i==count-2) return {i-2,{0.f,left,u-right,v+2.f*right}};
    return {i-1,{left,u,v,right}};
}
SG float element(F4 x,int i) {
    return i<2?(i?x.y:x.x):(i==2?x.z:x.w);
}
SG float solarSampleAt(const F4* data,int i) {
    return element(data[FLUX+i/4],i%4);
}
SG float extraterrestrial(const F4* data,float nm) {
    const float u=clampf((nm-360.f)*SUBDIVISIONS,0.f,float(FINE-1));
    const int i=min(int(u),FINE-2);
    const float v=solarSampleAt(data,i);
    return v+(solarSampleAt(data,i+1)-v)*(u-i);
}
SG float directTransfer(const F4* data,float nm,bool moon=false) {
    const float u=clampf(nm-360.f,0.f,float(ONE_NM-1));
    const int i=min(int(u),ONE_NM-2);
    const F4* p=data+BEAM+i;
    if(moon) return p[0].w+(p[1].w-p[0].w)*(u-i);
    return p[0].x+(p[1].x-p[0].x)*(u-i);
}
SG float lunarIncident(const F4* data,float nm) {
    const float u=clampf(nm-360.f,0.f,float(ONE_NM-1));
    const int i=min(int(u),ONE_NM-2);
    const F4* p=data+LUNAR_LIGHT+i;
    return p[0].x+(p[1].x-p[0].x)*(u-i);
}
SG float twilightFade(float sunY) { return smooth01((sunY+.153f)*40.f); }
SG float residual(const F4* data,float nm) {
    const float u=clampf(nm-360.f,0.f,float(ONE_NM-1));
    const int i=min(int(u),ONE_NM-2);
    const F4* p=data+BEAM+i;
    return p[0].y+(p[1].y-p[0].y)*(u-i);
}
// Linear interpolation of the middle-lane ozone derivatives. The
// interval spans the same two triples as the cubic radiance stencil.
SG float momentBlend(float nm,int groups,int firstGroup) {
    return sat(((nm-360.f)*((3*groups-1)/470.f)-1.f)*(1.f/3.f)-firstGroup);
}
SG V project(const Group& group,V radiance) {
    return color3(group.response[0])*radiance.x+color3(group.response[1])*radiance.y+
           color3(group.response[2])*radiance.z;
}
SG V projectMoments(const Group& group,F4 radiance) {
    const F4* c=group.response;
    return project(group,color3(radiance))+vec(c[0].w,c[1].w,c[2].w)*radiance.w;
}
SG float aerosol550(float turbidity) { return .0044f*clampf(turbidity-.7f,.3f,12.f); }
} // namespace atmosphere
