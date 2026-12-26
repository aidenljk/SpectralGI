#pragma once
#include "conductor.cuh"

// Coherent, unpolarized reflection of a transparent layer over an opaque
// absorbing half space. N = n + i k, exp(i k_z z), all lengths in nm.
// The analytic transfer matrix uses sin(delta)/q and q sin(delta)
// instead of two interface reflectances. This avoids subtracting two
// unit amplitudes at the critical angle and works for an evanescent film.
namespace interference {

struct Stack {
    float host;              // real index of the incident medium
    float film;              // real index of the lossless layer
    float n,k;               // complex substrate index, positive real part
    float phase;             // 2 pi * thickness / wavelength
};

SG float polarization(float y0,float re,float im,float co,float upper,float lower) {
    // [A,B] = [Y0 (cos - i sin Y2/Y1), Y2 cos - i sin Y1].
    const float ax=y0*(co+upper*im), ay=-y0*upper*re;
    const float bx=co*re, by=co*im-lower;
    const float sx=ax+bx, sy=ay+by, dx=ax-bx, dy=ay-by;
    const float norm=sx*sx+sy*sy;
    return norm>1.e-30f?sat((dx*dx+dy*dy)/norm):0.f;
}

SG float reflectance(const Stack& s,float c) {
    if(s.phase<=0.f || s.film==s.host)
        return conductorFresnel(c,s.n/s.host,s.k/s.host);
    if(c<=0.f) return 1.f;
    const float horizontal=s.host*s.host*((1.f-c)*(1.f+c));
    const float film2=s.film*s.film, q2=film2-horizontal;
    const float q=sqrtf(fabsf(q2)),delta=s.phase*q;
    float co,sn;
    if(delta<.00075f) {
        const float d2=s.phase*s.phase*q2;
        co=1.f-.5f*d2;
        sn=s.phase*(1.f-d2/6.f);
    } else if(q2>0.f) {
        sincosf(delta,&sn,&co);
        sn/=q;
    } else {
        // Divide the complete transfer matrix by cosh(delta). The
        // amplitude ratio is invariant, even for very thick gaps.
        co=1.f;
        sn=tanhf(delta)/q;
    }
    // Passive branch of sqrt(N^2 - horizontal). Compute the smaller
    // component by division to retain absorption at either extreme.
    const float real=s.n*s.n-s.k*s.k, imag=2.f*s.n*s.k;
    const float a=real-horizontal;
    const float hi=sqrtf(.5f*(sqrtf(a*a+imag*imag)+fabsf(a)));
    const float lo=hi>0.f?.5f*imag/hi:0.f;
    const float u=a>=0.f?hi:lo,v=a>=0.f?lo:hi;
    // Tangential admittances for s and inverse admittances for p.
    const float rs=polarization(s.host*c,u,v,co,sn,q2*sn);
    const float inv=1.f/fmaxf(real*real+imag*imag,1.e-30f);
    const float rp=polarization(c/s.host,(u*real+v*imag)*inv,(v*real-u*imag)*inv,
                                co,sn*film2,q2*sn/film2);
    return .5f*(rs+rp);
}

// Cosine-weighted Fresnel for the reciprocal rough multiple-scattering
// term only. Resolve the oscillations in vertical wavenumber rather
// than uniformly in angle. An incident medium denser than the layer
// has a separate evanescent interval below the critical cosine.
SG float moment(const Stack& s) {
    const float h2=s.host*s.host, a=s.film*s.film-h2;
    // Below the critical cosine the field is evanescent. If there is
    // no critical angle, integrate in cosine directly to resolve the
    // grazing endpoint and bound the phase derivative by phase*h2/film.
    float integral=0.f;
    for(int part=0;part<(a<0.f?2:1);++part) {
        const float range=part?sqrtf(-a):a>=0.f?1.f:s.film;
        const float slope=a>=0.f?h2/s.film:s.film;
        const int blocks=part?3:1+int(slope*s.phase*(.8f/PI));
        const float half=.5f*range/blocks;
        for(int b=0;b<blocks;b++) {
            const float mid=(2*b+1)*half;
#pragma unroll 1
            for(int i=0;i<8;i++) {
                const int k=i>>1;
                const float x=k<2?(k==0?.1834346425f:.5255324099f):(k==2?.7966664774f:.9602898565f);
                const float w=k<2?(k==0?.3626837834f:.3137066459f):(k==2?.2223810345f:.1012285363f);
                const float q=mid+((i&1)?x:-x)*half;
                const float c=a>=0.f?q:sqrtf(sat(((part?-q:q)*q-a)/h2));
                integral+=w*(2.f*q*half/(a>=0.f?1.f:h2))*reflectance(s,c);
            }
        }
    }
    return sat(integral);
}

} // namespace interference
