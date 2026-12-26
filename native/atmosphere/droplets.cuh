#pragma once
// Cloud single scattering. Keep the extinction integral in
// texture space and evaluate the phase in the actual ray direction.
// A small corona must not blur to the resolution of the baked dome.
namespace cloudDrops {
struct Angle { int i; float t; };
SG Angle angle(V d,V light,bool ice=false) {
    const V c=cross3(d,light);
    const float a=atan2f(sqrtf(dot3(c,c)),dot3(d,light));
    const float degrees=a*(180.f/PI);
    const float u=clampf(ice?icePosition(degrees):position(degrees),
                         0.f,float(angles-1));
    const int i=min(int(u),angles-2);
    return {i,u-i};
}
SG V rgb(const F4* table,Angle a) {
    return mix3(color3(table[a.i]),color3(table[a.i+1]),a.t);
}
SG float phase(const CloudProfile& profile,Angle a,float nm,bool ice=false) {
    const float u=clampf(ice?iceBand(nm):(nm-360.f)*.2f,0.f,float(wavelengths-1));
    const int l=min(int(u),wavelengths-2);
    const auto* p=profile.phase[l]+a.i;
    const auto* q=profile.phase[l+1]+a.i;
    const float x=p[0]+(p[1]-p[0])*a.t;
    const float y=q[0]+(q[1]-q[0])*a.t;
    return x+(y-x)*(u-l);
}
SG float strength(const CloudOptics& f,LatLong p) {
    if(p.patch) {
        p=rebase(p,f.end-f.first);
        const float* t=f.amplitude;
        return latLongScalar(p,t[p.a],t[p.b],t[p.c],t[p.d]);
    }
    if(p.c<f.first || p.a>=f.end) return 0.f;
    const float* t=f.amplitude;
    const float a=p.a>=f.first?t[p.a-f.first]:0.f;
    const float b=p.a>=f.first?t[p.b-f.first]:0.f;
    const float c=p.c<f.end?t[p.c-f.first]:0.f;
    const float d=p.c<f.end?t[p.d-f.first]:0.f;
    return latLongScalar(p,a,b,c,d);
}
SG V background(const SkyDome& sky,V d) {
    const auto uv=skyUV(sky,d);
    V value=latLongColour(uv,sky.map);
    const auto& f=sky.drops;
    if(f.amplitude) {
        const float scale=strength(f,uv);
        if(scale>0.f) value=value+rgb(f.projected,angle(d,color3(f.projected[angles]),f.ice))*scale;
    }
    return value;
}
} // namespace cloudDrops

namespace atmosphere {
SG CloudLight cloudLookup(const CloudDaylight& f,LatLong p) {
    if(p.patch) {
        p=rebase(p,f.end-f.first);
        const auto a=f.weights[p.a],b=f.weights[p.b],c=f.weights[p.c],d=f.weights[p.d];
        return {latLongScalar(p,a.beam,b.beam,c.beam,d.beam),latLongScalar(p,a.sky,b.sky,c.sky,d.sky)};
    }
    if(p.c<f.first || p.a>=f.end) return {};
    // Both x neighbours lie on the same row, including the seam.
    const int i=p.a-f.first,j=p.b-f.first,k=p.c-f.first,l=p.d-f.first;
    const CloudLight a=i>=0?f.weights[i]:CloudLight{};
    const CloudLight b=i>=0?f.weights[j]:CloudLight{};
    const CloudLight c=p.c<f.end?f.weights[k]:CloudLight{};
    const CloudLight d=p.c<f.end?f.weights[l]:CloudLight{};
    return {latLongScalar(p,a.beam,b.beam,c.beam,d.beam),latLongScalar(p,a.sky,b.sky,c.sky,d.sky)};
}
} // namespace atmosphere
