#pragma once
#include "sheen_energy.cuh"

// Upright pile. S = diag(1,1,a²) in the shading frame. A microflake
// normal is two-sided, so the ellipsoid has no horizon clamp. The
// depth integral is analytic for a uniform slab. See docs/materials.md.
namespace sheen {
SG float width(float alpha) { return .13f+.24f*sqrtf(sat(alpha)); }
SG float projected(float a,float mu) { return sqrtf(1.f-(1.f-a*a)*(mu*mu)); }
SG float quarterD(float a,float nh) {
    const float d=a*a+(1.f-a*a)*nh*nh;
    return (.25f/PI)*a*a*a/(d*d);
}
SG float proposal(float a,float nv,float albedo) {
    // Sampling hint only. Keep both the base and the pile in support
    // even for near-black dye and for a user-supplied spectrum.
    const float e=a/(a+3.5f*nv);
    return clampf(e/(e+albedo+nv+.01f),.04f,.86f);
}
// A projected ellipsoid can be sampled as a cosine hemisphere around
// L^T wo, then stretching the normal with L (S = L L^T). The sum of
// the unit view vector and a uniform point on the sphere has the
// required cosine distribution. No rejection and no extra random draws.
SG V sample(float a,V wo,float u,float v) {
    const V view=unit(vec(wo.x,wo.y,a*wo.z));
    const float z=2.f*v-1.f,r=sqrtf(sat(1.f-z*z));
    float s,c;
    sincosf(2.f*PI*u,&s,&c);
    const V sum=view+vec(c*r,s*r,z);
    return unit(vec(sum.x,sum.y,a*sum.z));
}

struct Factors {
    float specular,base,v,l,mean;
};
SG_OPTICAL Factors factors(float alpha,float nv,float nl,float D,float transmittance) {
    const float a=width(alpha);
    const float K=nl*projected(a,nv)+nv*projected(a,nl);
    const float visibility=1.f-expf(-Depth*K/fmaxf(nv*nl,1.e-12f));
    const float l=nl*transmittance;
    return {D*visibility*l/fmaxf(K,1.e-12f),l*(1.f/PI),
            directional(a,nv),directional(a,nl),average(a)};
}
struct Return {
    float specular,diffuse;
};
// A short dyed path and a neutral component from the fibre exterior.
// The single-scatter albedo is bounded at each wavelength. Any
// remaining flux reaches a diffuse backing, where repeated returns
// between the backing and the pile form a geometric series.
SG float tint(float rho,float f0) {
    const float neutral=sqrtf(sat(f0));
    return neutral+(1.f-neutral)*sqrtf(sat(rho));
}
SG Return response(const Factors& f,float rho,float f0) {
    const float t=tint(rho,f0);
    const float pigment=rho*(1.f-t*f.v)*(1.f-t*f.l)/(1.f-rho*t*f.mean);
    return {f.specular*t,f.base*pigment};
}
SG V undercoat(const Bsdf& m,float nv) {
    const float a=width(m.alpha),v=directional(a,nv),mean=average(a);
    auto value=[&](float rho,float f0) {
        const float t=tint(rho,f0);
        return rho*(1.f-t*v)*(1.f-t*mean)/(1.f-rho*t*mean);
    };
    const float film=m.coat?filmTransmission(m,nv,.65f):1.f;
    return vec(value(m.diffuse.x,m.f0.x),value(m.diffuse.y,m.f0.y),value(m.diffuse.z,m.f0.z))*(film/PI);
}
} // namespace sheen
