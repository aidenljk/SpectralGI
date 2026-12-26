#pragma once
// Common wet-domain and no-flux boundary operator for two kinds of
// linear water waves. Point impacts and distributed loads have different
// spatial resolutions but share the same number of degrees of freedom.
#include "surface_grid.h"
#include "dispersion.h"

namespace weather::ripples {
constexpr int B=2*RIPPLE_HALF+1, N=RIPPLE_N, A=RIPPLE_AREA, R=RIPPLE_RATE;

template<int Side> struct Basin {
    static constexpr int rate=N/Side;
    static_assert(N%Side==0 && rate>=4 && Side<=HULL_SIDE,"basin size");
    int x=0,z=0;
    std::array<float,Side*Side> depth{};
    float level=empty;
    bool same(const Basin& b) const {
        return x==b.x && z==b.z && level==b.level && depth==b.depth;
    }
    template<class T> T cell(int u,int v,const std::array<T,Side*Side>& table) const {
        return unsigned(u)<N && unsigned(v)<N ? table[(v/rate)*Side+u/rate] : T{};
    }
    // Start on the emitter's column. An equal water level across a dry
    // embankment does not make the two water bodies connected.
    void survey(const SurfaceAtlas& atlas,int u,int v,float y) {
        auto column=[&](int a,int b)->const SurfaceColumn* {
            const int dx=x+a-atlas.x, dz=z+b-atlas.z;
            return unsigned(dx)<unsigned(atlas.side) && unsigned(dz)<unsigned(atlas.side)
                   ?&atlas.data[dz*atlas.side+dx]:nullptr;
        };
        if(unsigned(u)>=Side || unsigned(v)>=Side) return;
        const auto* center=column(u,v);
        if(!center || center->water==empty || std::abs(center->water-y)>1.25f) return;
        level=center->water;
        std::array<int,Side*Side> queue;
        int head=0,tail=0;
        const auto visit=[&](int a,int b) {
            if(unsigned(a)>=Side || unsigned(b)>=Side || depth[b*Side+a]>0.f) return;
            const auto* c=column(a,b);
            if(!c || c->water==empty || std::abs(c->water-level)>.62f) return;
            // A bridge is not the bed. Use the deep-water limit for a
            // flooded column whose bottom cannot be inferred.
            const float h=c->water-c->solid;
            depth[b*Side+a]=h>0.f?bound(h,.02f,2.f):2.f;
            queue[tail++]=b*Side+a;
        };
        visit(u,v);
        while(head<tail) {
            const int i=queue[head++],a=i%Side,b=i/Side;
            visit(a-1,b); visit(a+1,b); visit(a,b-1); visit(a,b+1);
        }
    }
    void bind(ImpulseTile& out,const WaveField& field) const {
        out.level=level;
        out.rate=rate;
        out.left=float(x-field.cellX)-field.driftX;
        out.top=float(z-field.cellZ)-field.driftZ;
        for(int v=0;v<Side;v++) {
            unsigned row=0;
            for(int u=0;u<Side;u++) if(depth[v*Side+u]>0.f) row|=1u<<u;
            out.wet[v]=row;
        }
    }
};

struct ShoreGraph {
    struct Mirror { int destination,source; };
    std::vector<float> east,south;
    std::vector<Mirror> mirrors;
    float reference=0;
    bool uniform=false;

    template<int Side> void build(const Basin<Side>& s,float fixedDepth=0.f) {
        constexpr int rate=N/Side;
        reference=fixedDepth>0.f?fixedDepth:*std::max_element(s.depth.begin(),s.depth.end());
        mirrors.clear();
        uniform=std::all_of(s.depth.begin(),s.depth.end(),[&](float h){ return h==reference; });
        if(uniform) return;
        std::array<float,Side*Side> factor;
        for(int i=0;i<Side*Side;i++) factor[i]=Dispersion::conductivity(s.depth[i],reference);
        const auto depth=[&](int x,int z){ return s.cell(x,z,factor); };
        east.resize(A); south.resize(A);
        // Harmonic finite-volume coefficients at cell faces. Store each
        // edge once so flux leaving one cell enters its neighbour.
        auto flux=[](float a,float b) { return a*b>0.f?2.f*a*b/(a+b):0.f; };
        for(int z=0;z<N;z++) for(int x=0;x<N;x++) {
            const int i=z*N+x;
            const float a=depth(x,z);
            east[i]=flux(a,depth(x+1,z));
            south[i]=flux(a,depth(x,z+1));
            if(a==0.f) continue;
            // Ghost cells for C2 interpolation, never read by the solver.
            // Reflect both samples on the dry side of a wet-dry boundary.
            if(x>1 && x<N-2 && z>1 && z<N-2) {
                auto ghost=[&](int d) {
                    mirrors.push_back({i+d,i});
                    mirrors.push_back({i+2*d,i-d});
                };
                if(x%rate==0      && depth(x-1,z)==0.f) ghost(-1);
                if(x%rate==rate-1 && depth(x+1,z)==0.f) ghost(1);
                if(z%rate==0      && depth(x,z-1)==0.f) ghost(-N);
                if(z%rate==rate-1 && depth(x,z+1)==0.f) ghost(N);
            }
        }
    }
    void reflect(float* height) const {
        for(const Mirror& g:mirrors) height[g.destination]=height[g.source];
    }

    // X=I-L/(4 r^2). The recurrence can run either forwards (point
    // impulses) or backwards (Clenshaw). In the latter case the caller
    // adds the inhomogeneous term after each step. dst may alias b.
    // Older GCC releases leave the loop scalar at -O2. Keep the
    // optimization local to the stencil and retain strict FP ordering.
    template<bool Open,bool First>
#if defined(__GNUC__) && !defined(__clang__) && __GNUC__ < 12
    __attribute__((optimize("tree-vectorize")))
#endif
    void step(float* dst,const float* __restrict a,const float* b,int start,int end) const {
        for(int z=start;z<end;z++) {
            const int above=z>0?N:0,below=z<N-1?N:0;
            auto cell=[&](int i,int l,int r) {
                if constexpr(Open) {
                    const float adj=(a[i+r]+a[i-l])+(a[i+below]+a[i-above]);
                    dst[i]=First?.25f*adj:.5f*adj-b[i];
                } else {
                    const float p=a[i];
                    const float flux=(east[i]*(a[i+r]-p)+east[i-l]*(a[i-l]-p))+
                                     (south[i]*(a[i+below]-p)+south[i-above]*(a[i-above]-p));
                    dst[i]=First?p+.25f*flux:p+(p-b[i])+.5f*flux;
                }
            };
            cell(z*N,0,1);
            cell(z*N+1,1,1);
            for(int x=2;x<N-2;x++) cell(z*N+x,1,1);
            cell(z*N+N-2,1,1);
            cell(z*N+N-1,1,0);
        }
    }

    template<bool First> void apply(float* dst,const float* a,const float* b,int start=0,int end=N) const {
        if(uniform) step<true,First>(dst,a,b,start,end);
        else step<false,First>(dst,a,b,start,end);
    }
};
} // namespace weather::ripples
