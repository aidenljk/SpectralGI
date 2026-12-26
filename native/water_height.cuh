#pragma once
#include "optics.cuh"

// Water geometry and shading share the wave train and the reconstructed
// impact field. Capillary waves above the mesh Nyquist limit and the fine
// ring from each raindrop are evaluated only by the optical normal.
namespace waterMesh {
SG float displacement(V p,const WaveField& field,unsigned rate) {
    float d=0.f;
    if(field.ocean.height) d=sea::surface<false,true>(p,field).value;
    else {
        const float exposure=waveExposure(field.surface,p).x;
        for(int i=0;i<WAVE_TRAINS;++i) {
            const auto w=field.train[i];
            const float k=sqrtf(w.x*w.x+w.y*w.y);
            const float filter=smooth01(2.f*(1.f-k/(PI*rate)));
            const float a=w.z*filter*(1.f-waveAttenuation(i)*(1.f-exposure));
            d+=a*sinf(w.x*p.x+w.y*p.z+w.w);
        }
    }
    if(field.falls.offset) {
        const auto r=cascade::range(p,field);
        Slopes unused{};
        if(r.last!=r.first) d+=cascade::impact<false,true>(unused,p,field,r,float(rate));
    }
    if(field.impulses) {
        Slopes unused{};
        d+=rippleSlopes<false,true>(unused,p,field.impulses,field.wakes+(field.hullStamp!=0));
    }
    // Keep freeboard below the underside of the next block. The limit
    // leaves ordinary waves untouched and is C1 at both shoulders.
    if(field.ocean.height) return sea::freeboard(d);
    const float excess=fmaxf(0.f,fabsf(d)-.07f);
    return copysignf(fminf(fabsf(d),.07f)+.04f*excess/(.04f+excess),d);
}

SG float sampleHeight(const WaterMeshBuild& b,const WaveField& field,V eye,unsigned id) {
    const unsigned side=b.rate+1,at=id%(side*side);
    const WaterPatch c=b.cells[id/(side*side)];
    const float u=float(at%side)/b.rate,v=float(at/side)/b.rate;
    const V p=vec((c.x+u)+b.offsetX,c.y,(c.z+v)+b.offsetZ);
    const V r=p-eye;
    const float weight=smooth01((1.f-sqrtf(dot3(r,r))/b.radius)*3.f);
    const float x=smooth01(u),z=smooth01(v);
    const float a=float(c.open&1u)*(1.f-x)+float((c.open>>1)&1u)*x;
    const float d=float((c.open>>2)&1u)*(1.f-x)+float((c.open>>3)&1u)*x;
    const float gate=weight*(a*(1.f-z)+d*z);
    if(gate<=0.f) return c.y;
    return c.y+gate*displacement(p,field,b.rate);
}

// Face order and the diagonal agree with the ordinary terrain GAS and
// the Embree export. The first b.fine patches share a regular subgrid.
SG void tessellate(const WaterMeshBuild& b,unsigned id) {
    const unsigned r=b.rate,fine=b.fine*r*r;
    const unsigned patch=id<fine?id/(r*r):b.fine+(id-fine);
    const WaterPatch c=b.cells[patch];
    const unsigned sx=id<fine?id%r:0,sz=id<fine?(id/r)%r:0;
    const float step=id<fine?1.f/r:1.f;
    Quad& quad=b.faces[id];
    quad.material=c.material;
    for(unsigned i=0;i<4;++i) {
        const unsigned x=sx+(i>=2),z=sz+(i==1 || i==2);
        const float h=id<fine?b.heights[(patch*(r+1)+z)*(r+1)+x]:c.y;
        const float px=c.x+x*step,pz=c.z+z*step;
        quad.v[i]={px,h,pz,0.f,0.f,0xffffffffu};
        float* v=b.positions+(4*id+i)*3;
        v[0]=px; v[1]=h; v[2]=pz;
    }
}

// Reproject a hit on the displaced surface with the previous frame's
// height samples. The uv payload holds the barycentrics of indices 1,2
// or 2,3 in the same winding as tessellate().
SG float previousHeight(const WaterMeshBuild& b,unsigned primitive,float v,float w,float current) {
    if(!b.heights) return current;
    const unsigned r=b.rate,id=primitive>>1;
    if(id>=b.fine*r*r) return current;
    const unsigned patch=id/(r*r);
    const unsigned corner=(patch*(r+1)+(id/r)%r)*(r+1)+id%r;
    const float* a=b.heights+corner;
    const bool second=(primitive&1u)!=0;
    return a[0]+(a[second?r+2:r+1]-a[0])*v+(a[second?1:r+2]-a[0])*w;
}
#ifndef SPECTRALGI_OPTIX
// Query only the three vertices of the triangle directly below an eye.
// A camera surfing the waterline can change media as a crest passes.
// The same samples and diagonal are used by the OptiX build and Embree.
inline float levelAt(const WaterMeshBuild& b,const WaveField& field,V eye) {
    const auto& c=b.cells[0];
    const float u=clampf((eye.x-b.offsetX-c.x)*b.rate,0.f,float(b.rate));
    const float v=clampf((eye.z-b.offsetZ-c.z)*b.rate,0.f,float(b.rate));
    const unsigned x=std::min(unsigned(u),b.rate-1),z=std::min(unsigned(v),b.rate-1);
    const unsigned id=z*(b.rate+1)+x;
    const float dx=u-x,dz=v-z;
    const float h0=sampleHeight(b,field,eye,id);
    const float h1=sampleHeight(b,field,eye,id+(dx>dz?1:b.rate+1));
    const float h2=sampleHeight(b,field,eye,id+b.rate+2);
    return h0+std::min(dx,dz)*(h2-h0)+std::abs(dx-dz)*(h1-h0);
}
#endif
} // namespace waterMesh

#ifdef SPECTRALGI_REALTIME
extern "C" __global__ void __raygen__waterHeight() {
    const unsigned id=optixGetLaunchIndex().x;
    const auto& b=params.waterMesh;
    b.heights[id]=waterMesh::sampleHeight(b,params.waves,read3(params.camera),id);
}
extern "C" __global__ void __raygen__waterMesh() {
    waterMesh::tessellate(params.waterMesh,optixGetLaunchIndex().x);
}
#endif
