#pragma once

#ifndef SG_PRIMARY
#include "water_glint.cuh"
namespace cameraStarts {
struct Start { V origin,dir,weight; Media media; int band; unsigned flags; };

SG bool highlight(const Surface& first,V dir,const Interface& green,bool front,
                  Media medium,V through,Start* starts,int& count,unsigned& seed) {
    // Sun glitter (real time): water's capillary roughness spreads the sun's mirror image into
    // a glossy highlight, evaluated here by next-event estimation, instead of one reflected ray
    // per pixel hitting or missing the 0.27 degree disc (single-pixel sparkles while waves move).
    // The moon gets the same highlight: the reflected walk below never sees the key light's
    // disc (noSun), so whichever light is up needs this substitute, or its reflection is lost.
    KeyLight key=keyLight();
    bool glitter=kind(first.material)==3 && front && !medium.current &&
                 !((params.flags&SUN_ONLY) && !key.sun);
    if(glitter) {
        if(maximum(key.E)>0.f) {
            const V n=unit(green.reflected-dir);
            const auto g=waterGlint::evaluate(n,-dir,green.reflected,key.dir,key.oneMinusCos,
                                              green.fresnel,params.sky.moon);
            if(!(g.power>0.f)) return glitter;
            const V spec=gray(g.power),l=g.direction;
            // Same unbiased roulette as other shadow rays: away from the highlight the ray is rare.
            key.E=key.E*cloudT(first.point,l);
            float keep=fminf(1.f,luminance(spec*key.E)*currentExposure()*25.f);
            // The shadow ray runs in the walk pass (its single call site): a light-only start.
            if(keep>0.f && random01(seed)<keep)
                starts[count++]={offsetPoint(first.point,first.ng,l),l,spec*key.E*through*(1.f/keep),medium,1,START_LIGHT};
        }
    }
    return glitter;
}

// Only a parallel slab returning the ray to air is eligible. Use the
// normal walk mask and reuse its next hit if it is not a smooth water
// boundary. No extra traversal on walls, foliage or a broken shoreline.
// The slab itself has consumed one slot. At most four more are used
// here (fog, glitter, reflection, refraction), leaving room for the
// camera-medium companion. Only one start can consume the cached Hit.
SG void throughPane(int at,V o,V d,V weight,Media air,float distance,bool mirror,
                    Start* starts,int& count,unsigned& seed,Hit& next,int& cached,
                    float& scale,V& tint,float& guideOffset) {
    const unsigned normal=(mirror?0u:START_GUIDE)|START_SKYNEE;
    if(mirror || air.current || d.y>.05f) {
        starts[count++]={o,d,weight,air,1,normal};
        return;
    }
    next=trace(o,d,FAR_RAY,OPTIX_RAY_FLAG_NONE,255u);
    if(next.t>0.f && kind(params.sections[next.instance][next.primitive>>1].material)==3) {
        const Surface pool=unpack(next,o,d);
        if(!pool.contact && pool.coverage<=0.f && !sampledBoundary(pool) && dot3(d,pool.ng)<0.f) {
            const Boundary b=boundary(air,pool.material,true,0u);
            const Interface f=interfaceAt(d,pool.ng,pool.point,pool.material,b,1,
                                          params.camera[C_TIME],params.waves,pool.displaced);
            // Truncate the additional free flight to the water plane. The
            // unscattered branches both contain the segment transmittance.
            const bool haze=params.camera[C_HAZE]>0.f && !(params.flags&SUN_ONLY);
            if(liveFog::active(0u) || haze) {
                const float tau=liveFog::depth(o,d,next.t);
                const float optical=tau+(haze?hazeSigma().z*next.t:0.f);
                if(optical>0.f) {
                    const float q=clampf(-4.f*expm1f(-optical),1.f/64.f,1.f);
                    if(random01(seed)<q) {
                        cached=count;
                        starts[count++]={o,d,weight*(1.f/q),air,1,START_TRACED|START_SCATTERONLY|START_SKYNEE};
                    }
                    weight=weight*expf(-tau)*mediumTransmittance(0u,next.t);
                }
            }
            const bool glitter=highlight(pool,d,f,true,air,weight,starts,count,seed);
            const float r=f.fresnel,t=1.f-r;
            const bool reflect=r>.5f;
            starts[count++]={interfaceOrigin(pool,f.reflected),f.reflected,weight*r,air,1,
                             (reflect?START_GUIDE:0u)|START_SKYNEE|(glitter?START_NOSUN:0u)|START_REFLECT};
            if(t>0.f)
                starts[count++]={interfaceOrigin(pool,f.refracted),f.refracted,weight*(t*f.eta*f.eta),b.next,1,
                                 (reflect?0u:START_GUIDE)|START_SKYNEE};
            opticalRay(at,pool,distance+next.t,reflect,reflect?f.reflected:f.refracted);
            // Only the submerged part of the virtual path is compressed.
            // Keep the compositing depth at the glass, independently.
            scale=reflect?1.f:f.eta;
            tint=weight*(reflect?r:t);
            guideOffset=next.t/scale;
            return;
        }
    }
    cached=count;
    starts[count++]={o,d,weight,air,1,normal|START_TRACED};
}
} // namespace cameraStarts
#endif
