#pragma once
#include "optics.cuh"

// A reciprocal spatial scattering lobe for rectilinear voxel surfaces.
// The tangent displacement has the radial distribution of the Christensen-
// Burley normalized diffusion model. We unfold along shared edges, preserving
// area and the solid angle of the outgoing direction. Coordinates and length
// are in Minecraft blocks. Isolated islands cannot exchange energy.
namespace diffusion {
struct Model { V scale; float strength; };
// Shape parameters are art-directed for block scale. These are not measured
// optical constants. The wavelength knots below are 610, 550 and 460 nm.
SG float scaleKnot(unsigned code) {
    return exp2f((float(code)-float(FirstScale))*.125f-9.f);
}
SG Model model(unsigned id) {
    if((id&255u)>=FirstCustom) {
        const Encoded p{id};
        return {vec(scaleKnot(p.scale(0)),scaleKnot(p.scale(1)),scaleKnot(p.scale(2))),
                float(p.weight())*(1.f/31.f)};
    }
    switch (id&255u) {
        case Snow:     return {vec(.022f,.028f,.036f),.76f};
        case Powder:   return {vec(.038f,.047f,.058f),.82f};
        case Packed:   return {vec(.044f,.068f,.088f),.60f};
        case Ice:      return {vec(.06f,.12f,.16f),.68f};
        case Wax:      return {vec(.032f,.020f,.009f),.74f};
        case Mineral:  return {vec(.014f,.012f,.010f),.37f};
        case Authored: return {vec(.04f,.034f,.026f),.62f};
        default:       return {gray(.01f),0.f};
    }
}
SG float wavelengthScale(V s,float lambda) {
    return lambda>550.f ? s.y+(s.x-s.y)*sat((lambda-550.f)/60.f)
                        : s.y+(s.z-s.y)*sat((550.f-lambda)/90.f);
}
// Compact support is part of the model. Renormalize the truncated exponentials
// separately and sample their actual masses, including for blue ice.
constexpr float SUPPORT=1.f;
SG float mass(float d) { return 1.f-expf(-SUPPORT/d); }
// Return both the density with respect to dr and its integral. Using
// the identical normalization matters for the two faces of a slab.
struct Radial { float pdf,cdf; };
SG Radial distribution(float r,float d) {
    const float v=expf(-r/(3.f*d));
    const float m=mass(d)+3.f*mass(3.f*d);
    return {(v*v*v+v)/(d*m),sat((1.f-v)*(4.f+v+v*v)/m)};
}
SG float radial(float r,float d) {
    return distribution(r,d).pdf;
}
SG float mixture(float r,V scales) {
    return (radial(r,scales.x)+radial(r,scales.y)+radial(r,scales.z))*(1.f/3.f);
}
SG float radius(float xi,V scales) {
    float k=3.f*xi;
    const int band=min(2,int(k));
    const float d=component(scales,band);
    float a=mass(d),b=mass(3.f*d);
    const float w=a/(a+3.f*b),u=k-band;
    const bool narrow=u<w;
    const float t=narrow?a*(u/w):b*((u-w)/(1.f-w));
    return fminf(SUPPORT,-(narrow?d:3.f*d)*logf(fmaxf(1.e-10f,1.f-t)));
}
SG unsigned find(const Atlas& a,unsigned instance,unsigned quad) {
    if (!a.slots) return 0;
    unsigned slot=hash(instance,quad)&a.mask;
    for (;;) {
        const unsigned k=a.slots[slot];
        if (!k) return 0;
        const Face& f=a.faces[k-1];
        if (f.instance==instance && f.quad==quad) return k;
        slot=(slot+1)&a.mask;
    }
}
SG V basis(int axis,float u,float v,float n) {
    return axis==0 ? vec(n,u,v) : axis==1 ? vec(v,n,u) : vec(u,v,n);
}
SG V normal(const Face& f) { return basis(f.normal/2,0.f,0.f,(f.normal&1)?1.f:-1.f); }
struct End { unsigned face; V p,wo,tangent; };

// Cross the first edge met by the geodesic. An unmatched edge mirrors the
// displacement back onto the same surface, so even a thin sheet integrates
// to unit mass. At each crossing one tangent is the edge axis itself.
SG End walk(const Atlas& atlas,unsigned face,V p,V wo,float du,float dv,float remaining) {
    const Face* patch=&atlas.faces[face-1];
    int axis=patch->normal/2;
    V base=read3(patch->low);
    float u=clampf(component(p-base,(axis+1)%3),0.f,patch->size[0]);
    float v=clampf(component(p-base,(axis+2)%3),0.f,patch->size[1]);
    float a=component(wo,(axis+1)%3),b=component(wo,(axis+2)%3);
    float cosine=dot3(normal(*patch),wo);
    // Minimum chart width is 1/16. The two families of unfolded parallel
    // edges can be crossed at most 2 + sqrt(2)*16 times in a unit length.
    for (int step=0;step<32;++step) {
        const float tx=fabsf(du)<1.e-12f?1.e30f:((du>0.f?patch->size[0]:0.f)-u)/du;
        const float ty=fabsf(dv)<1.e-12f?1.e30f:((dv>0.f?patch->size[1]:0.f)-v)/dv;
        const float t=fmaxf(0.f,fminf(tx,ty));
        if (t>=remaining) { u+=du*remaining; v+=dv*remaining; break; }
        const bool horizontal=tx<=ty;
        const int side=horizontal?int(du>0.f):2+int(dv>0.f);
        const unsigned link=patch->neighbour[side];
        const unsigned enter=link?(link&3):unsigned(side);
        const float parallel=horizontal?v+dv*t:u+du*t;
        const float speed=horizontal?du:dv,along=horizontal?dv:du;
        const float w=horizontal?a:b,we=horizontal?b:a;
        remaining-=t;
        if (link) { face=link>>2; patch=&atlas.faces[face-1]; }
        const float bound=(enter&1)?patch->size[enter/2]:0.f;
        const float sign=((side^enter)&1)?1.f:-1.f;
        if (enter<2) {
            u=bound; v=parallel; du=sign*speed; dv=along; a=sign*w; b=we;
        } else {
            u=parallel; v=bound; du=along; dv=sign*speed; a=we; b=sign*w;
        }
    }
    axis=patch->normal/2;
    const V exit=read3(patch->low)+basis(axis,clampf(u,0.f,patch->size[0]),clampf(v,0.f,patch->size[1]),0.f);
    return {face,exit,basis(axis,a,b,(patch->normal&1)?cosine:-cosine),basis(axis,du,dv,0.f)};
}
} // namespace diffusion
