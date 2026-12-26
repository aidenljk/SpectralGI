#pragma once
#include "shared.h"
#include <algorithm>
#include <array>
#include <cmath>
#include <tuple>

// Classify the unit quads produced by the vanilla and Sodium fluid meshers.
// Both can publish a second face with opposite winding. A traced face is
// already two-sided. At equal distance the selected winding would otherwise
// depend on the acceleration structure, including for a camera medium probe.
namespace waterMesh {
inline bool contact(const Quad& q) {
    const unsigned id=q.v[0].rgba>>24;
    return id==1 || id==2 || id==3 || id==6;
}
struct Face {
    unsigned id;
    int x,z;
    // For a horizontal or sloping top, store heights in x+2*z corner
    // order. For a wall, store the two lows followed by the two highs.
    std::array<float,4> y;
    // 0 = top, 1 = constant x wall, 2 = constant z wall.
    int wall;
    bool front,shared;
    float plane;
    auto key() const { return std::tie(z,x,wall,plane,y); }
    bool level() const { return !wall && y[0]==y[1] && y[0]==y[2] && y[0]==y[3]; }
};

inline bool describe(const Quad& q,unsigned id,Face& f) {
    if((q.material&255u)!=3u) return false;
    float x=q.v[0].x,z=q.v[0].z,r=x,b=z;
    for(const auto& v:q.v) {
        if(!(v.x>=0 && v.x<=16 && v.z>=0 && v.z<=16 && v.y>=0 && v.y<=16)) return false;
        x=std::min(x,v.x); z=std::min(z,v.z); r=std::max(r,v.x); b=std::max(b,v.z);
    }
    f={id,int(x),int(z),{},0,false,contact(q),0.f};
    if(r>x && b>z) {
        if(x!=f.x || z!=f.z || r-x!=1.f || b-z!=1.f) return false;
        unsigned corners=0;
        int area=0;
        for(int k=0;k<4;++k) {
            const auto& v=q.v[k];
            const auto& w=q.v[(k+1)%4];
            const float u=v.x-x,t=v.z-z;
            if((u!=0.f && u!=1.f) || (t!=0.f && t!=1.f) ||
               std::abs(v.x-w.x)+std::abs(v.z-w.z)!=1.f) return false;
            const int i=int(u)+2*int(t);
            corners|=1u<<i;
            f.y[i]=v.y;
            area+=int(t*(w.x-x)-u*(w.z-z));
        }
        f.front=area>0;
        return corners==15 && std::abs(area)==2;
    }
    const bool east=r==x;
    if(east ? z!=f.z || b-z!=1.f : x!=f.x || r-x!=1.f) return false;
    f.wall=east?1:2;
    f.plane=east?x:z;
    const float edge=std::round(f.plane),inset=f.plane-edge;
    // The liquid mesh sits just inside the block. This gives the
    // outward side even if a renderer changes emission order.
    if(std::abs(inset)>.01f) return false;
    if(east) f.x=int(edge); else f.z=int(edge);
    int count[2]{};
    float area=0.f;
    for(int k=0;k<4;++k) {
        const auto& v=q.v[k];
        const auto& w=q.v[(k+1)%4];
        const float u=east?v.z-z:v.x-x,t=east?w.z-z:w.x-x;
        if((u!=0.f && u!=1.f) || count[int(u)]>=2) return false;
        f.y[int(u)+2*count[int(u)]++]=v.y;
        area+=v.y*t-w.y*u;
    }
    for(int i=0;i<2;++i) {
        if(f.y[i]>f.y[i+2]) std::swap(f.y[i],f.y[i+2]);
        if(f.y[i+2]<=f.y[i]) return false;
    }
    if(std::abs(std::abs(area)-(f.y[2]+f.y[3]-f.y[0]-f.y[1]))>1.e-4f) return false;
    f.front=(east?area:-area)*(inset==0.f?-1.f:inset)<0.f;
    return true;
}
} // namespace waterMesh
