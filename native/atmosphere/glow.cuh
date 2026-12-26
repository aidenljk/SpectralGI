#pragma once
// The angular field is baked only on the upper hemisphere. Its RGB
// projection drives the light proposal and guides. Indirect and film
// paths evaluate the spectrum at the actual wavelength.
namespace airglow {
SG V load(const GlowWeights& p) { return vec(p.x,p.y,p.z); }
SG V latLongGlow(LatLong uv,const GlowWeights* p) {
    const V a=mix3(load(p[uv.a]),load(p[uv.b]),uv.x);
    const V b=mix3(load(p[uv.c]),load(p[uv.d]),uv.x);
    return mix3(a,b,uv.y);
}
SG V weights(const SkyDome& sky,LatLong uv) {
    const auto* p=sky.glow+GLOW_HEADER;
    const int n=sky.width*(sky.height/2);
    if(uv.patch) return latLongGlow(rebase(uv,n),p);
    if(uv.a>=n) return gray(0.f);
    const V a=mix3(load(p[uv.a]),load(p[uv.b]),uv.x);
    const V b=uv.c<n?mix3(load(p[uv.c]),load(p[uv.d]),uv.x):gray(0.f);
    return mix3(a,b,uv.y);
}
SG V proxy(const SkyDome& sky,V w) {
    const auto* p=sky.glow;
    return load(p[0])*w.x+load(p[1])*w.y+load(p[2])*w.z;
}
SG V display(const SkyDome& sky,V w,V base) {
    const auto* p=sky.glow+3;
    const V c=base+load(p[0])*w.x+load(p[1])*w.y+load(p[2])*w.z;
    return vec(fmaxf(0.f,c.x),fmaxf(0.f,c.y),fmaxf(0.f,c.z));
}
} // namespace airglow
