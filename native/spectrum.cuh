#pragma once
// Spectral rendering support for the offline integrators (GPU and CPU builds).
// - Hero-wavelength sampling of 4 wavelengths in [360, 830] nm with the visible-importance pdf.
// - CIE 1931 2-degree matching functions (Wyman, Sloan, Shirley 2013 multi-lobe fit).
// - RGB <-> spectrum: reflectances and lights are upsampled with the Jakob-Hanika sigmoid polynomial,
//   coefficients interpolated from a table fitted on the host (fitRgbTable in offline.cpp). The white
//   point is illuminant E: a flat spectrum is RGB (1,1,1), so grey stays grey and the spectral scene is the
//   real-time RGB scene wherever nothing wavelength dependent happens.
// - Dispersion (BK7 glass, water, ice) and measured absorption of pure water.
#include "optics.cuh"

constexpr int NW = 4;
constexpr float LAMBDA_MIN = 360.f, LAMBDA_MAX = 830.f;
constexpr float CIE_Y_INTEGRAL = 106.922074f;          // integral of the fitted y-bar over [360, 830]
constexpr int RGB_TABLE_RES = 32;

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
// After a dispersive event only the hero wavelength stays valid; its estimate takes the whole weight.
SG void terminateSecondary(Wavelengths& w) {
    if(w.pdf[1]==0.f) return;
    for(int i=1;i<NW;++i) w.pdf[i]=0.f;
    w.pdf[0]/=NW;
}
SG bool singleWavelength(const Wavelengths& w) { return w.pdf[1]==0.f; }

SG float cieLobe(float l,float mu,float s1,float s2) { float t=(l-mu)/(l<mu?s1:s2); return expf(-.5f*t*t); }
SG V cieXYZ(float l) {
    return vec(1.056f*cieLobe(l,599.8f,37.9f,31.0f)+.362f*cieLobe(l,442.0f,16.0f,26.7f)-.065f*cieLobe(l,501.1f,20.4f,26.2f),
               .821f*cieLobe(l,568.8f,46.9f,40.5f)+.286f*cieLobe(l,530.9f,16.3f,31.1f),
               1.217f*cieLobe(l,437.0f,11.8f,36.0f)+.681f*cieLobe(l,459.0f,26.0f,13.8f));
}
// Linear sRGB primaries, white balanced to illuminant E (a flat spectrum maps to (1,1,1)).
SG V xyzToRgbE(V c) {
    V rgb=vec(3.2404542f*c.x-1.5371385f*c.y-.4985314f*c.z,
              -.9692660f*c.x+1.8760108f*c.y+.0415560f*c.z,
              .0556434f*c.x-.2040259f*c.y+1.0572252f*c.z);
    return vec(rgb.x*(1.f/1.2002682f),rgb.y*(1.f/.9496990f),rgb.z*(1.f/.9082960f));
}
// Monte Carlo estimate of the RGB of a radiance spectrum sampled at w.
SG V spectrumToRgb(const SP& s,const Wavelengths& w) {
    V xyz=gray(0.f);
    for(int i=0;i<NW;++i) if(w.pdf[i]>0.f) xyz=xyz+cieXYZ(w.l[i])*(s.v[i]/w.pdf[i]);
    return xyzToRgbE(xyz*(1.f/(NW*CIE_Y_INTEGRAL)));
}

SG float sigmoidCurve(float x) { return isinf(x)?(x>0.f?1.f:0.f):.5f+x/(2.f*sqrtf(1.f+x*x)); }
SG float sigmoidSpectrum(const float* c,float l) {
    const float t=(l-LAMBDA_MIN)*(1.f/(LAMBDA_MAX-LAMBDA_MIN));
    return sigmoidCurve((c[0]*t+c[1])*t+c[2]);
}
// Trilinear interpolation of the fitted coefficients for an RGB in [0,1]^3.
SG void rgbCoefficients(const float* table,V rgb,float* c) {
    const float s=float(RGB_TABLE_RES-1);
    float f[3]={sat(rgb.x)*s,sat(rgb.y)*s,sat(rgb.z)*s};
    int i[3]; float a[3];
    for(int k=0;k<3;++k) { i[k]=min(RGB_TABLE_RES-2,int(f[k])); a[k]=f[k]-i[k]; }
    c[0]=c[1]=c[2]=0.f;
    for(int corner=0;corner<8;++corner) {
        const int dx=corner&1, dy=(corner>>1)&1, dz=corner>>2;
        const float w=(dx?a[0]:1.f-a[0])*(dy?a[1]:1.f-a[1])*(dz?a[2]:1.f-a[2]);
        const float* e=table+3*(((i[2]+dz)*RGB_TABLE_RES+(i[1]+dy))*RGB_TABLE_RES+(i[0]+dx));
        c[0]+=w*e[0]; c[1]+=w*e[1]; c[2]+=w*e[2];
    }
}
// Reflectance-like RGB (each channel in [0,1]).
SG SP albedoSpectrum(const float* table,V rgb,const Wavelengths& w) {
    if(maximum(rgb)<=0.f) return sp(0.f);
    if(fabsf(rgb.x-rgb.y)<1e-6f && fabsf(rgb.y-rgb.z)<1e-6f) return sp(rgb.x);
    float c[3]; rgbCoefficients(table,rgb,c);
    SP s; for(int i=0;i<NW;++i) s.v[i]=sigmoidSpectrum(c,w.l[i]);
    return s;
}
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
SG float pureWaterAbsorption(float l) {
    const float table[24]={.01137f,.00663f,.00454f,.00635f,.00922f,.01150f,.02040f,.04170f,.04900f,.06190f,.08960f,.22240f,
                           .27550f,.31120f,.41000f,.46500f,.65000f,1.16900f,2.47000f,2.55000f,2.36000f,2.07000f,2.04000f,2.00000f};
    // Samples at 380, 400, ..., 840 nm in steps of 20.
    const float f=fminf(fmaxf((l-380.f)*(1.f/20.f),0.f),22.999f);
    const int i=int(f);
    return table[i]+(table[i+1]-table[i])*(f-i);
}
