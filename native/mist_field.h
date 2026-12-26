#pragma once
// Stationary injection at each impact and two advecting scales of fine
// droplets. Reconstruct from absolute time for offline replay and scrubbing.
// This is a sparse model of entrainment, separate from the resolved parcels.
#include "optics.cuh"
#include "surface_grid.h"
#include "weather_record.h"

namespace weather::plume {
struct Kernel {
    V centre,radius;
    float density;
    unsigned serial;
};

inline void pack(std::vector<MistNode>& nodes,Kernel* first,Kernel* last) {
    if(first==last) return;
    if(last-first==1) {
        const V c=first->centre,r=first->radius;
        nodes.push_back({c.x,c.y,c.z,first->density,1.f/r.x,1.f/r.y,1.f/r.z,0});
        return;
    }
    V lo=gray(1e30f),hi=gray(-1e30f);
    for(Kernel* p=first;p<last;++p) {
        const V a=p->centre-p->radius,b=p->centre+p->radius;
        lo=vec(fminf(lo.x,a.x),fminf(lo.y,a.y),fminf(lo.z,a.z));
        hi=vec(fmaxf(hi.x,b.x),fmaxf(hi.y,b.y),fmaxf(hi.z,b.z));
    }
    const unsigned i=unsigned(nodes.size());
    // Conservative expansion covers the rounding in the reciprocal axes.
    lo=lo-gray(.00025f); hi=hi+gray(.00025f);
    nodes.push_back({lo.x,lo.y,lo.z,0.f,hi.x,hi.y,hi.z,0});
    const V side=hi-lo;
    const int longest=side.x>=side.z && side.x>=side.y?0:side.z>=side.y?2:1;
    Kernel* mid=first+(last-first)/2;
    std::nth_element(first,mid,last,[&](const Kernel& a,const Kernel& b) {
        const V d=a.centre-b.centre;
        const float x=longest==0?d.x:longest==1?d.y:d.z;
        return x==0.f?a.serial<b.serial:x<0.f;
    });
    pack(nodes,first,mid);
    pack(nodes,mid,last);
    nodes[i].skip=unsigned(nodes.size());
}

inline void build(std::vector<MistNode>& nodes,const SurfaceAtlas& atlas,const SurfaceGrid& grid,
                  float clock,V wind,bool pool=true,const std::vector<FogVolume>& local={}) {
    nodes.clear();
    std::vector<Kernel> kernels;
    for(const auto& v:local) if(v[6]>0.f)
        kernels.push_back({vec(v[0],v[1],v[2]),vec(v[3],v[4],v[5]),v[6],unsigned(kernels.size())});
    if(pool) for(const auto& s:atlas.falls.sheets) {
        const float power=cascade::strength(s),amount=power*power;
        const bool x=cascade::alongX(s);
        const float sign=cascade::sign(s);
        const V outward=x?vec(sign,0,0):vec(0,0,sign);
        const V tangent=x?vec(0,0,1):vec(1,0,0);
        for(int i=int(s.start);i<int(s.end);++i) {
            const int ix=x?int(s.edge):i,iz=x?i:int(s.edge);
            const V origin=vec(grid.x+ix,s.pool,grid.z+iz)+tangent*.5f;
            auto emit=[&](V p,float width,float height,float depth,float density) {
                const V r=x?vec(depth,height,width):vec(width,height,depth);
                kernels.push_back({p,r,density,unsigned(kernels.size())});
            };
            emit(origin+outward*(.13f+.22f*power)+vec(0,.18f*power,0),
                 .9f,.35f+.51f*power,.35f+.52f*power,.21f*amount);
            // Wrap before adding the per-site phase. Large absolute
            // clocks must not quantize neighbouring plumes together.
            const float phase=cascade::fraction(clock*.5f)+cascade::randomCell(atlas.x+ix,atlas.z+iz);
            for(int k=0;k<2;++k) {
                // Two raised-cosine windows give continuous births and
                // deaths. The advective drift vanishes at the injection.
                const float t=cascade::fraction(phase+.5f*k);
                const float fade=.5f-.5f*cosf(2.f*PI*t);
                const float rise=power*(.27f+1.65f*t);
                const V p=origin+outward*(.18f+power*1.06f*t)+vec(0,rise,0)+wind*(t*t);
                emit(p,.72f+.57f*t,.51f+.59f*t,.53f+.72f*t,
                     amount*.138f*fade/(1.f+2.f*t));
            }
        }
    }
    if(kernels.empty()) return;
    nodes.reserve(kernels.size()*2-1);
    pack(nodes,kernels.data(),kernels.data()+kernels.size());
}
} // namespace weather::plume
