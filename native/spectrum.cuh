#pragma once
// Spectral rendering support for the offline integrators (GPU and CPU builds).
// - Four continuously sampled wavelengths in [360, 830] nm (balanced or stratified packets).
// - CIE 1931 2-degree matching functions at 1 nm, linearly interpolated.
// - RGB <-> spectrum: reflectances and lights are upsampled with the Jakob-Hanika sigmoid polynomial,
//   coefficients interpolated from the host table in reflectance_fit.h. The white
//   point is illuminant E: a flat spectrum is RGB (1,1,1), so grey stays grey and the spectral scene is the
//   real-time RGB scene wherever nothing wavelength dependent happens.
// - Dispersion (BK7 glass, water, ice) and measured absorption of pure water.
#include "optics.cuh"

// A dispersed live continuation carries one of the original four lanes.
// This specialization is never used for a camera packet or offline film.
#ifdef SG_TRANSMIT
constexpr int NW = 1;
#else
constexpr int NW = 4;
#endif
constexpr float LAMBDA_MIN = 360.f, LAMBDA_MAX = 830.f;
#include "observer_samples.h"

struct SP { float v[NW]; };
SG SP sp(float a) { SP s; for(int i=0;i<NW;++i) s.v[i]=a; return s; }
SG SP operator+(const SP& a,const SP& b) { SP s; for(int i=0;i<NW;++i) s.v[i]=a.v[i]+b.v[i]; return s; }
SG SP operator-(const SP& a,const SP& b) { SP s; for(int i=0;i<NW;++i) s.v[i]=a.v[i]-b.v[i]; return s; }
SG SP operator*(const SP& a,const SP& b) { SP s; for(int i=0;i<NW;++i) s.v[i]=a.v[i]*b.v[i]; return s; }
SG SP operator*(const SP& a,float b) { SP s; for(int i=0;i<NW;++i) s.v[i]=a.v[i]*b; return s; }
SG SP operator/(const SP& a,const SP& b) { SP s; for(int i=0;i<NW;++i) s.v[i]=b.v[i]!=0.f?a.v[i]/b.v[i]:0.f; return s; }
SG float spMax(const SP& a) { float m=a.v[0]; for(int i=1;i<NW;++i) m=fmaxf(m,a.v[i]); return m; }
SG float spAvg(const SP& a) { float m=0.f; for(int i=0;i<NW;++i) m+=a.v[i]; return m*(1.f/NW); }
SG bool spZero(const SP& a) { for(int i=0;i<NW;++i) if(a.v[i]!=0.f) return false; return true; }
SG SP spExp(const SP& a) { SP s; for(int i=0;i<NW;++i) s.v[i]=expf(a.v[i]); return s; }
SG SP spFinite(const SP& a) {
    SP s; for(int i=0;i<NW;++i) s.v[i]=((__float_as_uint(a.v[i])&0x7f800000u)!=0x7f800000u)?a.v[i]:0.f; return s;
}

struct Wavelengths { float l[NW], pdf[NW]; };
SG float visiblePdf(float l) {
    if(l<LAMBDA_MIN || l>LAMBDA_MAX) return 0.f;
    float c=coshf(.0072f*(l-538.f));
    return .0039398042f/(c*c);
}
SG float sampleVisible(float u) { return 538.f-138.888889f*atanhf(.85691062f-1.82750197f*u); }
// Hero wavelength plus three rotations by a quarter of the range (stratified, each with its pdf).
SG Wavelengths sampleWavelengths(float u) {
    Wavelengths w;
    for(int i=0;i<NW;++i) {
        float ui=u+float(i)/NW; ui-=floorf(ui);
        w.l[i]=sampleVisible(ui); w.pdf[i]=visiblePdf(w.l[i]);
    }
    return w;
}
#include "packets.cuh"
// After a dispersive event only the hero wavelength stays valid; its estimate takes the whole weight.
SG bool singleWavelength(const Wavelengths& w) {
    if constexpr (NW==1) return true;
    else return w.pdf[1]==0.f;
}
SG void terminateSecondary(Wavelengths& w) {
    if(singleWavelength(w)) return;
    for(int i=1;i<NW;++i) w.pdf[i]=0.f;
    w.pdf[0]/=NW;
}

