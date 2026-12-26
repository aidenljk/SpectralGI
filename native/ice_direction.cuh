#pragma once
#include "slab_grid.h"

// First angular moments of the scattered light in a verified ice shell.
// The displacement tangent is transported by precisely the same sequence
// of edge isometries as the incident direction.
namespace iceDirection {
enum Family : unsigned { Legacy, Broad, Forward };

SG float layer(float row) {
    constexpr int stride=diffusion::ice_grid::count+1;
    return row>stride?row-stride:row;
}

// One quarter of the proposals decorrelate sooner. They are more likely
// to reach the far face. The two conditional distributions integrate to
// the original fraction at *every* radius and wavelength:
// .25 t/(.25+.75t) + .75 t²/(.25+.75t) = t.
// Keep the choice independent of azimuth and the exit chart, even at an
// edge where a particular walk has no far partner.
SG float partition(float t,Family family) {
    if(family==Legacy) return t;
    const float wide=t/(.25f+.75f*t);
    return family==Broad?wide:wide*t;
}

// Coefficients fitted to the first azimuthal moment of displacement,
// conditioned on radius. A shell shares one thickness coordinate. The
// angular term acts identically on every wavelength.
SG float memory(float row,float r,Family family) {
    if(family==Legacy) return 0.f;
    const float i=layer(row);
    const float a=fmaxf(.74f-.06f*i,.045f+1.f/(1.f+8.6f*r)+.045f*fmaxf(4.f-i,0.f));
    const float t=sat((i-2.f)*.14f);
    return fminf(.81f,a*(family==Broad?1.f-t:1.f+t*(1.f/3.f)));
}

// The exit lobe has no other surface layer. Store two signed components
// and an orientation bit in its 23 fraction bits, avoiding any increase in
// photon or vertex size. Round symmetrically across chart reflections.
SG unsigned quantize(float v) {
    return unsigned(1024+int(v*1024.f+(v<0.f?-.5f:.5f)));
}
SG float encode(int axis,V tangent,float a,bool local) {
    if(a==0.f) return 0.f;
    const unsigned u=quantize(component(tangent,(axis+1)%3)*a);
    const unsigned v=quantize(component(tangent,(axis+2)%3)*a);
    return -1.f-float(u|(v<<11)|(unsigned(local)<<22))*(1.f/8388608.f);
}

// Write x,y for the cosines along the displacement, u,v for components
// perpendicular to it in the tangent plane. The factor is
// (1+a*x)(1+a*y) - .5 a² u*v. Its lower bound is non-negative since
// (1+a*x) >= sqrt(1-a²)|u| and 1-a² >= a²/2, including quantization.
// On a mask rejection both directions use the entry end of the walk.
SG float factor(float code,V n,V wo,V wi,float tangentDot) {
    if(code>=-1.f) return 1.f;
    const unsigned bits=unsigned((-1.f-code)*8388608.f);
    const float u=float(int(bits&2047u)-1024)*(1.f/1024.f);
    const float v=float(int((bits>>11)&2047u)-1024)*(1.f/1024.f);
    const V t=n.x!=0.f?vec(0.f,u,v):n.y!=0.f?vec(v,0.f,u):vec(u,v,0.f);
    const float a=dot3(wo,t),b=dot3(wi,t);
    const float side=bits&(1u<<22)?-1.f:1.f;
    return (1.f-a)*(1.f+side*b)+.5f*side*((u*u+v*v)*tangentDot-a*b);
}
} // namespace iceDirection