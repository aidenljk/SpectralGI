#pragma once
#include "solar_footprint.cuh"

// A vertical sheet is usually many wavelengths across even from a nearby
// rock. Resolving a single Snell root misses most of the light. Instead
// project the covariance of the free-falling ripples through Snell's law.
// This is a proposal only. All visibility, dispersion, coverage and
// Fresnel tests still use the path's actual hit on the geometry.
namespace sunlight {
namespace sheet {

// The distribution in the tangent plane has unit variance per component,
// p(q) = 1 / (pi (1+q/2)^3) for squared radius q. Its continuous tail
// also covers unresolved glints displaced by short waves and dispersion.
SG V sample(const Disk& d,unsigned& seed) {
    const float q=2.f*(rsqrtf(1.f-random01(seed))-1.f);
    float s,c;
    sincosf(2.f*PI*random01(seed),&s,&c);
    return unit(d.center+(d.u*c+d.v*s)*sqrtf(fmaxf(0.f,q)));
}
SG float density(const Disk& d,V wi) {
    const float z=dot3(wi,d.center);
    if(z<=0.f) return 0.f;
    const V a=cross3(d.center,wi);
    const float x=dot3(a,d.v)*d.inverse, y=-dot3(a,d.u)*d.inverse;
    const float k=z/(z*z+.5f*(x*x+y*y));
    return fabsf(d.inverse)*(k*k*k)/PI;
}

// A small tilt b changes the transmitted direction eta L + gamma N by
// gamma (b - N eta (L.b)/Ct). Both columns lie in the tangent plane.
SG V tilt(V axis,V light,V normal,float etaOverCos) {
    return axis-normal*(etaOverCos*dot3(light,axis));
}
SG bool predict(Disk& d,const Cascade& c,V p,const SurfaceGrid& grid,V light,float eta) {
    const bool x=cascade::alongX(c);
    const float sign=cascade::sign(c);
    const V n=x?vec(sign,0,0):vec(0,0,sign);
    const float ci=dot3(n,light);
    if(ci<.015f) return false;
    const float gap=-cascade::outward(c,p,grid);
    if(gap<0.f || gap>FALL_RANGE) return false;
    const float ct=sqrtf(fmaxf(0.f,1.f-eta*eta*(1.f-ci*ci))),g=ct-eta*ci;
    if(!(ct>.12f && g>.02f)) return false;
    const V flat=light*eta+n*g;
    const V hit=p+flat*(gap/ct);
    const float drop=c.crest-hit.y, u=cascade::across(c,hit,grid);
    const float margin=.08f+.18f*gap;
    if(drop<-.06f || hit.y<c.pool-margin || u<c.start-margin || u>c.end+margin) return false;

    // Cholesky factor of the slope covariance of the five sinusoids.
    // E[du^2] = sum((2 pi k_i a_i)^2 / 2). The vertical slope shrinks
    // with fall speed. The last 0.003 radians cover the finite source.
    const float scale=g*(.58f+.48f*smooth01(drop))*1.16f;
    const float y=scale/cascade::speed(drop);
    const V across=tilt(x?vec(0,0,1):vec(1,0,0),light,n,eta/ct);
    const V vertical=tilt(vec(0,1,0),light,n,eta/ct);
    const V du=across*(.17344f*scale+.003f)+vertical*(.03695f*y);
    const V dv=vertical*(.28331f*y+.003f);
    const float det=dot3(flat,cross3(du,dv));
    if(!(fabsf(det)>1.e-8f)) return false;
    d={flat,du,dv,1.f/det};
    return true;
}
SG bool find(Disk& d,V p,V light,float eta,const WaveField& f) {
    const auto r=cascade::range(p,f);
    for(unsigned i=r.first;i<r.last;++i)
        if(predict(d,f.falls.sheets[i],p,f.surface,light,eta)) return true;
    return false;
}
} // namespace sheet
} // namespace sunlight
