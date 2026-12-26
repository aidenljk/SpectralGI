#pragma once
#include "../transport/atmosphere_span.cuh"

// The RGB walk already samples homogeneous channels. The grey collision
// races them independently, so its survival factor cancels on a sampled
// segment. Deterministic connections still need the full transmittance.
namespace liveFog {
SG bool active(unsigned medium) {
    if(!medium) return params.camera[C_FOG]>0.f || params.waves.mist.count;
    return kind(medium)==3 && params.waves.bubbles.count && !(params.flags&SUN_ONLY);
}
SG heightFog::Column column(V p,V d) {
    return {p.y-params.camera[C_FOG_Y], d.y, params.camera[C_FOG_SCALE], params.camera[C_FOG]};
}
SG float depth(V p,V d,float limit,unsigned medium=0u) {
    if(medium) return kind(medium)==3?mist::depth(params.waves.bubbles,p,d,limit):0.f;
    float tau=0.f, a,b;
    if(params.camera[C_FOG]>0.f) {
        const auto c=column(p,d);
        if(layerInterval(c,p,d,limit,a,b)) tau=heightFog::depth(c,a,b);
    }
    if(params.waves.mist.count) tau+=mist::depth(params.waves.mist,p,d,limit);
    return tau;
}
SG float transmission(V p,V d,float limit,unsigned medium) {
    return expf(-depth(p,d,limit,medium));
}
struct Random { unsigned& seed; float next() { return random01(seed); } };
// If the unscattered path is already accounted for, truncate the first
// exponential to the total optical length. Concatenate the column and
// the droplet kernels. A column miss consumes its depth. A hit restarts
// an independent race among droplets before that point.
SG float event(V p,V d,float limit,unsigned& seed,float& phase,float chance=1.f,unsigned medium=0u) {
    float t=heightFog::miss, budget=-1.f;
    if(chance<1.f) budget=-log1pf(-random01(seed)*chance);
    if(medium) {
        Random rng{seed};
        phase=.845f;
        return kind(medium)==3?mist::collision(params.waves.bubbles,p,d,limit,rng,budget):heightFog::miss;
    }
    if(params.camera[C_FOG]>0.f) {
        const auto c=column(p,d);
        float a,b;
        if(layerInterval(c,p,d,limit,a,b)) {
            t=heightFog::sample(c,a,b,budget<0.f?-log1pf(-random01(seed)):budget);
            if(budget>=0.f)
                budget=t<heightFog::miss?-1.f:fmaxf(0.f,budget-heightFog::depth(c,a,b));
        }
    }
    if(params.waves.mist.count) {
        Random rng{seed};
        const float drop=mist::collision(params.waves.mist,p,d,fminf(t,limit),rng,budget);
        if(drop<heightFog::miss) {
            phase=mist::anisotropy;
            return drop;
        }
    }
    phase=params.camera[C_FOG_G];
    return t;
}
SG V shadow(unsigned medium,V p,V d,float distance,bool finite) {
    const V colour=mediumTransmittance(medium,finite?distance:openDepth(medium));
    const float limit=finite?distance:medium?openDepth(medium):heightFog::miss;
    return active(medium)?colour*transmission(p,d,limit,medium):colour;
}
} // namespace liveFog
