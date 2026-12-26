#pragma once
// Host implementation. Include from the renderer's spectral translation
// unit to use exactly the same observer and white point as the path film.
#include "bands.cuh"
#include "measurements.h"
#include "../spectrum.cuh"
#include <array>
#include <cmath>

namespace atmosphere {
namespace daylight {
static_assert(sizeof(measurements::sun)/sizeof(unsigned short)==FINE);
static_assert(sizeof(measurements::ozone)/sizeof(unsigned short)==ONE_NM);
constexpr float NORMAL_Y=14.7f;
inline F4 properties(double wavelength) {
    const double u=wavelength*.001,q=u*u;
    // Sea-level Rayleigh optical thickness, Bodhaine et al. (1999), eq. 30.
    const double rayleigh=.002152*(1.0455996-341.29061/q-.90230850*q)/(1.+.0027059889/q-85.968563*q);
    // The triangular ozone profile integrates to 15 km. One Dobson unit
    // corresponds to 2.687e16 molecules per square centimetre.
    const double l=std::clamp(wavelength-360.,0.,470.);
    const int i=std::min(int(l),ONE_NM-2);
    const auto& o=measurements::ozone;
    const double ozone=(o[i]+(o[i+1]-o[i])*(l-i))*(300.*2.687e16*1.e-25/15.);
    const double aerosol=std::pow(550./wavelength,1.3);
    // Average ground under the far atmosphere, independent of local terrain.
    const double soil=.10+.04*std::clamp((wavelength-440.)/110.,0.,1.)
                          -.02*std::clamp((wavelength-550.)/130.,0.,1.);
    return {float(rayleigh/8.),float(aerosol),float(ozone),float(soil)};
}
struct Integral {
    double r=0,g=0,b=0;
    void add(V rgb,double scale) { r+=rgb.x*scale; g+=rgb.y*scale; b+=rgb.z*scale; }
    F4 value() const { return {float(r),float(g),float(b),0.f}; }
};
template<int N> struct Projection {
    Integral weights[N*3];
    void add(float nm,V rgb,double scale) {
        const auto p=basis(nm,N*3);
        for(int i=0;i<4;i++) weights[p.first+i].add(rgb,scale*element(p.weight,i));
    }
    // A point sample can land on either a peak or a trough of the
    // Chappuis bands. Project the measured cross section onto the actual
    // reconstruction basis. The direct beam retains the full 1 nm data.
    void projectOzone(Group* out,const Integral* direct) const {
        constexpr int K=3*N;
        double m[K][K+1]{};
        for(int i=0;i<ONE_NM;++i) {
            const double cross=properties(360.+i).z;
            const auto b=basis(360.f+i,K);
            const V rgb=color3(direct[i].value());
            // Give little-observed wavelengths a floor for custom sensors.
            const double importance=.02+std::sqrt(dot3(rgb,rgb));
            for(int j=0;j<4;++j) {
                double* row=m[b.first+j];
                const double w=importance*element(b.weight,j);
                for(int u=0;u<4;++u) row[b.first+u]+=w*element(b.weight,u);
                row[K]+=w*cross;
            }
        }
        // Symmetric positive definite Gram matrix, half-bandwidth three.
        for(int i=0;i<K;++i) {
            const double inv=1./m[i][i];
            for(int j=i+1;j<=K;++j) m[i][j]*=inv;
            for(int k=i+1;k<=std::min(i+3,K-1);++k)
                for(int j=i+1;j<=K;++j) m[k][j]-=m[k][i]*m[i][j];
        }
        for(int i=K-1;i>=0;--i) {
            for(int j=i+1;j<=std::min(i+3,K-1);++j) m[i][K]-=m[i][j]*m[j][K];
            out[i/3].medium[i%3].z=float(std::max(0.,m[i][K]));
        }
    }
    void store(Group* out,const Integral* direct,F4* residuals,double normalization) const {
        for(int i=0;i<N*3;i++) {
            out[i/3].medium[i%3]=properties(360.+470.*i/(N*3-1));
            out[i/3].response[i%3]=weights[i].value();
        }
        projectOzone(out,direct);

        // Recover the sub-knot ozone structure to first order. Fold the
        // same derivative basis into the broadband observer so the RGB
        // dome and wavelength walks integrate the same transfer function.
        Integral correction[N];
        for(int i=0;i<ONE_NM;++i) {
            const auto b=basis(360.f+i,N*3);
            float estimate=0.f;
            for(int j=0;j<4;j++) {
                int k=b.first+j;
                estimate+=element(b.weight,j)*out[k/3].medium[k%3].z;
            }
            residuals[i].w=properties(360.+i).z-estimate;
        }
        for(int i=0;i<FINE;++i) {
            const float nm=float(360.+double(i)/SUBDIVISIONS);
            const int k=basis(nm,N*3).first/3;
            const float f=momentBlend(nm,N,k);
            const int j=std::min(i/SUBDIVISIONS,ONE_NM-2);
            const float t=(i-j*SUBDIVISIONS)/float(SUBDIVISIONS);
            const double delta=(1.-t)*residuals[j].w+t*residuals[j+1].w;
            const auto& a=measurements::sun;
            const double power=a[i]*normalization*((i==0 || i==FINE-1)?.5:1.)/(SUBDIVISIONS*CIE_Y_INTEGRAL);
            const V rgb=xyzToRgbE(cieXYZ(nm));
            correction[k].add(rgb,-power*(1.-f)*delta);
            correction[k+1].add(rgb,-power*f*delta);
        }
        for(int i=0;i<N;++i) {
            const auto c=correction[i].value();
            out[i].response[0].w=c.x;
            out[i].response[1].w=c.y;
            out[i].response[2].w=c.z;
        }
    }
};
inline void build(Tables& table) {
    double y=0;
    const auto& data=measurements::sun;
    auto width=[](int i) { return (i==0 || i==FINE-1?.5:1.)/SUBDIVISIONS; };
    auto nm=[](int i) { return float(360.+double(i)/SUBDIVISIONS); };
    for(int i=0;i<FINE;++i) y+=cieXYZ(nm(i)).y*width(i)*data[i];
    const double normalization=NORMAL_Y*CIE_Y_INTEGRAL/y;
    Projection<LIVE_GROUPS> live;
    Projection<PHOTO_GROUPS> photo;
    Integral direct[ONE_NM];
    for(int i=0;i<FINE;++i) {
        const float flux=float(data[i]*normalization);
        F4& line=table.data[i/4];
        switch(i%4) {
            case 0: line.x=flux; break;
            case 1: line.y=flux; break;
            case 2: line.z=flux; break;
            default: line.w=flux;
        }
        const double scale=flux*width(i)/CIE_Y_INTEGRAL;
        const V rgb=xyzToRgbE(cieXYZ(nm(i)));
        live.add(nm(i),rgb,scale);
        photo.add(nm(i),rgb,scale);
        const int p=std::min(i/SUBDIVISIONS,ONE_NM-2);
        const double f=(i-p*SUBDIVISIONS)/double(SUBDIVISIONS);
        direct[p].add(rgb,scale*(1.-f));
        direct[p+1].add(rgb,scale*f);
    }
    for(int i=0;i<ONE_NM;i++) {
        table.data[EXTINCTION-FLUX+i]=properties(i+360.);
        table.data[MATCH-FLUX+i]=direct[i].value();
    }
    // The unused fourth components carry the live and photo residual
    // absorption coefficients respectively. KEY stores the selected set.
    live.store(table.live,direct,table.data+EXTINCTION-FLUX,normalization);
    photo.store(table.photo,direct,table.data+MATCH-FLUX,normalization);
}
} // namespace daylight
} // namespace atmosphere
