#pragma once
// The air-side mist and submerged clouds use separate hierarchies.
// Only liquid segments see the latter. Source positions are reconstructed
// at the requested subframe, without a history buffer or a time step.
#include "mist_field.h"
#include "hull_response.h"

namespace weather::entrainment {
using plume::Kernel;
inline void jets(std::vector<Kernel>& out,const SurfaceAtlas& atlas,const SurfaceGrid& grid,
                 float clock,float gain) {
    for(const auto& s:atlas.falls.sheets) {
        const float power=cascade::strength(s);
        if(!(power>0.f)) continue;
        const bool x=cascade::alongX(s);
        const float sign=cascade::sign(s);
        const V outward=x?vec(sign,0,0):vec(0,0,sign);
        const V tangent=x?vec(0,0,1):vec(1,0,0);
        const float reach=.31f+.92f*power,load=gain*power*power;
        for(int i=int(s.start);i<int(s.end);++i) {
            const int ix=x?int(s.edge):i,iz=x?i:int(s.edge);
            const V p=vec(grid.x+ix,s.pool,grid.z+iz)+tangent*.5f;
            auto add=[&](V q,float width,float height,float depth,float density) {
                const V r=x?vec(depth,height,width):vec(width,height,depth);
                if(density>0.f) out.push_back({q,r,density,unsigned(out.size())});
            };
            // Two overlapping quadrature nodes per metre avoid a row
            // of isolated bright spots on the block centres. Stretch
            // the core under the moving sheet at fixed integrated load.
            const int wx=atlas.x+ix,wz=atlas.z+iz;
            const float u=float((x?wz:wx)&255)+.5f;
            const float v=float((x?wx:wz)&63)+64.f*cascade::fraction(clock/32.f);
            for(float lane:{-.25f,.25f}) {
                const float curl=cascade::noise(.75f*(u+lane),v)-.5f;
                const float stretch=1.f+.58f*curl;
                add(p+tangent*lane+outward*(.11f+.16f*power+.12f*curl)-vec(0,.27f*reach*stretch,0),
                    .76f,.77f*reach*stretch,.31f+.22f*power,1.625f*load/stretch);
            }
            // A pair of diffuse parcels dives and rises to vent. Their
            // complementary weights sum to one at every time.
            const float phase=cascade::fraction(clock*.5f)+cascade::randomCell(wx,wz);
            for(int k=0;k<2;k++) {
                const float t=cascade::fraction(phase+.5f*k);
                const float lift=4.f*t*(1.f-t);
                const float fade=.5f-.5f*cosf(2.f*PI*t);
                const float a=.60f+.32f*t,b=.30f+.31f*t,c=.31f+.65f*t;
                const float lateral=lift*.52f*(cascade::noise(u+.3f,v+t)-.5f);
                const V q=p+tangent*lateral+outward*(.22f+(.40f+power)*t)-vec(0,reach*(.18f+.74f*lift),0);
                add(q,a,b,c,.36f*load*fade/(a*b*c));
            }
        }
    }
}

inline void wake(std::vector<Kernel>& out,const ripples::HullPath& path,
                 const ImpulseTile& tile,float gain) {
    // Integrate emission per metre, including the taper at the oldest
    // station. Each element dilutes as the occupied volume expands.
    path.integrate([&](auto x,auto v,float age,float dt) {
        const float speed=sqrtf(v[0]*v[0]+v[1]*v[1]);
        if(!(speed>1.25f)) return;
        const float onset=smooth01((speed-1.25f)/2.75f);
        const float spread=1.f-std::exp(-2.25f*age);
        const float amount=gain*dt*speed*onset*std::exp(-1.55f*age);
        const V axis=vec(v[0]/speed,0,v[1]/speed);
        const V across=vec(axis.z,0,-axis.x);
        const float z=fmaxf(.025f,.11f+.22f*onset*spread-.17f*age);
        const V p=vec(x[0],tile.level-z,x[1]);
        auto add=[&](V q,float radius,float height,float mass) {
            const int i=int(floorf(q.x)),j=int(floorf(q.z));
            if(unsigned(i)>=HULL_SIDE || unsigned(j)>=HULL_SIDE || !(tile.wet[j]&(1u<<i))) return;
            const float density=mass/(radius*radius*height);
            if(density>1.e-6f) out.push_back({q+vec(tile.left,0,tile.top),vec(radius,height,radius),
                                             density,unsigned(out.size())});
        };
        const V bow=p+axis*(.38f+.16f*spread),side=across*(.52f+.87f*spread);
        const float width=.32f+.23f*spread,depth=.24f+.17f*spread;
        add(bow+side,width,depth,.094f*amount);
        add(bow-side,width,depth,.094f*amount);
        add(p-axis*(.60f-.42f*spread),.52f+.35f*spread,depth,.145f*amount);
    });
}

inline void build(std::vector<MistNode>& nodes,const BubbleField& sources,const WaveField& waves,
                  const SurfaceAtlas& atlas,const ripples::HullPath* path,const ImpulseTile* tile) {
    std::vector<Kernel> kernels;
    for(const auto& v:sources.volumes) if(v[6]>0.f)
        kernels.push_back({vec(v[0],v[1],v[2]),vec(v[3],v[4],v[5]),v[6],unsigned(kernels.size())});
    if(sources.falls>0.f && waves.falls.offset)
        jets(kernels,atlas,waves.surface,waves.clock,sources.falls);
    if(sources.wake>0.f && path && tile)
        wake(kernels,*path,*tile,sources.wake);
    nodes.clear();
    if(kernels.empty()) return;
    nodes.reserve(kernels.size()*2-1);
    plume::pack(nodes,kernels.data(),kernels.data()+kernels.size());
}
} // namespace weather::entrainment
