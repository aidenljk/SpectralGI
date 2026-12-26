#pragma once
#include "optics.cuh"

// Adaptive compares raw colour estimates. The sign of a spectral RGB
// component matters. Squaring the luminance instead hides chroma error.
SG float lumSq(V c) { return .2126f*c.x*c.x+.7152f*c.y*c.y+.0722f*c.z*c.z; }

// One complete estimate per pixel per iteration. Keep the mean and
// centred sum of squares (Welford). Subtracting two raw second moments
// discarded the variance on bright, almost constant parts of the film.
SG void candAdd(float* m,V c) {
    const V old=vec(m[CS_R],m[CS_G],m[CS_B]);
    const V delta=c-old;
    const float n=m[CS_N], inv=1.f/(n+1.f);
    const V mean=old+delta*inv;
    m[CS_R]=mean.x; m[CS_G]=mean.y; m[CS_B]=mean.z;
    if(n>0.f) m[CS_M2]+=lumSq(delta)*(n*inv);
    m[CS_N]=n+1.f;
    m[CS_MAX]=fmaxf(m[CS_MAX],fabsf(luminance(c)));
}

// Error relative to a shared RGB reference, including disagreement
// between techniques. The first term is a population moment.
SG double candidateMse(const float* m,const double ref[3]) {
    const double r=m[CS_R]-ref[0],g=m[CS_G]-ref[1],b=m[CS_B]-ref[2];
    return double(m[CS_M2])/m[CS_N]+.2126*r*r+.7152*g*g+.0722*b*b;
}

SG void foldTileMean(float* t) {
    if(!(t[1]>0.f)) return;
    const float x=t[0]/t[1], n=t[4], d=x-t[2], inv=1.f/(n+1.f);
    t[2]+=d*inv;
    if(n>0.f) t[3]+=d*d*(n*inv);
    t[4]=n+1.f;
    t[0]=t[1]=0.f;
}

// Paths through the same wavelengths and photons are correlated. Measure
// the variance of the tile mean from *iteration* means across trials.
SG double tileMeanError2(const float* t) {
    const double n=t[4];
    return n>1.?t[3]/(n*(n-1.)):0.;
}

// Photon estimates P carry unequal light path counts w. Retain both the
// ordinary mean and the mean weighted by w. The allocation model measures
// the error of the ordinary estimate, whose expected variance scales as 1/w.
SG void photonAdd(float* p,V c,float w) {
    if(!(w>0.f)) return;
    if(p[8]==0.f) {
        p[0]=p[4]=c.x; p[1]=p[5]=c.y; p[2]=p[6]=c.z;
        p[3]=0.f; p[7]=w; p[8]=1.f;
        return;
    }
    const float inv=1.f/(p[8]+1.f);
    p[0]+=(c.x-p[0])*inv; p[1]+=(c.y-p[1])*inv; p[2]+=(c.z-p[2])*inv;
    const V d=c-vec(p[4],p[5],p[6]);
    const float f=w/(p[7]+w);
    p[3]+=lumSq(d)*(p[7]*f);
    p[4]+=f*d.x; p[5]+=f*d.y; p[6]+=f*d.z;
    p[7]+=w; p[8]+=1.f;
}

SG double photonVariation(const float* p) {
    if(!(p[8]>1.f)) return 0.;
    const double r=double(p[0])-p[4],g=double(p[1])-p[5],b=double(p[2])-p[6];
    const double aboutMean=p[3]+p[7]*(.2126*r*r+.7152*g*g+.0722*b*b);
    return aboutMean/(p[8]-1.);
}
