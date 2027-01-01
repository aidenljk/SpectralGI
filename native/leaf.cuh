#pragma once
// A two-sided leaf has a diffuse budget D. The atlas maps the reflected
// part (1-t)D. Modulate only the other lobe by measured T/R. Both data
// and modulation are symmetric under path reversal. The lobe choice still
// uses t, so the unchanged forward and reverse PDFs cover both sides.
namespace foliage {
#include "leaf_data.h"
constexpr unsigned Count=sizeof(paired)/sizeof(*paired);
static_assert(Count==5 && sizeof(transmissionRGB)/sizeof(V)==Count);

SG unsigned profile(unsigned material) {
    const unsigned id=((material>>16)&255u)-0xa0u;
    return (material&0xf9ffu)==0x104u && id>0 && id<=Count?id:0u;
}
// The BSDF fits in a cache line. Reserve the unused response values
// 64..223 for five groups with the same low five pigment bits.
SG unsigned char response(unsigned profile,unsigned pigment=0) {
    return static_cast<unsigned char>(profile?((profile+1u)<<5)|pigment:pigment);
}
SG unsigned profile(const Bsdf& m) {
    return m.leaf && m.response>=64 && m.response<=223?(m.response>>5)-1u:0u;
}
SG float ratio(unsigned id,float nm) {
    const float t=clampf(nm-400.f,0.f,430.f);
    const int i=min(429,int(t));
    const unsigned a=paired[id-1][i],b=paired[id-1][i+1];
    const float ar=float(a&65535u),at=float(a>>16);
    const float r=ar+(t-i)*(float(b&65535u)-ar);
    const float v=at+(t-i)*(float(b>>16)-at);
    return v/r;
}
SG float transmit(float d,float t,float factor) {
    // (1-t)*D + t*Dt <= 1 even for a monochromatic white pack,
    // or on the far side of the vegetation red edge where T > R.
    return fminf(d*factor,d+(1.f-d)/fmaxf(1.e-7f,t));
}
// The geometric factors include q or (1-q), the same probabilities
// used by sampleBsdf. Divide them back out to apply the actual flux.
SG_OPTICAL V snowRgb(const Bsdf& m,float nl,unsigned id) {
    const V y=m.diffuse;
    const float S=m.layer.snow(),t=m.layer.leafShare(),q=m.layer.transmission();
    // Eliminate the uncoated RGB using the inverse of snowFilm::proxy.
    // The uncoloured transmitted flux equals t D / (1+S(1-r)).
    const V u=y-(gray(1.f)-y)*S;
    const V a=vec(fmaxf(u.x,0.f),fmaxf(u.y,0.f),fmaxf(u.z,0.f))*(t/(1.f+S*t));
    if(nl>=0.f) return (y-a)*(1.f/(1.f-q));
    if(!id) return a*(1.f/q);
    const V colored=a*transmissionRGB[id-1],limit=gray(1.f)-y+a;
    return vec(fminf(colored.x,limit.x),fminf(colored.y,limit.y),fminf(colored.z,limit.z))*(1.f/q);
}
SG V rgb(const Bsdf& m,float nl) {
    const unsigned id=profile(m);
    if(m.leaf && m.layer.frosted()) return snowRgb(m,nl,id);
    if(!id || nl>=0.f) return m.diffuse;
    const V d=m.diffuse,k=transmissionRGB[id-1];
    const float t=m.layer.transmission();
    return vec(transmit(d.x,t,k.x),transmit(d.y,t,k.y),transmit(d.z,t,k.z));
}
} // namespace foliage
