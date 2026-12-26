#pragma once
#include "brushed_lut.h"

// A vector in the surface plane points along the brush marks. Its length
// stretches the cross-grain lobe. A world-space definition is unambiguous
// across an atlas seam, a mirrored UV and a reversed transport direction.
namespace brushed {
struct Axes { Frame basis; float x,y; };

SG Axes project(V ns,float alpha,V grain) {
    const V t=grain-ns*dot3(grain,ns);
    const float q=dot3(t,t);
    if(q<1.e-8f) return {};
    const V u=t*rsqrtf(q);
    const float stretch=1.f+2.f*sqrtf(sat(q));
    return {{u,cross3(ns,u),ns},alpha/stretch,fminf(1.f,alpha*stretch)};
}
SG Axes axes(const Bsdf& m) {
#ifdef SG_GRAPHICS
    if(metalId(m) && graphics::active(params.shaders,graphics::Anisotropy)) {
        auto in=graphics::scatterInputs(m,0.f,0.f,0.f);
        in.value=gray(0.f);
        in.albedo=m.f0;
        const V v=graphics::bound(graphics::evaluate(params.shaders,graphics::Anisotropy,in),-1.f,1.f);
        return project(m.ns,m.alpha,v);
    }
#endif
    return {};
}

// The same stretch is used to draw and evaluate a visible normal, for
// both directions of a bidirectional path and for every wavelength.
SG float masking(const Axes& a,V v) {
    const float x=a.x*v.x,y=a.y*v.y;
    return sqrtf(x*x+y*y+v.z*v.z);
}
SG float distribution(const Axes& a,V h) {
    const float x=h.x/a.x,y=h.y/a.y;
    const float q=x*x+y*y+h.z*h.z;
    return 1.f/(PI*a.x*a.y*q*q);
}
SG float azimuth(V v) {
    return atan2f(fabsf(v.y),fabsf(v.x))*(2.f*brushedLut::Phi/PI);
}
// Interpolate in log aspect, which resolves nearly isotropic rough
// finishes much better than uniform steps of the stretch.
struct Slice { float z,w; };
SG Slice slice(const Axes& a) {
    using namespace brushedLut;
    const float b=sat(log2f(a.y/a.x)*.3154648768f)*Aspect;  // log_9(ay/ax)
    const int k=min(int(b),Aspect-1);
    return {sqrtf(a.y)*Wide+(Wide+1)*k,b-k};
}
SG float loss(Slice s,float u,float t) {
    using namespace brushedLut;
    const float lo=lookup(u,t,s.z),hi=lookup(u,t,s.z+Wide+1);
    return lo+(hi-lo)*s.w;
}
SG float directional(Slice s,V v) {
    return loss(s,sqrtf(sat(v.z))*brushedLut::Mu,azimuth(v));
}
// At grazing incidence a polished surface can have a substantial broad
// return. Allocate cosine samples by directional loss, including the
// reverse density of a path reached from a different azimuth.
SG float proposal(const Axes& a,V wo) {
    return clampf(1.f-directional(slice(a),toLocal(a.basis,wo)),.12f,.99f);
}
SG MultiScatter multiple(const Axes& a,V v,V l) {
    const Slice s=slice(a);
    const float lv=directional(s,v),ll=directional(s,l);
    const float avg=fmaxf(loss(s,0.f,brushedLut::Phi+1.f),1.e-8f);
    return {lv*ll*l.z/(PI*avg),avg};
}
} // namespace brushed
