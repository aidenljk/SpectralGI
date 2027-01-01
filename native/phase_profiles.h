#pragma once
// Host-only factor expansion for both the CPU and GPU tables. Project
// through the renderer's observer under equal energy. The cloud deck
// also has a separate projection for each sky's incident spectrum.
#include "spectrum.cuh"
#include "rain_data.h"
#include "cloud_phase_data.h"
#include "ice_phase_data.h"
#include <algorithm>
#include <array>
#include <cmath>

namespace phaseTable {
template<size_t Bands>
inline std::array<V,Bands> observerWeights(bool ice) {
    static_assert(Bands==95);
    std::array<V,Bands> observer{};
    for(int k=0;k<470;++k) {
        const float band=ice?cloudDrops::iceBand(360.5f+k):0.f;
        const int a=ice?int(band):k/5;
        const float t=ice?band-a:(k%5+.5f)*.2f;
        const V w=xyzToRgbE(cieXYZ(360.5f+k))*(1.f/CIE_Y_INTEGRAL);
        observer[a]=observer[a]+w*(1.f-t);
        observer[a+1]=observer[a+1]+w*t;
    }
    return observer;
}

template<size_t Bands,size_t Angles,size_t Rank,size_t Rows,class Transform>
void expand(size_t radius,const float (&scale)[Rank],const short (&weights)[Rank][Rows],
            const short (&basis)[Rank][Angles],float (&table)[Bands][Angles],
            F4 (&rgb)[Angles],Transform reconstruct,bool ice=false) {
    static_assert(Bands==95 && Rows%Bands==0);
    constexpr size_t sizes=Rows/Bands;
    const auto observer=observerWeights<Bands>(ice);
    V integrated[Angles]{};
    for(size_t l=0;l<Bands;++l) {
        auto& row=table[l];
        std::fill_n(row,Angles,0.f);
        for(size_t k=0;k<Rank;++k) {
            const float coeff=scale[k]*weights[k][l*sizes+radius];
            for(size_t j=0;j<Angles;++j) row[j]+=coeff*basis[k][j];
        }
        reconstruct(row);
        for(size_t j=0;j<Angles;++j) integrated[j]=integrated[j]+observer[l]*row[j];
    }
    for(size_t j=0;j<Angles;++j) rgb[j]=four(integrated[j],0.f);
}
} // namespace phaseTable

namespace rainfall {
using Tables=std::array<RainProfile,RAIN_PROFILES>;

inline void expand(Tables& tables) {
    using namespace rain_data;
    static_assert(sizeof(weights[0])/sizeof(short)==RAIN_PROFILES*RAIN_WAVELENGTHS);
    for(int r=0;r<RAIN_PROFILES;++r)
        phaseTable::expand(r,scale,weights,basis,tables[r].phase,tables[r].rgb,
                           [](auto& row){ for(float& x:row) x*=x; });
}
} // namespace rainfall

namespace cloudDrops {
using Tables=std::array<CloudProfile,profiles>;

using IceTables=std::array<CloudProfile,2>; // rough, smooth

template<size_t N,class Scale,class Weights,class Basis,class Grid>
inline void decodeOne(CloudProfile& profile,size_t r,const Scale& scale,const Weights& weights,
                      const Basis& basis,Grid grid,bool ice) {
    static_assert(sizeof(weights[0])/sizeof(short)==N*wavelengths);
    // Integrate the linearly interpolated phase over solid angle.
    // These are the exact weights for the nonuniform polar grid.
    constexpr double pi=3.14159265358979323846;
    double area[angles]{};
    for(int j=1;j<angles;++j) {
        const double a=grid(j-1)*(pi/180.),b=grid(j)*(pi/180.);
        const double mean=(std::sin(b)-std::sin(a))/(b-a);
        area[j-1]+=2.*pi*(std::cos(a)-mean);
        area[j]+=2.*pi*(mean-std::cos(b));
    }
    phaseTable::expand(r,scale,weights,basis,profile.phase,profile.neutral,[&](auto& row){
        double sum=0.;
        for(int j=0;j<angles;++j) {
            row[j]=std::exp(row[j]);
            sum+=row[j]*area[j];
        }
        const float norm=float(1./sum);
        for(float& x:row) x*=norm;
    },ice);
}

template<size_t N,class Scale,class Weights,class Basis,class Grid>
inline void decode(std::array<CloudProfile,N>& tables,const Scale& scale,const Weights& weights,
                   const Basis& basis,Grid grid,bool ice) {
    for(size_t r=0;r<N;++r) decodeOne<N>(tables[r],r,scale,weights,basis,grid,ice);
}

inline void expand(Tables& tables) {
    using namespace cloud_phase_data;
    decode(tables,scale,weights,basis,degrees,false);
}
inline void expand(IceTables& tables) {
    using namespace ice_phase_data;
    decode(tables,scale,weights,basis,iceDegrees,true);
}

// Convex mixtures preserve the integral at every wavelength.
inline void blend(const CloudProfile& a,const CloudProfile& b,float t,CloudProfile& out) {
    if(t==0.f || t==1.f) {
        out=t==0.f?a:b;
        return;
    }
    for(int l=0;l<wavelengths;++l) for(int j=0;j<angles;++j)
        out.phase[l][j]=(1.f-t)*a.phase[l][j]+t*b.phase[l][j];
    for(int j=0;j<angles;++j)
        out.neutral[j]=four(mix3(color3(a.neutral[j]),color3(b.neutral[j]),t),0.f);
}

inline void interpolate(const Tables& tables,float radius,CloudProfile& out) {
    static_assert(profiles==3);
    const int i=radius<=effective[1]?0:1;
    const float t=sat(float((radius-effective[i])/(effective[i+1]-effective[i])));
    blend(tables[i],tables[i+1],t,out);
}
} // namespace cloudDrops
