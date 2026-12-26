#pragma once
#include "optics.cuh"

// Output transform for a signed linear RGB film. Keep the scene, reconstruction,
// exposure and pack in their original space. The old film curve is still the
// interchange format for the GL tail, FarField fit and offline PNG writers.
namespace film {

// Match value and derivative of the original neutral curve at 1. Above that,
// let the slope die away to zero without crossing display white. The log
// shoulder is adjustable independently of the gamut mapping.
SG float tone(float x,float roll) {
    if(x<=1.f) return (x*(2.51f*x+.03f))/(x*(2.43f*x+.59f)+.14f);
    const float u=roll>0.f?log1pf((x-1.f)*roll)/roll:x-1.f;
    return 1.f-.196202532f/(1.f+1.07952225f*u);
}

// Oklab, D65. Linear sRGB matrices from Björn Ottosson, 2021 revision:
// https://bottosson.github.io/posts/oklab/ . sRGB can be negative for an
// ordinary visible spectrum. Its three cone responses are positive. Bound
// impossible signals from a custom sensor or reconstruction here only.
SG V cones(V c) {
    return vec(cbrtf(fmaxf(0.f,dot3(c,vec(.4122214708f,.5363325363f,.0514459929f)))),
               cbrtf(fmaxf(0.f,dot3(c,vec(.2119034982f,.6806995451f,.1073969566f)))),
               cbrtf(fmaxf(0.f,dot3(c,vec(.0883024619f,.2817188376f,.6299787005f)))));
}
SG V primaries(V c) {
    return vec(dot3(c,vec(4.0767416621f,-3.3077115913f,.2309699292f)),
               dot3(c,vec(-1.2684380046f,2.6097574011f,-.3413193965f)),
               dot3(c,vec(-.0041960863f,-.7034186147f,1.707614701f)));
}

// At fixed output lightness, multiply a and b by a common factor. Oklab is
// linear in the cube roots of LMS, so the inverse on this hue ray is a cubic.
// Factor out the neutral T. Relative to T, the black and white faces of the
// RGB cube are distances 1 and (1-T)/T away.
struct Ray { V a,b,c; };
SG V point(const Ray& p,float k) { return (p.a+(p.b+p.c*k)*k)*k; }
SG float distance(V d,float upper) {
    return fmaxf(maximum(-d),maximum(d)*upper);
}
SG V map(V rgb,float roll) {
    const float peak=maximum(rgb);
    if(!(peak>1e-10f)) return gray(0.f);
    const V root=cones(rgb/peak);
    const float L=dot3(root,vec(.2104542553f,.7936177850f,-.0040720468f));
    if(!(L>1.e-3f)) return gray(0.f);
    // Mix two monotone responses for each input chromaticity. Using peak
    // alone loses bright detail in coloured lamps. Using L alone neutralises
    // vivid fabrics early. The peak constraint fades at high exposures.
    const float l3=L*L*L;
    const float light=tone(l3*peak,roll);
    const float t=light+fminf(0.f,l3*tone(peak,roll)-light)*(.74f/(1.f+.11f*peak));
    if(t>=.99999994f) return gray(1.f);
    const float upper=t/(1.f-t);
    const V v=(root/L-gray(1.f))*1.10f;
    const Ray ray{primaries(v)*3.f,primaries(v*v)*3.f,primaries(v*v*v)};
    V d=point(ray,1.f);
    const float q=distance(d,upper);
    // Saturation has unit slope at the knee, with an asymptote at the
    // limiting face. Solve for chroma without switching hue at that face.
    constexpr float knee=.70f;
    if(q>knee) {
        const float bound=1.f-(1.f-knee)*(1.f-knee)/(1.f-knee+q-knee);
        float lo=0.f, hi=1.f, lower=0.f, higher=q;
        for(int i=0;i<10;++i) {
            const float m=.5f*(lo+hi), r=distance(point(ray,m),upper);
            if(r<=bound) { lo=m; lower=r; } else { hi=m; higher=r; }
        }
        const float k=lo+(hi-lo)*sat((bound-lower)/(higher-lower));
        d=point(ray,k);
    }
    const V c=(gray(1.f)+d)*t;
    return vec(sat(c.x),sat(c.y),sat(c.z));
}

// Positive root of the legacy rational curve, with no loss near black.
SG float inverse(float y) {
    const float a=2.51f-2.43f*y, b=.03f-.59f*y;
    const float v=sqrtf(b*b+.56f*a*y);
    return b>=0.f?.28f*y/(v+b):(v-b)/(2.f*a);
}
SG V develop(V d,float roll,bool perceptual) {
    if(!perceptual) return filmShoulder(d,roll);
    const V y=map(d,roll);
    return vec(inverse(y.x),inverse(y.y),inverse(y.z));
}
SG V encode(V d,float roll,bool perceptual) {
    if(perceptual) {
        const V c=map(d,roll);
        return vec(displayEncode(c.x),displayEncode(c.y),displayEncode(c.z));
    }
    d=filmShoulder(d,roll);
    return vec(filmEncode(d.x),filmEncode(d.y),filmEncode(d.z));
}
} // namespace film
