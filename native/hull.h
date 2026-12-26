#pragma once
#include "hull_air.h"
#include <algorithm>
#include <deque>

namespace weather::ripples {
struct Hull {
    using Lake=Basin<HULL_SIDE>;
    std::deque<HullResponse> responses;
    bool mixed=false;
    Aeration air;
    ShoreGraph graph;
    HullPath path;
    Lake basin;
    unsigned stamp=0;
    struct Pixel { int i; float force; };
    struct Source { HullResponse::Series c; int begin,end,degree; };
    std::vector<Pixel> pixels;
    std::vector<Source> sources;
    std::vector<float> work;
    int degree=-1;
    ImpulseTile cached{};

    const HullResponse& response(float h) {
        for(const auto& r:responses) if(h==r.depth && graph.reference==r.reference) return r;
        if(responses.size()==32) responses.pop_front();
        return responses.emplace_back(h,graph.reference);
    }

    void group(int begin,int end,float h,float age) {
        auto& source=sources.emplace_back();
        source.begin=begin;
        source.end=end;
        source.degree=response(h).filter(source.c,age);
        degree=std::max(degree,source.degree);
    }

    void deposit(HullPath::Point pos,HullPath::Point velocity,float age,float dt) {
        const float speed2=velocity[0]*velocity[0]+velocity[1]*velocity[1];
        if(speed2<.000625f) return;
        const float inv=1.f/std::sqrt(speed2),ax=velocity[0]*inv,az=velocity[1]*inv;
        constexpr float r=HULL_RATE;
        const int ix=int(std::floor(pos[0]*r)),iz=int(std::floor(pos[1]*r));
        if(basin.cell(ix,iz,basin.depth)==0) return;
        air.emit(basin,pos,1.f/inv,ax,az,age,dt);
        // A compact hull fitted to a 1.4-block boat. Use a smooth dynamic
        // pressure head that vanishes at rest and saturates at rowing
        // speeds, without pretending to solve the hull's buoyancy.
        constexpr float length=.48f,beam=.26f;
        const float amplitude=dt*.19f*speed2/(speed2+3.f);
        const float bx=.5f/(beam*beam),lx=.5f/(length*length);
        constexpr int radius=int(4*length*r)+1;
        const int begin=int(pixels.size());
        for(int z=iz-radius;z<=iz+radius;z++) for(int x=ix-radius;x<=ix+radius;x++) {
            if(basin.cell(x,z,basin.depth)==0) continue;
            const float u=(x+.5f)/r-pos[0],v=(z+.5f)/r-pos[1];
            const float a=ax*u+az*v,b=az*u-ax*v;
            const float q=lx*a*a+bx*b*b;
            if(q<8.f) pixels.push_back({z*N+x,amplitude*hullGaussian(q)});
        }
        const int end=int(pixels.size());
        if(!mixed) {
            group(begin,end,graph.reference,age);
            return;
        }
        // Every piece of the pressure footprint excites modes using
        // its own bed depth. Group the sparse terms by their kernel.
        const auto depth=[&](Pixel p) { return basin.cell(p.i%N,p.i/N,basin.depth); };
        int i=begin;
        while(i<end) {
            const float h=depth(pixels[i]);
            const auto last=std::partition(pixels.begin()+i,pixels.end(),
                                           [&](Pixel p){ return depth(p)==h; });
            const int next=int(last-pixels.begin());
            group(i,next,h,age);
            i=next;
        }
    }

    // A pressure footprint occupies a small part of the wet domain. Add
    // it directly into the recurrence, without materializing one dense
    // right-hand side per polynomial degree.
    void add(float* __restrict dst,int k) const {
        for(const auto& src:sources) if(k<=src.degree) {
            const float w=src.c[k];
            for(int i=src.begin;i<src.end;i++) dst[pixels[i].i]+=pixels[i].force*w;
        }
    }

    void solve() {
        pixels.clear();
        sources.clear();
        degree=-1;
        path.integrate([&](auto p,auto v,float t,float dt){ deposit(p,v,t,dt); });
        // Clenshaw evaluates sum_j T_j(X) b_j for *all* positions and
        // times at once. b_j is already a sum of weighted footprints.
        // Only two fields are live in addition to the source coefficients.
        work.assign(2*A,0.f);
        float* a=work.data(),*b=a+A;
        // X couples nearest neighbours only. Each recurrence expands
        // the support of the pressure by at most one row on either side.
        // Both buffers started at zero. Never skip a nonzero coefficient.
        if(degree>0) {
            int first=A,last=0;
            for(const auto& pixel:pixels) {
                first=std::min(first,pixel.i);
                last=std::max(last,pixel.i);
            }
            first/=N;
            last=last/N+1;
            add(a,degree);
            for(int k=degree-1;k>0;--k) {
                first=std::max(0,first-1);
                last=std::min(N,last+1);
                graph.apply<false>(b,a,b,first,last);
                add(b,k);
                std::swap(a,b);
            }
        }
        graph.apply<true>(cached.height,a,nullptr);
        for(int i=0;i<A;i++) cached.height[i]-=b[i];
        add(cached.height,0);
        graph.reflect(cached.height);
    }

    // Same frozen trajectory and wet basin => reuse the solution. Counters
    // invalidate displaced geometry even when the clock and pointer stay
    // fixed, e.g. a graphics extension edits the hull in a paused shot.
    unsigned sample(ImpulseTile& out,const SurfaceAtlas& atlas,const WaveField& field,const float* camera) {
        HullPath next;
        Lake water;
        if(!next.read(camera,field,atlas,water)) return 0;
        if(!water.same(basin) || !path.same(next) || air.strength!=camera[C_WHITECAPS]) {
            air.reset(camera[C_WHITECAPS]);
            if(!water.same(basin)) {
                basin=water;
                // A remote deep cell entering a moving window must
                // never retune all waves next to a boat in shallow water.
                const float h=*std::max_element(basin.depth.begin(),basin.depth.end());
                mixed=std::any_of(basin.depth.begin(),basin.depth.end(),
                                  [=](float d){ return d>0.f && d!=h; });
                graph.build(basin,mixed?2.f:h);
            }
            path=next;
            solve();
            if(!++stamp) ++stamp;
        }
        if(degree<0) return 0;
        out=cached;
        basin.bind(out,field);
        return stamp;
    }
};
} // namespace weather::ripples
