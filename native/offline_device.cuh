#pragma once
#define SPECTRALGI_OPTIX
#include <optix.h>
#include <optix_device.h>
#include "optics.cuh"

extern "C" { __constant__ Params params; }
#include "scene.cuh"
#include "offline.cuh"

// look: a ray that looks at the scene (camera chain, connection to the camera): foliage as drawn (scene.cuh VIS_LOOK)
// sort: shader execution reordering before the caller shades the hit (scene.cuh trace); the walks' own segments ask for it
struct OptixTracer {
    Hit probe(V o,V d,float tmax) const { return trace(o,d,tmax,OPTIX_RAY_FLAG_NONE,RAY_PROBE); }
    Hit closest(V o,V d,float tmax,bool look=false,bool sort=false) const { return trace(o,d,tmax,OPTIX_RAY_FLAG_NONE,look?255u:RAY_LIGHT,sort); }
};

#define BI (*params.offline)
// Tile-local Adaptive: the mode of the 16x16 tile holding a pixel in this iteration (1 when no tile map is set).
constexpr int ADAPT_TILE=16;
SG int tileOfPixel(int x,int y) { return (y/ADAPT_TILE)*BI.tilesX+x/ADAPT_TILE; }
SG int pixelMode(int x,int y) { return BI.tileMode?int(BI.tileMode[tileOfPixel(x,y)]):1; }

#include "adaptive_moments.cuh"
#include "adaptive_probes.h"

SG int candidateSlots() {
    return params.width*adaptiveProbes::rows(params.height,BI.probeShift);
}
SG int candidateSlot(int x,int y) {
    return adaptiveProbes::index(x,y,params.width,params.height,BI.probeShift,BI.seed);
}
SG int candidateSlot(int at) {
    return BI.probeShift?candidateSlot(at%params.width,at/params.width):at;
}

// A reconnecting sample has no final colour until the neighbouring splats
// arrive. Record the complete estimate once. Adding the own part first
// and then a difference of squares loses precision and counts a spurious
// maximum when a large positive component cancels a negative component.
SG void recordPtEstimate(int at,int tile,V c) {
#ifdef SG_AUDIT_PATH
    // Positive k: ordinary PT. Negative k: includes reconnected lanes.
    const bool linked=BI.reconImage && (!BI.tileRecon || BI.tileRecon[tile]);
    pathAudit::estimate(at,c,int(BI.tileK[tile])*(linked?-1:1));
#endif
    if(!BI.measureOnly) {
        F4& a=BI.sum[at]; a.x+=c.x; a.y+=c.y; a.z+=c.z; a.w+=1.f;
        F4& q=BI.sumSq[at]; q.x+=c.x*c.x; q.y+=c.y*c.y; q.z+=c.z*c.z; q.w+=1.f;
    }
    if(BI.candStats) {
        const int slot=candidateSlot(at);
        if(slot<0) return;
        candAdd(BI.candStats+CAND_STRIDE*size_t(slot),c);
        if(BI.tileMoments) {
            float* t=BI.tileMoments+ADAPT_MOMENTS*(2*size_t(tile));
            const float span=BI.probeShift?float(adaptiveProbes::span(at/params.width,params.height,BI.probeShift)):1.f;
            atomicAdd(t,span*luminance(c)); atomicAdd(t+1,span);
        }
    }
}
