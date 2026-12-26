#pragma once
#include "../optics.cuh"
#include <algorithm>
#include <array>
#include <cmath>
#include <vector>

namespace lunar {
// Approximate the illuminated region with circular patches for the live
// water reflection. The original, bilinearly filtered map remains intact
// for the visible disc, shadow samples and all spectral paths. Cache the
// fit once per phase, independently of camera orientation or angular size.
inline void appendCaps(std::vector<float>& map) {
    struct Point { float x,y,w; };
    constexpr int block=4;
    static_assert(MOON_SIDE%block==0);
    std::vector<Point> points;
    points.reserve((MOON_SIDE/block)*(MOON_SIDE/block));
    double flux=0.,mx=0.,my=0.;
    for(int y=0;y<MOON_SIDE;y+=block) for(int x=0;x<MOON_SIDE;x+=block) {
        const float u=(x+.5f*block)*(2.f/MOON_SIDE)-1.f;
        const float v=(y+.5f*block)*(2.f/MOON_SIDE)-1.f;
        if(u*u+v*v>1.f) continue;
        float w=0.f;
        for(int j=0;j<block;++j) for(int i=0;i<block;++i) w+=map[(y+j)*MOON_SIDE+x+i];
        if(w<=0.f) continue;
        mx+=w*u; my+=w*v; flux+=w;
        points.push_back({u,v,w});
    }
    std::array<F4,MOON_CAPS> caps{};
    auto put=[&] {
        for(auto c:caps) map.insert(map.end(),{c.x,c.y,c.z,c.w});
    };
    if(!(flux>0.)) {
        caps[0]={0.f,0.f,1.f,1.f};
        put();
        return;
    }
    // Work in equal-area disc coordinates. Seed from the centre of
    // radiance and fill the brightest, most distant regions first.
    caps[0]={float(mx/flux),float(my/flux),1.f,1.f};
    auto distance2=[](Point p,F4 c) {
        const float x=p.x-c.x,y=p.y-c.y;
        return x*x+y*y;
    };
    for(int j=1;j<MOON_CAPS;++j) {
        float best=-1.f;
        for(auto p:points) {
            float d=5.f;
            for(int k=0;k<j;++k) d=std::min(d,distance2(p,caps[k]));
            const float score=d*std::sqrt(p.w);
            if(score>best) { best=score; caps[j]={p.x,p.y,0.f,0.f}; }
        }
    }
    for(int step=0;step<14;++step) {
        struct Moments { double w,x,y,r; };
        std::array<Moments,MOON_CAPS> sum{};
        for(auto p:points) {
            int nearest=0;
            float d=5.f;
            for(int k=0;k<MOON_CAPS;++k) {
                const float e=distance2(p,caps[k]);
                if(e<d) { d=e; nearest=k; }
            }
            auto& m=sum[nearest];
            m.w+=p.w; m.x+=p.w*p.x; m.y+=p.w*p.y;
            m.r+=p.w*(p.x*p.x+p.y*p.y);
        }
        for(int k=0;k<MOON_CAPS;++k) {
            const auto m=sum[k];
            if(!(m.w>0.)) { caps[k].w=0.f; continue; }
            const double x=m.x/m.w,y=m.y/m.w;
            // A uniformly lit disc has E[r^2] = R^2/2. Keep the
            // energy and centroid of each group even where caps overlap.
            const double r2=2.*std::max(1.e-8,m.r/m.w-x*x-y*y);
            caps[k]={float(x),float(y),float(r2),float(m.w/flux)};
        }
    }
    put();
}
} // namespace lunar
