#pragma once
#include "../shared.h"
// CUDA arguments shared with the renderer. A direction index enumerates the
// zenith and the unsigned azimuth relative to the local solar meridian.
namespace atmosphere {
constexpr int LIVE_W=192,LIVE_H=120,PHOTO_W=512,PHOTO_H=288;
constexpr int LIVE_GROUPS=5,PHOTO_GROUPS=11;
constexpr float TWILIGHT=.22f,POWER=1.4f;
constexpr int ONE_NM=471,SUBDIVISIONS=40,FINE=(ONE_NM-1)*SUBDIVISIONS+1;

// One contiguous buffer shared with Embree. Solar irradiance has a .025 nm
// step. The direct beam uses 1 nm optical data. The smooth sky transfer
// functions use multiple groups of three wavelength ordinates. Locations
// VIEW and above are indexed by direction, first RGB, then one F4 per group.
constexpr int FLUX=AIR_X*AIR_H, EXTINCTION=FLUX+(FINE+3)/4, MATCH=EXTINCTION+ONE_NM;
constexpr int KEY=MATCH+ONE_NM, DECK=KEY+1, SOIL=DECK+1, MOON=SOIL+1, BEAM=MOON+1;
// Deck transmission shares the beam rows. Retain the unprojected
// downward irradiance groups immediately before their RGB projection.
// The extra incident spectrum has not yet passed through the atmosphere.
// A finite segment may see its own lunar column, different from BEAM.w.
constexpr int LUNAR_LIGHT=BEAM+ONE_NM, IRRADIANCE=LUNAR_LIGHT+ONE_NM;
constexpr int DIFFUSE=IRRADIANCE+PHOTO_GROUPS, VIEW=DIFFUSE+1;
struct Group {
    F4 medium[3];   // Rayleigh, aerosol multiplier, ozone, hemispherical ground albedo
    F4 response[3]; // integral of solar irradiance times observer and wavelength basis
};
struct Tables {
    F4 data[KEY-FLUX];
    Group live[LIVE_GROUPS], photo[PHOTO_GROUPS];
};

struct Weight { float r,m; };
struct Grid {
    int heights,suns,zeniths,azimuths;
    int segments,orders,width,height;
    float turbidity=0.f,eye=0.f,sun=0.f;
    const F4* columns=nullptr;
    Weight* matrix=nullptr;
    F4 *first=nullptr,*radiance=nullptr,*source=nullptr,*irradiance=nullptr,*view=nullptr;
    F4 *key=nullptr,*ground=nullptr;
    Group band{};
    int group=0,groups=0;
    float deck=0.f,moon=0.f;
};
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
#define SG_AIR_LAYOUT __host__ __device__ constexpr
#else
#define SG_AIR_LAYOUT constexpr
#endif
SG_AIR_LAYOUT Grid resolution(bool detailed) {
    return detailed ? Grid{36,97,24,16,44,12,PHOTO_W,PHOTO_H} : Grid{18,49,16,12,22,7,LIVE_W,LIVE_H};
}
// A reduced angular grid below horizontal. Separate incident sky
// and sun on a unit-albedo ground from atmospheric path radiance.
SG_AIR_LAYOUT int localOffset(int width,int height,int groups) {
    return VIEW+width*height*(1+groups)+width*(1+height/2)*(3+groups);
}
SG_AIR_LAYOUT int storage(bool detailed,bool ground=false) {
    const auto g=resolution(detailed);
    const int groups=detailed?PHOTO_GROUPS:LIVE_GROUPS;
    // Two beam integrals per altitude for the Sun, then the RGB field
    // and its spectral groups. Two lunar integrals follow this field.
    const int end=localOffset(g.width,g.height,groups)+g.heights*(4+g.azimuths*g.zeniths*(1+groups));
    // The optional tail stores the two hemispherical ground terms. Its
    // presence never changes the layout of the directional air sources.
    return ground?end+2*g.width*(1+g.height/2)*groups:end;
}
#undef SG_AIR_LAYOUT
#ifndef __CUDACC_RTC__
const Tables& daylightTables();
#endif
} // namespace atmosphere
