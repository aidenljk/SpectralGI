#pragma once

// Diffusion below a rough dielectric interface. The two chart endpoints
// need not have the same roughness, F0 or pigment. See docs/materials.md.
namespace subsurface {
constexpr float Travel = .75f;

// All wavelengths use the same surface / volume proposal. Score the full
// specular lobe at the original vertex, together with the local part of
// the substrate. Travel cannot be one, even on a fully scattering tile.
SG float local(Bsdf& m,float amount) {
    m.layer=SurfaceLayer::localPigment(1.f-amount);
    return 1.f/(1.f-Travel*amount);
}

// A tilted normal map and the geometric chart share the same energy.
// Keep the entire local GGX response. Cap the spatial transmittance at
// both endpoints, leaving the original (larger) normalization intact.
struct Tilt { float cosine, minimum; };
SG Tilt receiver(V ns,V ng,V w,float g,float a,bool film=false) {
    const float s=sat(dot3(ns,w));
    if(s<=1e-4f || s==g) return {}; // same fallback as makeBsdf
    const float d=.5f*g-s*dot3(ns,ng);
    if(d<=0.f) return {s,0.f};
    // The ideal reflection is below the geometric horizon by 2d.
    // Any usable reflector must have GGX slope > d. Bound that VNDF
    // tail, including the positive projected slope term at grazing.
    // Use a common upper bound on wet GGX widths at either endpoint.
    if(film) a=fmaxf(a,.011f+.225f*a);
    const float d2=d*d,a2=a*a;
    const float tail=(2.f/PI)*a2/(d*fmaxf(s,.5f*(s+a)));
    return {s,fmaxf(0.f,d2/(d2+a2)-tail)};
}

// The existing film pair K=(1-c)+c*T(gx)*T(gy) is bounded by
// 1-c*F(gx). Tighten that bound independently at both endpoints.
// Divide only when the denominator is strictly larger and positive.
SG float filmGate(const Bsdf& m,float g,Tilt tilt,float eta) {
    if(tilt.cosine<=0.f || tilt.cosine>=g) return 1.f;
    const float c=filmCoverage(m);
    const float above=1.f-c*boundaryLut::fresnel(sat(g),eta);
    const float reflection=fminf(boundaryLut::fresnel(tilt.cosine,eta),1.f-tilt.minimum);
    const float cap=1.f-c*reflection;
    return cap<above?cap/above:1.f;
}
SG float transmit(float x,float a,float eta,float y,float z,float root,Tilt tilt) {
    using namespace boundaryLut;
    const float t=lookup(x,y,z)*root;
    if(tilt.cosine<=0.f || tilt.minimum>=t) return t;
    const float mapped=lookup(xIndex(tilt.cosine,a,eta),y,z)*root;
    return fminf(t,fmaxf(mapped,tilt.minimum));
}

// The table's directional entry is T_x(v)/sqrt(t_x), the final entry
// sqrt(t_x), with t the cosine-weighted mean. Split the two endpoints
// so only the outgoing direction is needed at every light connection.
// max(t_x,t_y) in the denominator gives a reciprocal, passive pair even
// when a resource pack changes F0 or roughness along a continuous chart.
SG_OPTICAL float entry(float fx,float ax,float nv,float fy,float ay,float host,Tilt tilt={}) {
    using namespace boundaryLut;
    const float a=clampf(ax,Minimum*Minimum,1.f);
    const float eta=relative(fx,host),y=yIndex(a),z=zIndex(eta);
    const float root=lookup(float(Cosines),y,z);
    const float t=transmit(xIndex(sat(nv),a,eta),a,eta,y,z,root,tilt);
    float other=root;
    if(fx!=fy || ax!=ay)
        other=lookup(float(Cosines),yIndex(clampf(ay,Minimum*Minimum,1.f)),zIndex(relative(fy,host)));
    const float high=fmaxf(root,other);
    return t/(high*high);
}

SG float exit(float f,float alpha,float nl,float host,Tilt tilt={}) {
    using namespace boundaryLut;
    const float a=clampf(alpha,Minimum*Minimum,1.f);
    const float eta=relative(f,host),y=yIndex(a),z=zIndex(eta);
    const float x=nl<0.f?float(Cosines):xIndex(sat(nl),a,eta);
    return transmit(x,a,eta,y,z,lookup(float(Cosines),y,z),tilt);
}

SG V exitRgb(const Bsdf& m,float nl,Tilt tilt={}) {
    const float host=m.exterior?indexOf(m.exterior,1):1.f;
    auto factor=[&](float f) {return exit(f,m.alpha,nl,host,tilt);};
    const float x=factor(m.f0.x);
    return vec(x,m.f0.y==m.f0.x?x:factor(m.f0.y),m.f0.z==m.f0.x?x:factor(m.f0.z));
}
} // namespace subsurface
