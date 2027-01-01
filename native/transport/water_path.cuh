#pragma once
#include "camera_coverage.h"

// A display guide, independent of radiance samples and roulette. Trace
// the pinhole ray through at most four dominant smooth transmissions
// (two faces of glass, water and a spare contact). Stop at the end of
// the first liquid segment. The material stack and displaced boundary
// are the same ones used for transport. Ignore dispersion and roughness.
namespace waterPath {
SG float segment(V origin,V dir,Media medium,unsigned char* visible) {
    constexpr float far=64.f;
    for(int i=0;i<=4;++i) {
        const unsigned mask=i?RAY_LIGHT:VIS_PRIMARY|VIS_LOOK;
        const Hit hit=trace(origin,dir,FAR_RAY,OPTIX_RAY_FLAG_NONE,mask);
        if(visible && !i) {
            namespace cls = cameraCoverage;
            unsigned char value=cls::other;
            if(hit.t<0.f) value=dir.y>0.f?cls::open:cls::other;
            else {
                const unsigned m=materialOf(hit), k=kind(m);
                if(k==4 && (m&FOLIAGE)) value=cls::leaf;
                else if(k==1 || k==2 || k==6) value=cls::glass;
                else if(k==5) value=cls::emitter;
            }
            *visible=value;
        }
        if(kind(medium.current)==3) return hit.t<0.f?far:fminf(hit.t,far);
        if(hit.t<0.f) return 0.f;
        const unsigned material=materialOf(hit);
        if(!dielectric(material) || material==LIQUID_DROP) return 0.f;
        const Surface s=unpack<SurfaceRead::Boundary>(hit,origin,dir);
        const Boundary b=boundary(medium,s.material,dot3(dir,s.ng)<0.f,s.contact);
        if(kind(b.from)==3) return fminf(hit.t,far);
        if(i==4) return 0.f;
        const Interface f=interfaceAt(dir,s.ng,s.point,s.material,b,1,params.camera[C_TIME],
                                       params.waves,s.displaced);
        if(f.fresnel>=.5f) return 0.f;
        dir=f.refracted;
        medium=b.next;
        origin=interfaceOrigin(s,dir);
    }
    return 0.f;
}
}

extern "C" __global__ void __raygen__waterPath() {
    const auto id=optixGetLaunchIndex(),size=optixGetLaunchDimensions();
    const V d=rayDirectionSized(params.camera,id.x+.5f,id.y+.5f,size.x,size.y);
    const unsigned p=id.y*size.x+id.x;
    unsigned char* label=nullptr;
#ifdef SG_PREPARE
    if(params.primaryClassOffset)
        label=reinterpret_cast<unsigned char*>(params.waterPath)+params.primaryClassOffset+p;
#endif
    params.waterPath[p]=waterPath::segment(cameraOrigin(),d,{params.liveMedium,0u},label);
}
