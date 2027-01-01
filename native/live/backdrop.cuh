#pragma once
#include "raster.h"
#include "dome.cuh"
#include "atmosphere/stars.cuh"
#include "atmosphere/glow.cuh"
#include "mist.cuh"

// Unobstructed sky is deterministic. Reconstructing it as noisy incident
// radiance can leave rectangular brightness steps in smooth lunar halos.
// Sample the same angular field at output resolution, before metering,
// bloom, precipitation and the programmable post stage. Keep the original
// reconstruction wherever it could contain jittered surface coverage.
namespace backdrop {
SG bool open(const DomeDisplay& a,int x,int y) {
    return a.depth[min(a.height-1,max(0,y))*a.width+min(a.width-1,max(0,x))]>=raster::skyThreshold;
}

// A near-horizon cone can cover multiple cloud texels in a single
// pixel. Integrating only the lunar relief leaves scan lines on the
// brighter crest of a cloud. Share the very same quadrature with the
// exposure recovery in post.cu to keep the ratio stable.
struct MoonBeam {
    V eye;
    float center;
    bool resample;
    __device__ __forceinline__ float eval(const CloudShadow& s,const LunarDisc& m,V d) const {
        const float t=resample?cloud::transmission(s,eye,d):center;
        return t*lunar::profile(m,d);
    }
};
SG MoonBeam moonBeam(const CloudShadow& shadow,V eye,V d,float footprint) {
    const bool refine=shadow.samples && fabsf(shadow.base-eye.y)*shadow.scale*
                shadow.width*footprint>.25f*d.y*d.y;
    return {eye,shadow.samples && !refine?cloud::transmission(shadow,eye,d):1.f,refine};
}

// A distant sun or moon can be only two pixels across. Integrate the
// projected aperture on the rim without relying on DLSS temporal jitter.
SG V disc(const DomeDisplay& a,V d,int x,int y,float limit) {
    const V s=unit(read3(a.camera+C_SUN)), axis=s.y>0.f?s:-s;
    const float om=s.y>0.f?SUN_1MC:lunar::aperture(a.sky.moon.axis.w);
    const float r=sqrtf(2.f*om), footprint=a.camera[12]*(1.f/a.outH+a.camera[13]/a.outW);
    const V delta=d-axis;
    const float d2=dot3(delta,delta);
    if(d2>(r+footprint)*(r+footprint)) return gray(0.f);
    const auto& moon=a.sky.moon;
    const auto sample=moonBeam(a.sky.shadow,read3(a.camera),d,moon.values?footprint:0.f);
    const V radiance=color3(a.sky.map[a.sky.width*a.sky.height])*(1.f/(2.f*PI*om));
    const V beam=reconstructionInput(color3(a.sky.map[a.sky.width*a.sky.height])*(sample.center/(2.f*PI*om)),limit);
    const bool inside=r>footprint && d2<(r-footprint)*(r-footprint);
    if(inside && !moon.values) return beam;
    if(inside && r>MOON_SIDE*footprint && !sample.resample)
        return reconstructionInput(radiance*sample.eval(a.sky.shadow,moon,d),limit);
    V sum=gray(0.f);
    constexpr int side=6;
    #pragma unroll 1
    for(int i=0;i<side*side;i++) {
        const V ray=rayDirectionSized(a.camera,x+(i%side+.5f)/side,y+(i/side+.5f)/side,a.outW,a.outH);
        const V shift=ray-axis;
        if(dot3(shift,shift)<=2.f*om)
            sum=sum+(moon.values?reconstructionInput(radiance*sample.eval(a.sky.shadow,moon,ray),limit):beam);
    }
    return sum*(1.f/(side*side));
}

SG void pixel(const DomeDisplay& a,int x,int y) {
    const int rx=int((x+.5f)*(a.width/float(a.outW))),ry=int((y+.5f)*(a.height/float(a.outH)));
    if(!open(a,rx,ry)) return;
    for(int j=-1;j<=1;j++) for(int i=-1;i<=1;i++)
        if((i||j) && !open(a,rx+i,ry+j)) return;
    const V d=rayDirectionSized(a.camera,x+.5f,y+.5f,a.outW,a.outH);
    // A miss can still see light scattered by the waterfall.
    if(a.mist.count && mist::any(a.mist,read3(a.camera),d,1.e30f)) return;
    const float adapted=a.exposure?a.exposure[0]:0.f;
    const float gain=a.manual>0.f?a.manual:(adapted>0.f?adapted:.83f);
    V sky=cloudDrops::background(a.sky,d)+disc(a,d,x,y,64.f/gain);
    if(stellar::visible(a.sky,d))
        sky=sky+stellar::display(a.sky,d,stellar::footprint(a.camera,d,a.outW,a.outH));
    if(a.sky.displayGlow && d.y>0.f) {
        const V w=airglow::weights(a.sky,skyUV(a.sky,d));
        sky=airglow::display(a.sky,w,sky);
    }
    // Use the NGX texture colour space when replacing the reconstructed texel.
    const V lit=reconstruction::encode(a.colorSpace,reconstructionInput(sky,64.f/gain))*
                (a.preExposure>0.f?a.preExposure:1.f);
    surf2Dwrite(make_float4(lit.x,lit.y,lit.z,1.f),a.surface,x*16,a.outH-1-y);
}
} // namespace backdrop
// Passing a reference to the stellar display function used to copy
// the entire argument to local memory at every pixel, even on terrain.
extern "C" __global__ void displayDome(const __grid_constant__ DomeDisplay a) {
    const int x=blockIdx.x*blockDim.x+threadIdx.x,y=blockIdx.y*blockDim.y+threadIdx.y;
    if(x<a.outW && y<a.outH) backdrop::pixel(a,x,y);
}
