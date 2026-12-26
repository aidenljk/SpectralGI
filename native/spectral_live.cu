// Interactive wavelength transport. The same estimator, interfaces, medium
// tracking and sampling hooks as photo mode, compiled without guide training,
// merging, equiangular probes or recursive diffuse branching. The ordinary
// camera pass owns jitter, the primary hit, motion, depth and reconstruction.
#define SPECTRALGI_OPTIX
#define SPECTRALGI_REALTIME
#define SPECTRALGI_PACKET
#include <optix.h>
#include <optix_device.h>
#include "optics.cuh"

extern "C" { __constant__ Params params; }
#include "scene.cuh"

// This value is inlined at compile time. Only the listed dynamic fields
// survive dead code elimination. There is no mutable offline render job.
SG OfflineParams interactiveSettings() {
    OfflineParams p{};
    p.rgbTable=params.offline->rgbTable;
    p.strict=1;
    p.maxDepth=params.flags&REFERENCE?0:params.flags&GI?max(1,params.bounces):1;
    p.rrDepth=(params.flags&(SPECTRAL_BALANCED|SPECTRAL_FAST)) && !(params.flags&REFERENCE)?1:3;
    p.bsdfSplits=1;
    p.lightSamples=1;
    p.clampRadiance=params.flags&NO_NEE?-1.f:0.f;
#ifndef SG_TRANSMIT
    p.cameraSplit=params.offline->cameraSplit;
    p.waveSplit=2;
#endif
    p.waveCrn=1;
    p.dispersion=p.waterDispersion=(params.flags&DISPERSION)!=0;
    p.volumes=1;
    p.fogDensity=params.camera[C_FOG];
    p.fogHeight=params.camera[C_FOG_Y];
    p.fogFalloff=params.camera[C_FOG_SCALE];
    p.fogAnisotropy=params.camera[C_FOG_G];
    p.waterGuide=params.offline->waterGuide;
    p.waterTurbidity=aquatic::LiveLoading;
    p.cameraMedium=params.liveMedium;
    for(int i=0;i<3;i++) p.sceneCenter[i]=params.camera[i];
    p.sceneRadius=fmaxf(96.f,params.camera[C_RADIUS]);
    return p;
}
#define OFF interactiveSettings()
#include "offline.cuh"
#include "transport/packet_sequence.h"

SG unsigned pixelSeed(unsigned pixel) {
    return hash32(pixel*0x9e3779b9u^hash32(unsigned(params.frame)*0x85ebca6bu+0x17fc2f4du));
}

// All phases use the original camera pixel. A queue index changes
// with launch order and capacity, and has no temporal identity.
SG detector::Sampler liveSamples(unsigned pixel) {
    return detector::Sampler(pixel,0x628dbd1au,unsigned(params.frame));
}

struct LiveTracer {
    const detector::Sampler& samples;
    Wavelengths packet(unsigned& seed) const {
        const unsigned bits=detector::packetBits(samples);
#ifdef SG_TRANSMIT
        const unsigned index=optixGetLaunchIndex().x;
        // balancedPacket and weightedPacket both use the high two bits
        // for the lane rotation. Preserve the rule and its sub-bin jitter.
        // The scalar estimator needs the same quarter weight as its parent.
        const unsigned lane=(bits-((index%4)<<22))&0xffffffu;
        Wavelengths w=pathWavelengths(float(lane)*(1.f/16777216.f));
        w.pdf[0]*=4.f;
        return w;
#else
        const auto& queue=params.offline->transmission;
        const unsigned index=optixGetLaunchIndex().x;
        randomWord(seed); // reserve the original draw for stream continuity
        const Wavelengths w=pathWavelengths(float(bits)*(1.f/16777216.f));
        // The reflection starts with the RNG left by the last transmitted
        // lane. It still uses the complete original *camera* packet.
        if(queue.phase==TransmissionQueue::Reflect) seed=__float_as_uint(queue.packets[index].lane[3].w);
        return w;
#endif
    }
    Hit primary() const {
        const unsigned* h=params.starts[optixGetLaunchIndex().x].hit;
        return {__uint_as_float(h[0]),h[1],h[2],h[3]};
    }
    Hit probe(V o,V d,float tmax) const { return trace(o,d,tmax,OPTIX_RAY_FLAG_NONE,RAY_PROBE); }
    Hit closest(V o,V d,float tmax,bool look=false,bool sort=false) const {
        return trace(o,d,tmax,OPTIX_RAY_FLAG_NONE,look?255u:RAY_LIGHT,sort);
    }
};
#ifdef SG_TRANSMIT
extern "C" __global__ void __raygen__transmit() {
    const unsigned index=optixGetLaunchIndex().x;
    const auto& queue=params.offline->transmission;
    if(index/4>=min(params.startCount[1],queue.capacity)) return;
    auto& p=queue.packets[index/4];
    auto& pool=p.pool[index%4];
    const bool reflected=queue.phase==TransmissionQueue::Pool;
    if(reflected && !(pool.weight>0.f)) return;
    if(!reflected) pool.weight=0.f;
    const F4 input=p.lane[index%4];
    unsigned seed=reflected?__float_as_uint(input.w):p.seed;
    const auto samples=liveSamples(params.starts[p.start].pixel);
    const V o=reflected?read3(pool.origin):color3(p.origin);
    const V d=reflected?read3(pool.direction):color3(input);
    const Media medium=reflected?Media{}:Media{p.medium,p.outer};
    V c=offlineSample(LiveTracer{samples},o,d,medium,seed,nullptr,&samples);
    if(reflected) c=c+color3(input);
    p.lane[index%4]=four(finite3(c),__uint_as_float(seed));
}
#else
extern "C" __global__ void __raygen__spectral() {
    const unsigned index=optixGetLaunchIndex().x;
    const auto& queue=params.offline->transmission;
    const bool reflect=queue.phase==TransmissionQueue::Reflect;
    if(index>=(reflect?min(params.startCount[1],queue.capacity):params.startCount[0])) return;
    const PathStart& q=params.starts[reflect?queue.packets[index].start:index];
    unsigned seed=pixelSeed(q.pixel);
    const Media medium={q.media[0],q.media[1]};
    const auto samples=liveSamples(q.pixel);
    const V c=offlineSample(LiveTracer{samples},read3(q.origin),read3(q.dir),medium,seed,nullptr,&samples);
    // There is exactly one writer per pixel per launch. Do not clamp
    // negative spectral contributions before reference accumulation.
    const unsigned pixel=q.pixel;
    V sum=gray(0.f);
    if(reflect) {
        sum=color3(params.accum[pixel]);
        for(int i=0;i<4;++i) sum=sum+color3(queue.packets[index].lane[i]);
    }
    params.accum[pixel]=four(finite3(sum+c),0.f);
}
#endif
