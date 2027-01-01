#pragma once
#include "../water_link.cuh"

// Density per unit area with which light sampling from a point of that light-grid cell picks a
// point of the emitter face a BSDF path hit; 0 if the cell cannot select the face. Faces are
// matched by integer (instance, quad) identity, exact at any world coordinate.
SG float emitterAreaPdf(int cell,const Surface& hit) {
    if(cell<0) return 0.f;
    if(params.groupedLights) {
        const int i=emitterIndexOf(hit.instance,hit.quad);
        if(i<0) return 0.f;
        const float area=params.emitters[i].corner.w;
        return area>0.f?localEmitterProbability(cell,i)/area:0.f;
    }
    const LightSlot* slots=params.lightCells+cell*LIGHT_SLOTS;
    for(int k=0;k<LIGHT_SLOTS && slots[k].index!=0xffffffffu;++k) {
        const Emitter& e=params.emitters[slots[k].index];
        if(__float_as_uint(e.ident.x)==hit.instance && __float_as_uint(e.ident.y)==hit.quad)
            return e.corner.w>0.f?slotProbability(slots,k)/e.corner.w:0.f;
    }
    return 0.f;
}

// Evaluate the very same connection for RIS, ReSTIR (including the target
// at reused receivers) and BSDF hits. The full area density lives on the
// emitter. Projection is the solid angle per unit lamp area, including
// the normal of the lamp but not the radiance change across the interface.
struct LampPoint {
    V point,normal,L,wi;
    float d2,projection;
    bool turns;
};
SG bool wetLamp(const Emitter& e) { return kind(__float_as_uint(e.ident.z))==3; }
SG bool projectLamp(const Emitter& e,V p,bool wet,LampPoint& s) {
    const V d=s.point-p;
    s.d2=dot3(d,d);
    if(s.d2<1e-6f || e.corner.w<=0.f) return false;
    float h;
    s.turns=!(params.flags&REFERENCE) && waterLink::plane(params.waves.surface,p,s.point,wet,wetLamp(e),h);
    if(s.turns) {
        const auto path=waterLink::solve(p,s.point,h,indexOf(3u,1));
        s.wi=path.start;
        s.projection=-dot3(s.normal,path.end)*path.spread;
        s.L=s.L*path.transmission;
    } else {
        s.wi=d*rsqrtf(s.d2);
        s.projection=-dot3(s.normal,s.wi)/s.d2;
    }
    return s.projection>0.f;
}
SG bool onLamp(const Emitter& e,V p,bool wet,float r0,float r1,float r2,LampPoint& s) {
    const auto coord=emitterPoint(e,r0,r1,r2,s.point,s.normal);
    // Both legs of a mean-plane water connection have the same component signs as the
    // displacement. A face pointing away on all axes has zero projected area for either
    // proposal. Test before reading the emission texture and solving Snell's equation.
    const V signs=s.normal*(s.point-p);
    if(signs.x>=0.f && signs.y>=0.f && signs.z>=0.f) return false;
    s.L=emitterRadiance(e,coord);
    return maximum(s.L)>0.f && projectLamp(e,p,wet,s);
}
SG bool sampleEmitter(int cell,V p,bool wet,unsigned& seed,LampPoint& s,float& pdf) {
    if(cell<0) return false;
    const LightSlot* slots=params.lightCells+cell*LIGHT_SLOTS;
    const float u=random01(seed);
    float choice;
    const int index=sampleLocalLight(slots,u,seed,choice);
    if(index<0 || !(choice>0.f)) return false;
    const Emitter& e=params.emitters[index];
    const float r0=random01(seed),r1=random01(seed),r2=random01(seed);
    if(!onLamp(e,p,wet,r0,r1,r2,s)) return false;
    pdf=choice/(e.corner.w*s.projection);
    return true;
}

SG float waterHitWeight(const Surface& light,V p,bool wet,int cell,bool restir,float pdf) {
    if(cell<0) return 1.f;
    const bool submerged=(params.sections[light.instance][light.quad].v[0].rgba>>24)==3u;
    float h;
    if(!waterLink::plane(params.waves.surface,p,light.point,wet,submerged,h)) return 1.f;
    const float area=emitterAreaPdf(cell,light);
    if(!(area>0.f)) return 1.f;
    const auto path=waterLink::solve(p,light.point,h,indexOf(3u,1));
    const float projection=-dot3(light.ng,path.end)*path.spread;
    if(!(projection>0.f)) return 1.f;
    return restir?0.f:powerHeuristic(pdf,area/projection);
}
