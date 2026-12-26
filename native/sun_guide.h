#pragma once
#include <algorithm>
#include <array>
#include <cmath>
#include "shared.h"

namespace sgi::sunGuide {

constexpr int count=GUIDE_DISC*GUIDE_DISC;
using Grid=std::array<float,count>;

// The device samples the exact intervals in this CDF, including the
// rounding of each bin. The independent uniform component covers the
// thin rim and all bins with zero mass. Reject invalid training data.
inline bool distribution(const float* weights,Grid& cdf,int minimum=16) {
    double total=0;
    int inside=0,scored=0;
    auto in=[](int i) {
        const int x=2*(i%GUIDE_DISC)+1-GUIDE_DISC, y=2*(i/GUIDE_DISC)+1-GUIDE_DISC;
        return x*x+y*y<=GUIDE_DISC*GUIDE_DISC;
    };
    for(int i=0;i<count;++i) if(in(i)) {
        if(!std::isfinite(weights[i]) || weights[i]<0.f) return false;
        ++inside;
        total+=weights[i];
        scored+=weights[i]>0.f;
    }
    if(!(total>0) || scored<minimum) return false;
    double c=0;
    for(int i=0;i<count;++i) {
        if(in(i)) c+=(1.0-GUIDE_FLOOR)*weights[i]/total+GUIDE_FLOOR/inside;
        cdf[i]=float(c);
    }
    for(float& v:cdf) v=float(v/c);
    return true;
}

struct Direction { double x,y,z; };
inline double dot(Direction a,Direction b) { return a.x*b.x+a.y*b.y+a.z*b.z; }
inline Direction cross(Direction a,Direction b) {
    return {a.y*b.z-a.z*b.y,a.z*b.x-a.x*b.z,a.x*b.y-a.y*b.x};
}
inline Direction normalized(Direction p) {
    const double len=std::sqrt(dot(p,p));
    if(!(len>0)) return {};
    return {p.x/len,p.y/len,p.z/len};
}

// Only a proposal. The camera is projected onto the solar launch plane
// at the disc centre. The device traces the sampled direction and uses
// the same CDF to evaluate every forward and reverse density.
inline bool camera(const float* view,const float* center,float radius,float atmosphere,Grid& cdf) {
    Direction eye={view[0]-center[0],view[1]-center[1],view[2]-center[2]};
    Direction forward={view[3],view[4],view[5]};
    Direction n=normalized({view[C_SUN],view[C_SUN+1],view[C_SUN+2]});
    if(!(dot(n,n)>.5)) return false;
    if(n.y<=0) n={-n.x,-n.y,-n.z}; // moon
    const auto tangent=normalized(cross(std::abs(n.y)<.9?Direction{0,1,0}:Direction{1,0,0},n));
    const auto bitangent=cross(n,tangent);
    const double R=std::max(double(radius),std::sqrt(dot(eye,eye))+atmosphere)+16;
    const double bin=2*R/GUIDE_DISC;
    const double x=dot(eye,tangent), y=dot(eye,bitangent);
    const double dx=dot(forward,tangent),dy=dot(forward,bitangent);
    const double cone=std::clamp(double(view[12])*std::sqrt(1+double(view[13])*view[13]),.15,1.5);
    Grid w{};
    for(int i=0;i<count;++i) {
        const double px=(i%GUIDE_DISC+.5)*bin-R-x,py=(i/GUIDE_DISC+.5)*bin-R-y;
        auto lobe=[&](double reach,double scale) {
            const double u=px-reach*dx,v=py-reach*dy;
            const double r=std::max(scale,.6*bin);
            const double q=r*r+u*u+v*v;
            return (r*r)/(q*q);
        };
        w[i]=float(.45*lobe(2,6)+.40*lobe(15,8+10*cone)+.15*lobe(64,16+45*cone));
    }
    return distribution(w.data(),cdf);
}

} // namespace sgi::sunGuide
