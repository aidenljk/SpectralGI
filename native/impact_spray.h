#pragma once
// Deterministic free flight over a connected water patch. Reconstruct
// each parcel from its age. No previous draw call or particle buffer.
#include "spray.h"
#include "ripples.h"

namespace weather::spray {

inline bool wet(const ImpulseTile& patch,V p) {
    const float x=p.x-patch.left,z=p.z-patch.top;
    const int side=RIPPLE_N/patch.rate;
    return x>=0 && x<side && z>=0 && z<side && (patch.wet[int(z)]&(1u<<int(x)));
}

inline void deposit(std::vector<Quad>& out,const ImpulseTile& patch,const Controls& c,Flight f) {
    if(f.age<=0 || f.age>=f.duration()) return;
    const V p=f.point(f.age);
    if(!wet(patch,f.origin) || !wet(patch,p)) return;
    const float distance=c.offline?0.f:sqrtf(dot3(p-c.eye,p-c.eye));
    if(distance>=36.f) return;
    f.radius*=1.f-smooth01((distance-16.f)/20.f);
    encode(out,f,c.shutter,c.offline||distance<3.6f?2:distance<11.f?1:0);
}

inline void bow(std::vector<Quad>& out,const ImpulseTile& patch,const ripples::HullPath& path,
                const Controls& c) {
    // Slot phases repeat every second. Change their launch parameters
    // at birth, keeping them stable in flight and across the time wrap.
    const int second=int(floorf(c.clock));
    for(unsigned i=0;i<208;i++) {
        unsigned seed=hash32(0x4fd82bb7u^i);
        float t=(c.clock-second)-random01(seed);
        const int birth=second-int(t<0.f);
        if(t<0.f) t+=1.f;
        if(t>.84f) continue;
        ripples::HullPath::Point x{},v{};
        if(!path.atAge(t,x,v)) continue;
        const float speed=sqrtf(v[0]*v[0]+v[1]*v[1]);
        if(speed<=1.25f) continue;
        seed=hash32(seed^unsigned((birth+WEATHER_CYCLE)%WEATHER_CYCLE)*0x517cc1b7u);
        const float size=smooth01((speed-1.25f)/2.75f)*sqrtf(path.gain);
        const float s=fminf(speed,5.75f);
        const float r=random01(seed),a=random01(seed);
        const float radius=(.0036f+.009f*r*r)*size;
        const float up=(.22f+.47f*a*a)*s;
        if(2.f*up<cascade::gravity*t) continue;
        const V forward=vec(v[0]/speed,0,v[1]/speed);
        const float side=i&1u?-1.f:1.f;
        const V outward=vec(forward.z*side,0,-forward.x*side);
        const float along=.22f+.35f*random01(seed),across=.58f+.09f*random01(seed);
        const V launch=vec(patch.left+x[0],patch.level+.024f,patch.top+x[1])+forward*along+outward*across;
        const float drift=(.05f+.25f*random01(seed))*s;
        const float fan=(.11f+.28f*random01(seed))*s;
        const V velocity=forward*drift+outward*fan+vec(0,up,0)+c.wind;
        deposit(out,patch,c,{launch,velocity,t,radius});
    }
}

inline void splash(std::vector<Quad>& out,const ImpulseTile& patch,const Wake& event,
                   const WaveField& waves,const Controls& c) {
    if(!(event.age>0 && event.age<.94f && event.strength>.09f)) return;
    const int bx=waves.cellX+int(floorf(event.x+waves.driftX));
    const int bz=waves.cellZ+int(floorf(event.z+waves.driftZ));
    const float power=sqrtf(fminf(event.strength,2.5f));
    const unsigned site=key(bx,bz,7);
    for(unsigned i=0;i<104;i++) {
        unsigned seed=hash32(site^(i*0xa81647bdu));
        const float t=event.age-.08f*random01(seed);
        if(t<=0.f) continue;
        const float a=random01(seed),up=power*(.7f+1.85f*a*a);
        if(2.f*up<cascade::gravity*t) continue;
        const float angle=2.f*PI*random01(seed);
        const V outward=vec(cosf(angle),0,sinf(angle));
        const float distance=.07f+.22f*random01(seed);
        const V launch=vec(event.x,patch.level+.016f,event.z)+outward*distance;
        const V velocity=outward*(power*(.34f+1.25f*random01(seed)))+vec(0,up,0)+c.wind;
        float r=random01(seed);
        deposit(out,patch,c,{launch,velocity,t,power*(.0032f+.0084f*r*r)});
    }
}

inline void local(std::vector<Quad>& out,const ripples::Field& field,const WaveField& waves,
                  const Controls& c) {
    if(!waves.impulses) return;
    for(int i=0;i<waves.wakes;i++)
        if(field.tiles[i].level!=empty) splash(out,field.tiles[i],waves.wake[i],waves,c);
    if(waves.hullStamp) bow(out,field.tiles.back(),field.hull->path,c);
}
} // namespace weather::spray