SG V cieXYZ(float l) {
    if(!(l>=LAMBDA_MIN && l<=LAMBDA_MAX)) return gray(0.f);
    const float u=l-LAMBDA_MIN;
    const unsigned i=min(unsigned(u),469u);
    const V a=cieObserver[i], b=cieObserver[i+1];
    return a+(b-a)*(u-float(i));
}
// Linear sRGB primaries, white balanced to illuminant E (a flat spectrum maps to (1,1,1)).
SG V xyzToRgbE(V c) {
    V rgb=vec(3.2404542f*c.x-1.5371385f*c.y-.4985314f*c.z,
              -.9692660f*c.x+1.8760108f*c.y+.0415560f*c.z,
              .0556434f*c.x-.2040259f*c.y+1.0572252f*c.z);
    return vec(rgb.x*(1.f/CIE_WHITE_R),rgb.y*(1.f/CIE_WHITE_G),rgb.z*(1.f/CIE_WHITE_B));
}
// Monte Carlo estimate of the RGB of a radiance spectrum sampled at w.
SG V spectrumToRgb(const SP& s,const Wavelengths& w) {
    V xyz=gray(0.f);
    for(int i=0;i<NW;++i) if(w.pdf[i]>0.f) xyz=xyz+cieXYZ(w.l[i])*(s.v[i]/w.pdf[i]);
    return xyzToRgbE(xyz*(1.f/(NW*CIE_Y_INTEGRAL)));
}

#include "reflectance.cuh"
// Any non-negative RGB (radiance, BSDF values): scale 2 max(rgb) times a bounded shape.
SG SP unboundedSpectrum(const float* table,V rgb,const Wavelengths& w) {
    rgb=vec(fmaxf(rgb.x,0.f),fmaxf(rgb.y,0.f),fmaxf(rgb.z,0.f));
    const float m=maximum(rgb);
    if(!(m>0.f)) return sp(0.f);
    if(fabsf(rgb.x-rgb.y)<1e-6f*m && fabsf(rgb.y-rgb.z)<1e-6f*m) return sp(rgb.x);
    const float scale=2.f*m;
    return albedoSpectrum(table,rgb*(1.f/scale),w)*scale;
}

// Dispersion. BK7 (Sellmeier, the real-time bands are its C/d/F indices), water (Cauchy through
// 1.3371 @ 486 nm and 1.3311 @ 656 nm), ice (Cauchy, n_d = 1.309).
SG float glassIndex(float l) {
    const float x=l*1e-3f, x2=x*x;
    return sqrtf(1.f+1.03961212f*x2/(x2-.00600069867f)+.231792344f*x2/(x2-.0200179144f)+1.01046945f*x2/(x2-103.560653f));
}
SG float waterIndex(float l) { const float x=l*1e-3f; return 1.32432f+.0030457f/(x*x); }
SG float iceIndex(float l) { const float x=l*1e-3f; return 1.30200f+.0024300f/(x*x); }

// Absorption of pure water [1/m = 1/block] (Pope & Fry 1997, Smith & Baker 1981 above 700 nm).
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
static __device__ const
#else
static constexpr
#endif
float pureAbsorption[24]={.01137f,.00663f,.00454f,.00635f,.00922f,.01150f,.02040f,.04170f,.04900f,.06190f,.08960f,.22240f,
                           .27550f,.31120f,.41000f,.46500f,.65000f,1.16900f,2.47000f,2.55000f,2.36000f,2.07000f,2.04000f,2.00000f};
SG float pureWaterAbsorption(float l) {
    // Samples at 380, 400, ..., 840 nm in steps of 20.
    const float f=fminf(fmaxf((l-380.f)*(1.f/20.f),0.f),22.999f);
    const int i=int(f);
    return pureAbsorption[i]+(pureAbsorption[i+1]-pureAbsorption[i])*(f-i);
}
