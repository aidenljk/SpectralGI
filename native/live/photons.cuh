#pragma once
#include "photon_direction.cuh"
#include "photon_launch.cuh"

// ---------------------------------------------------------------- Photon caustics
// The square covers the same horizontal footprint at every launch density.
// Only the strata and their projected flux vary with distance to the eye.
SG V footprintCenter() {
    V eye=cameraOrigin(), f=read3(params.camera+3);
    return vec(floorf(eye.x+f.x*9.f),eye.y,floorf(eye.z+f.z*9.f));
}
SG float photonCoverage(V p) {
    // The photon map is a consistent (biased) estimator: never used in reference mode.
    if(!(params.flags&CAUSTICS) || (params.flags&REFERENCE) || params.photonGrid<=0 || sun().y<=.025f) return 0.f;
    V s=sun(), c=footprintCenter(), onPlane=p+s*((c.y-p.y)/s.y)-c;
    // Do not turn off other sampling techniques beyond the 9-bit grid.
    V r=p-cameraOrigin();
    if(maximum(vec(fabsf(r.x),fabsf(r.y),fabsf(r.z)))>253.f*params.photonCell) return 0.f;
    return sat((.5f*PHOTON_SPAN-fmaxf(fabsf(onPlane.x),fabsf(onPlane.z))-1.f)*.5f);
}
struct Chart { int axis,face,layer,u,v; float fu,fv,projected; };
SG Chart chart(V p,V n) {
    V a=vec(fabsf(n.x),fabsf(n.y),fabsf(n.z));
    int axis=a.y>=a.x && a.y>=a.z?1:a.x>=a.z?0:2;
    V eye=cameraOrigin();
    float cell=params.photonCell, inv=1.f/cell;
    V coord=vec(p.x*inv-floorf(eye.x*inv),p.y*inv-floorf(eye.y*inv),p.z*inv-floorf(eye.z*inv));
    float u=component(coord,(axis+1)%3)-.5f,v=component(coord,(axis+2)%3)-.5f;
    int ix=__float2int_rd(u),iy=__float2int_rd(v);
    return {axis,axis*2+(component(n,axis)>0.f),__float2int_rd(component(coord,axis)+.5f),
            ix,iy,u-ix,v-iy,component(a,axis)};
}
SG unsigned cellKey(const Chart& c,int u,int v) {
    int x=c.layer+256,y=u+256,z=v+256;
    if(unsigned(x)>=512 || unsigned(y)>=512 || unsigned(z)>=512) return 0;
    return 1u+unsigned(x)+(unsigned(y)<<9)+(unsigned(z)<<18)+(unsigned(c.face)<<27);
}
SG PhotonCell* findCell(unsigned key,bool write) {
    if(!key) return nullptr;
    unsigned ix=hash32(key)&params.photonMask;
    for(int probe=0;probe<24;++probe) {
        PhotonCell* cell=params.photons+ix;
        unsigned stored=write?atomicCAS(&cell->key,0u,key):cell->key;
        if(stored==key || (!stored && write)) return cell;
        if(!stored) return nullptr;
        ix=(ix+1u)&params.photonMask;
    }
    return nullptr;
}
SG void depositPhoton(V p,V n,V flux,V wi,unsigned seed) {
    Chart c=chart(p,n);
    const unsigned code=directional::encode(wi);
    for(int y=0;y<2;++y) for(int x=0;x<2;++x) {
        const unsigned key=cellKey(c,c.u+x,c.v+y);
        PhotonCell* cell=findCell(key,true);
        if(!cell) continue;
        const float w=(x?c.fu:1.f-c.fu)*(y?c.fv:1.f-c.fv);
        const float draw=directional::draw(seed,key);
        const V f=flux*w;
        if(f.x>0.f) { atomicAdd(&cell->r,f.x); atomicMax(cell->incoming,  directional::pack(f.x*draw,code)); }
        if(f.y>0.f) { atomicAdd(&cell->g,f.y); atomicMax(cell->incoming+1,directional::pack(f.y*draw,code)); }
        if(f.z>0.f) { atomicAdd(&cell->b,f.z); atomicMax(cell->incoming+2,directional::pack(f.z*draw,code)); }
    }
}

// The solar photon map estimates incident flux per unit geometric
// area. Reconstruct a flux-weighted incident direction per channel.
// RGB rays with matching paths usually need a single BSDF evaluation.
struct Caustic { V diffuse,glossy; };
SG Caustic gatherPhotons(V p,const Bsdf& m,V wo) {
    Chart c=chart(p,m.ng);
    V total=gray(0.f);
    directional::Key red=0,green=0,blue=0;
    for(int y=0;y<2;++y) for(int x=0;x<2;++x) {
        const PhotonCell* cell=findCell(cellKey(c,c.u+x,c.v+y),false);
        if(!cell) continue;
        const float w=(x?c.fu:1.f-c.fu)*(y?c.fv:1.f-c.fv);
        total=total+vec(cell->r,cell->g,cell->b)*w;
        red=directional::best(red,directional::rescale(cell->incoming[0],w));
        green=directional::best(green,directional::rescale(cell->incoming[1],w));
        blue=directional::best(blue,directional::rescale(cell->incoming[2],w));
    }
    total=total*(c.projected/(params.photonCell*params.photonCell));
    Caustic result{};
    // Photons already include the incidence cosine on the receiver.
    // Remove that factor, retaining the shading normal in the BSDF.
    #pragma unroll 1
    while(red || green || blue) {
        const unsigned code=unsigned(red?red:green?green:blue);
        const bool r=red && unsigned(red)==code;
        const bool g=green && unsigned(green)==code;
        const bool b=blue && unsigned(blue)==code;
        if(r) red=0;
        if(g) green=0;
        if(b) blue=0;
        const V wi=directional::decode(code);
        const float cosine=dot3(m.ng,wi);
        if(cosine<=0.f) continue;
        const V flux=vec(r?total.x:0.f,g?total.y:0.f,b?total.z:0.f)/cosine;
        const BsdfEval e=evalBsdf(m,wo,wi);
        result.diffuse=result.diffuse+flux*e.diffuse;
        result.glossy=result.glossy+flux*(e.value-e.diffuse);
    }
    return result;
}

