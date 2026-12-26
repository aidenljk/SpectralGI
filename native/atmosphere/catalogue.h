#pragma once
// Host only. The packaged HYG subset is independent of shader modules.
// Cell lists include all overlaps. Sampling one cell is sufficient, even
// for a star whose footprint touches the RA seam or a celestial pole.
#include "../graphics_eval.cuh"
#include "../spectrum.cuh"
#include <algorithm>
#include <cmath>
#include <cstring>
#include <numeric>
#include <stdexcept>
#include <vector>

namespace stellar {
struct Catalog {
    std::vector<unsigned> cells;
    std::vector<StarEntry> entries,unique;
};
// This separate diffuse component has no directional point sources.
// Keep its tightly packed three-byte records local to the resource.
inline std::vector<unsigned> diffuse(const char* data,size_t bytes) {
    unsigned header[4];
    constexpr size_t n=GALAXY_WIDTH*GALAXY_HEIGHT;
    if(!data || bytes!=sizeof(header)+3*n) throw std::invalid_argument("Invalid diffuse sky size");
    std::memcpy(header,data,sizeof(header));
    if(std::memcmp(header,"SGMW",4) || header[1]!=1 || header[2]!=GALAXY_WIDTH || header[3]!=GALAXY_HEIGHT)
        throw std::invalid_argument("Unsupported diffuse sky grid");
    auto* p=reinterpret_cast<const unsigned char*>(data+sizeof(header));
    std::vector<unsigned> grid(n);
    for(size_t i=0;i<n;++i,p+=3) grid[i]=p[0]|(p[1]<<8)|(p[2]<<16);
    return grid;
}

struct Source {
    StarEntry star;
    int left,right,bottom,top;

    template<class Visit> void raster(Visit visit) const {
        for(int v=bottom;v<=top;v++) for(int u=left;u<=right;u++)
            visit(v*STAR_COLS+(unsigned(u)&(STAR_COLS-1)));
    }
};

inline StarEntry entry(float ra,float dec,float magnitude,float bv) {
    const float q=.92f*bv;
    // Ballesteros (2012), equation 14. Extreme colour indices are a
    // temperature approximation, not a stellar atmosphere model.
    const float kelvin=std::clamp(4600.f*(1.f/(q+1.7f)+1.f/(q+.62f)),1800.f,40000.f);
    V xyz=gray(0.f);
    for(int i=361;i<830;i+=2) {
        const float nm=float(i);
        xyz=xyz+cieXYZ(nm)*graphics::thermal(nm,kelvin);
    }
    // Magnitudes set relative integrated visual flux. Choose the
    // flux of magnitude zero in the game's radiance units.
    const float flux=1.1e-6f*std::pow(10.f,-.4f*magnitude);
    const float gain=flux*CIE_Y_INTEGRAL/(2.f*xyz.y);
    const V rgb=xyzToRgbE(xyz*(flux/xyz.y));
    const float r=std::cos(dec);
    return {{r*std::cos(ra),r*std::sin(ra),std::sin(dec),kelvin},{rgb.x,rgb.y,rgb.z,gain}};
}

inline Source source(const F4& a) {
    if(!(a.x>=0.f && a.x<2.f*PI && std::abs(a.y)<=.5f*PI &&
         a.z>=-2.f && a.z<=6.5f && a.w>=-.4f && a.w<=4.f))
        throw std::invalid_argument("Invalid star coordinates, magnitude or colour");
    // Use a spherical cap rather than a fixed number of x neighbours.
    // Epsilon covers chord-vs-angle and single precision rounding.
    constexpr float margin=STAR_RADIUS+.00001f;
    const float scale=STAR_COLS/(2.f*PI);
    const float tilt=std::abs(a.y)+margin;
    const float span=tilt>=.5f*PI?PI:std::asin(std::min(1.f,std::sin(margin)/std::cos(a.y)));
    const int left=int(std::floor((a.x-span)*scale));
    const int right=std::min(left+STAR_COLS-1,int(std::floor((a.x+span)*scale)));
    const int low=std::max(0,int(std::floor((a.y-margin+.5f*PI)*scale)));
    const int high=std::min(STAR_ROWS-1,int(std::floor((a.y+margin+.5f*PI)*scale)));
    return {entry(a.x,a.y,a.z,a.w),left,right,low,high};
}

inline Catalog parse(const char* data,size_t bytes) {
    static_assert(STAR_COLS==2*STAR_ROWS && (STAR_COLS&(STAR_COLS-1))==0);
    if(!data || bytes<16 || std::memcmp(data,"SGST",4)!=0)
        throw std::invalid_argument("Missing stellar catalogue header");
    unsigned header[3];
    std::memcpy(header,data+4,12);
    const unsigned n=header[1];
    if(header[0]!=1 || !n || n>65536 || header[2] || bytes!=16+sizeof(F4)*n)
        throw std::invalid_argument("Unsupported stellar catalogue format or length");
    Catalog catalog;
    catalog.cells.resize(STAR_COLS*STAR_ROWS+1);
    std::vector<Source> input;
    input.reserve(n);
    catalog.unique.reserve(n);
    unsigned references=0;
    for(unsigned i=0;i<n;i++) {
        F4 a;
        std::memcpy(&a,data+16+sizeof(F4)*i,sizeof(F4));
        input.push_back(source(a));
        catalog.unique.push_back(input.back().star);
        input.back().raster([&](unsigned p){ ++catalog.cells[p+1]; ++references; });
        if(references>1024*1024) throw std::invalid_argument("Too many overlapping stars");
    }
    std::partial_sum(catalog.cells.begin(),catalog.cells.end(),catalog.cells.begin());
    catalog.entries.resize(references);
    auto position=catalog.cells;
    for(const Source& s:input)
        s.raster([&](unsigned p){ catalog.entries[position[p]++]=s.star; });
    return catalog;
}

// +X is east, +Z south. At zero hour angle the celestial equator
// crosses the meridian along the local sun path. The pole is fixed by
// the tilt of that plane. No dependence on camera motion or frame time.
inline StarMap orientation(V s,float stars,float rain) {
    StarMap map{};
    const float p=std::hypot(s.y,s.z);
    if(!(p>0.f && s.y<-.042f && stars>0.f)) return map;
    const float ca=-p,sa=-s.x,ct=-s.y/p,st=-s.z/p;
    map.hour0={s.x,s.y,s.z,0.f};
    map.hour6={ca,sa*ct,sa*st,0.f};
    map.north={0.f,st,-ct,0.f};
    map.intensity=stars*smooth01((.055f-s.y)*7.5f)*smooth01((-s.y-.042f)*9.5f)*
                  (1.f-.94f*rain)*(1.f-.62f*rain);
    return map;
}
} // namespace stellar
