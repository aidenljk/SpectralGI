#pragma once
// Secondary airborne whitewater. Resolved drops have two refracting
// interfaces. Fine airborne foam uses a rough closure when the exit face
// is too close to distinguish reliably from the ray offset.
#include "optics.cuh"
#include "surface_grid.h"

namespace weather::spray {
struct Flight {
    V origin, velocity;
    float age, radius;
    float duration() const { return 2.f*velocity.y/cascade::gravity; }
    V point(float t) const {
        return origin+velocity*t-vec(0,.5f*cascade::gravity*t*t,0);
    }
    V speed(float t) const { return velocity-vec(0,cascade::gravity*t,0); }
};

// Per-slot phase is stationary. The launch velocity is redrawn at the
// beginning of each second for that slot. Flights last less than a second,
// so a fixed number of slots suffices at arbitrary playback times.
inline Flight launch(unsigned site,unsigned slot,float clock,V start,V outward,V tangent,V wind,
                     float impact,float footprint) {
    unsigned seed=hash32(site^hash32(slot+0x9e3779b9u));
    const int second=int(floorf(clock));
    const float t=(clock-second)-random01(seed);
    const int tick=second-(t<0.f);
    const unsigned cycle=unsigned((tick%WEATHER_CYCLE+WEATHER_CYCLE)%WEATHER_CYCLE);
    seed=hash32(seed^cycle*0x517cc1b7u);
    const float a=random01(seed);
    const float up=impact*(.055f+.236f*a*a);
    const float away=impact*(.027f+.135f*random01(seed));
    const float side=(random01(seed)-.5f)*.19f*impact;
    const float u=random01(seed);
    const float r=.045f+.17f*random01(seed);
    const float size=random01(seed);
    const float radius=footprint*(.0035f+.0115f*size*size);
    return {start+outward*r+tangent*u,outward*away+tangent*side+vec(0,up,0)+wind,
            t<0.f?t+1.f:t,radius};
}

// Subdivide a spherical octant before the velocity stretch. Every pair
// of triangles remains a single quad in the same winding as terrain.
// Store inverse-transformed vertex normals without normalizing: their
// barycentric interpolation is the gradient of the ellipsoid.
struct Parcel {
    std::vector<Quad>& mesh;
    V p,u,v,n,speed;
    float age,life,radius,stretch;
    unsigned material;
    static unsigned component(float x) {
        return unsigned(std::clamp(x,-1.f,1.f)*511.f+512.f);
    }
    Vertex vertex(V a,float s,float t) const {
        const V d=u*a.x+v*a.y;
        const V x=p+d*(radius/stretch)+n*(a.z*radius*stretch);
        const V g=d+n*(a.z/(stretch*stretch));
        unsigned normal=component(g.x)|(component(g.y)<<10)|(component(g.z)<<20);
        return {x.x,x.y,x.z,s,t,normal};
    }
    void patch(V a,V b,V c,V d,int levels) const {
        if(levels==0) {
            mesh.push_back({{vertex(a,speed.x,speed.y),vertex(b,speed.z,age),
                             vertex(c,life,p.x),vertex(d,p.y,p.z)},material});
            return;
        }
        V x=unit(a+b),y=unit(b+c),z=unit(c+d),w=unit(d+a),m=unit(a+c);
        patch(a,x,m,w,levels-1);
        patch(x,b,y,m,levels-1);
        patch(m,y,c,z,levels-1);
        patch(w,m,z,d,levels-1);
    }
};

inline void encode(std::vector<Quad>& out,const Flight& f,float shutter,int levels=0) {
    const float life=f.duration(), t=f.age;
    if(t<=0.f || t>=life) return;
    const float radius=f.radius*smooth01(14.f*fminf(t,life-t));
    if(radius<.0008f) return;
    const V p=f.point(t),v=f.speed(t);
    const V n=unit(v);
    const V axis=fabsf(n.y)<.85f?vec(0,1,0):vec(1,0,0);
    const V u=unit(cross3(n,axis));
    // Keep the side-on projected area fixed as the shutter opens.
    const float stretch=sqrtf(fminf(4.f,1.f+.38f*shutter*sqrtf(dot3(v,v))/radius));
    // Cauchy's mean projected area equals one quarter of surface area.
    // Fit the square root of the coarse/refined area ratio for aspect
    // ratios 1..4. Avoid changes in optical density at LOD boundaries.
    const float a=1.f-1.f/(stretch*stretch);
    const float scale=levels==0?1.f:levels==1?.8154f+.0122f*a*a:.7612f+.0185f*a*a;
    // A grazing chord shorter than the origin offset would strand
    // the path inside a fictitious infinite water column. Test the
    // minor radius before faceting, consistently at all mesh levels.
    const unsigned material=radius/stretch>=.0032f?LIQUID_DROP:SPRAY_MATERIAL;
    Parcel parcel{out,p,u,cross3(n,u),n,v,t,life,radius*scale,stretch,material};
    constexpr V x{1,0,0},y{0,1,0},z{0,0,1};
    const V ring[4]={x,y,-x,-y};
    for(int i=0;i<4;++i) parcel.patch(ring[i],-z,ring[(i+1)&3],z,levels);
}

inline unsigned key(int x,int z,int axis) {
    return hash32(unsigned(x)*0x3193c185u^unsigned(z)*0x1b56c4e9u^unsigned(axis)*0xc2b2ae35u);
}

struct Controls {
    V eye,wind;
    float clock,shutter;
    bool offline;
};
inline void generate(std::vector<Quad>& out,const SurfaceAtlas& atlas,const SurfaceGrid& grid,
                     const Controls& c) {
    out.clear();
    size_t length=0;
    for(const auto& s:atlas.falls.sheets) length+=size_t(s.end-s.start);
    if(!length) return;
    // Restrict pathological artificial reservoirs as well as ordinary
    // falls. Preserve total projected area when clustering nearby sites.
    constexpr int rate=160;
    // Limit each grade to about a million quads even for a camera
    // above an enormous dam. Keep offline tessellation independent of
    // distance, including for particles seen through a mirror.
    const int detail=length<=102?2:length<=409?1:0;
    const size_t budget=c.offline?(262144u>>(2*detail)):65536u;
    const unsigned stride=unsigned((length+budget-1)/budget);
    const unsigned count=unsigned(std::min<size_t>(rate,budget/std::min(length,budget)));
    const float footprint=sqrtf(float(rate)/count);
    size_t first=0;
    for(const auto& s:atlas.falls.sheets) {
        const bool x=cascade::alongX(s);
        const float sign=cascade::sign(s);
        const V outward=x?vec(sign,0,0):vec(0,0,sign);
        const V tangent=x?vec(0,0,1):vec(1,0,0);
        const float power=cascade::strength(s);
        const float impact=std::min(15.f,cascade::speed(s.crest-s.pool));
        for(int i=int(s.start);i<int(s.end);++i) {
            if((first++)%stride) continue;
            const int ix=x?int(s.edge):i,iz=x?i:int(s.edge);
            const unsigned site=key(atlas.x+ix,atlas.z+iz,s.axis);
            const V p=vec(grid.x+ix,s.pool,grid.z+iz);
            const V delta=p+tangent*.5f-c.eye;
            const float distance=sqrtf(dot3(delta,delta));
            const float fade=c.offline?1.f:1.f-smooth01((distance-26.f)/34.f);
            if(fade<=0.f) continue;
            const int levels=c.offline?detail:std::min(detail,distance<3.6f?2:distance<11.f?1:0);
            const float gain=fade*(.25f+.75f*power)*footprint*sqrtf(float(stride));
            for(unsigned j=0;j<count;++j) {
                const Flight f=launch(site,j,c.clock,p,outward,tangent,c.wind,impact,gain);
                if(f.age>=f.duration()) continue;
                const V q=f.point(f.age);
                const float u=cascade::across(s,f.origin,grid);
                if(cascade::outward(s,q,grid)<=0 || !cascade::connected(s,q,grid,u)) continue;
                encode(out,f,c.shutter,levels);
            }
        }
    }
}
} // namespace weather::spray