// A photon footprint is wider than the sharpest highlights. Smooth
// metals and thin coats keep their original specular sampling strategy.
SG float photonGloss(const Bsdf& m) {
    if(m.coat || m.lambertOnly) return 0.f;
    const auto axes=brushed::axes(m);
    const float width=axes.x>0.f?fminf(axes.x,axes.y):m.alpha;
    return smooth01((width-.06f)*(1.f/.14f));
}
SG void followPhoton(V origin,V dir,Hit hit,Media media,V flux,int band,unsigned seed) {
    const unsigned race=hash32(seed^0x347e2b81u);
    for(int bounce=0;bounce<9 && hit.t>0.f;++bounce) {
        Surface s=unpack<SurfaceRead::Transmission>(hit,origin,dir);
        recoverIncident(media,s,dot3(dir,s.ng)<0.f);
        flux=flux*segmentBeer(media.current,hit.t);
        // The launch plane is an acceleration bound. The incident
        // sunlight traversed the full air column above that plane too.
        if(liveFog::active(media.current))
            flux=flux*(bounce || media.current?liveFog::transmission(origin,dir,hit.t,media.current):
                                               liveFog::transmission(s.point,-dir,heightFog::miss,0u));
        if(!transmissive(s.material) || (s.coverage>0.f && random01(seed)<s.coverage)) {
            if(bounce>0) depositPhoton(s.point,dot3(dir,s.ng)<0.f?s.ng:-s.ng,flux,-dir,race);
            return;
        }
        if(thinFilm(s.material)) {
            if(random01(seed)<filmInterface(dir,s.ng).fresnel) dir=dir-s.ng*(2.f*dot3(dir,s.ng));
            else flux=flux*s.albedo;
        } else {
            Boundary b=boundary(media,s.material,dot3(dir,s.ng)<0.f,s.contact);
            if(sampledBoundary(s)) {
                const auto step=sampleBand(dir,s,b,band,hash32(seed+=0x9e3779b9u),true);
                if(!(step.weight>0.f)) return;
                dir=step.dir; flux=flux*step.weight;
                if(step.transmitted) media=b.next;
            } else {
                const V incident=dir;
                V n;
                Interface f=interfaceAt(dir,s.ng,s.point,s.material,b,band,params.camera[C_TIME],
                                        params.waves,s.displaced,&n);
                if(random01(seed)<f.fresnel) dir=f.reflected;
                else { dir=f.refracted; media=b.next; }
                // As in the spectral light walk, power needs the wave frame's
                // projected-area correction, with no radiance eta^2 factor.
                if(kind(s.material)==3) {
                    const V g=dot3(incident,s.ng)<0.f?s.ng:-s.ng;
                    flux=flux*waveFrame::adjoint(incident,dir,g,n);
                }
            }
        }
        origin=interfaceOrigin(s,dir);
        hit=trace(origin,dir);
    }
}
extern "C" __global__ void __raygen__photons() {
    uint3 id=optixGetLaunchIndex();
    if(!params.scene || params.photonGrid<=0 || !(params.flags&CAUSTICS) || (params.flags&REFERENCE) ||
       sun().y<=.025f ||
       params.camera[C_DAYLIGHT]<=.001f) return;
    int g=params.photonGrid;
    unsigned seed=hash32(id.x+g*id.y+0x9e3779b9u*((1u+unsigned(params.frame))&63u));
    V s=sun(),c=footprintCenter();
    const V focus=cameraOrigin()+read3(params.camera+3)*2.f;
    const float amount=photonLaunch::waterFocus(params.waves.surface,cameraOrigin().y,focus)*
                       photonLaunch::strength(s.y);
    const auto u=photonLaunch::sample(id.x,g,random01(seed),floorf(focus.x)-c.x,PHOTON_SPAN,amount);
    const auto v=photonLaunch::sample(id.y,g,random01(seed),floorf(focus.z)-c.z,PHOTON_SPAN,amount);
    V origin=c+vec(u.offset,0,v.offset)+s*122.f;
    V dir=-s;
    Hit h=trace(origin,dir,260.f);
    if(h.t<0.f || !transmissive(materialOf(h))) return;  // exclude unscattered sunlight
    V flux=sunIrradiance()*(cloudT(origin+dir*h.t,s)*s.y*u.pitch*v.pitch);
    if(!(params.flags&DISPERSION)) { followPhoton(origin,dir,h,{0,0},flux,1,seed); return; }
    // Common random numbers and matched positions keep planar caustics neutral.
    followPhoton(origin,dir,h,{0,0},vec(flux.x,0,0),0,seed);
    followPhoton(origin,dir,h,{0,0},vec(0,flux.y,0),1,seed);
    followPhoton(origin,dir,h,{0,0},vec(0,0,flux.z),2,seed);
}
