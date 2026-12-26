#pragma once
// CPU only. Form a unit-mean angular emission profile for each lunar
// phase once. Light sampling, visibility, reflections and the display
// pass all use the same bilinear reconstruction.
#include "../optics.cuh"
#include "lunar_glints.h"
#include <algorithm>
#include <array>
#include <cmath>
#include <cstring>
#include <mutex>
#include <stdexcept>
#include <vector>

namespace lunar {
constexpr int SIZE=MOON_SIDE*MOON_SIDE, LIT_PHASES=7;
inline std::vector<unsigned char> parse(const char* src,size_t bytes) {
    unsigned head[4];
    if(!src || bytes!=sizeof(head)+LIT_PHASES*SIZE) throw std::invalid_argument("Invalid lunar surface size");
    std::memcpy(head,src,sizeof(head));
    if(std::memcmp(src,"SGLU",4) || head[1]!=2 || head[2]!=MOON_SIDE || head[3]!=LIT_PHASES)
        throw std::invalid_argument("Unsupported lunar surface format");
    const auto* first=reinterpret_cast<const unsigned char*>(src+sizeof(head));
    return {first,first+LIT_PHASES*SIZE};
}

// Integrate the bilinear reconstruction, including its half cells at
// the clamped image boundary. Each texel is a separable linear tent.
// Only basis functions intersecting the limb need a partial integral.
inline double coverage(int x,int y) {
    constexpr int n=MOON_SIDE,r=n/2;
    const double u=x+.5-r,v=y+.5-r,q=u*u+v*v;
    if(q<(r-1.5)*(r-1.5)) return 1.;
    if(q>(r+1.5)*(r+1.5)) return 0.;
    auto primitive=[&](double t) {
        t=std::clamp(t,-1.,1.);
        if((x==0 && t<0) || (x==n-1 && t>0)) return t;
        return t*(1.-.5*std::abs(t));
    };
    auto row=[&](double t) {
        const double z=v+t;
        if(std::abs(z)>=r) return 0.;
        const double span=std::sqrt(r*r-z*z);
        const double w=(y==0 && t<0) || (y==n-1 && t>0)?1.:1.-std::abs(t);
        return w*(primitive(span-u)-primitive(-span-u));
    };
    constexpr int steps=64;
    double sum=0;
    for(int j=-steps;j<steps;++j) sum+=row((j+.5)/steps);
    return sum/steps;
}

inline std::vector<float> bake(const std::vector<unsigned char>& surface,int phase) {
    if(surface.size()!=LIT_PHASES*SIZE || unsigned(phase)>7) throw std::invalid_argument("Missing lunar profile");
    // The new moon has zero incident power. Keep a neutral pattern so a
    // custom key can opt back into a finite light, even on that night.
    std::vector<float> values(SIZE,1.f);
    if(phase==4) return values;
    // The source has one square-root encoded, terrain-shadowed plane
    // per illuminated phase. There is no runtime terrain traversal.
    const int plane=phase>4?phase-1:phase;
    double energy=0;
    for(int i=0;i<SIZE;++i) {
        const float root=surface[LIT_PHASES*i+plane]*(1.f/255.f);
        const float radiance=root*root;
        energy+=radiance*coverage(i%MOON_SIDE,i/MOON_SIDE);
        values[i]=radiance;
    }
    if(!(energy>0.)) throw std::invalid_argument("Empty lunar surface");
    const float scale=float((.25*3.141592653589793*SIZE)/energy);
    for(float& x:values) x*=scale;
    return values;
}

struct Surface {
    std::vector<unsigned char> data;
    std::array<std::vector<float>,8> profiles;
    std::once_flag init[8];

    const float* profile(int phase) {
        if(unsigned(phase)>7) throw std::invalid_argument("Unknown lunar phase");
        std::call_once(init[phase],[&] {
            auto values=bake(data,phase);
            if(phase!=4) appendCaps(values);
            profiles[phase]=std::move(values);
        });
        return profiles[phase].data();
    }
};

// Orient the sub-Earth meridian perpendicular to the game's orbital
// plane. A camera crossing the zenith must not flip the disc.
inline LunarDisc orient(V axis,int phase,const float* data) {
    const float p=std::hypot(axis.y,axis.z);
    const V north=p>1.e-6f?vec(0.f,axis.z/p,-axis.y/p):vec(0.f,0.f,-1.f);
    const V east=cross3(axis,north);
    return {data,four(east,0.f),four(north,0.f),four(axis,0.f),phase,0};
}
} // namespace lunar
