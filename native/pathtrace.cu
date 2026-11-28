#define SPECTRALGI_OPTIX
#include <optix.h>
#include <optix_device.h>
#include "bsdf.cuh"
#include "nrc.cuh"

extern "C" { __constant__ Params params; }
#include "scene.cuh"

// ---------------------------------------------------------------- Photon caustics
// Photons are sampled uniformly across a HORIZONTAL square. Each one carries
// E_perpendicular * abs(sun.y) * squareArea / photonCount units of flux.
SG V footprintCenter() {
    V eye=cameraOrigin(), f=read3(params.camera+3);
    return vec(floorf(eye.x+f.x*9.f),eye.y,floorf(eye.z+f.z*9.f));
}
SG float photonCoverage(V p) {
    // The photon map is a consistent (biased) estimator: never used in reference mode.
    if(!(params.flags&CAUSTICS) || (params.flags&REFERENCE) || params.photonGrid<=0 || sun().y<=.025f) return 0.f;
    V s=sun(), c=footprintCenter(), onPlane=p+s*((c.y-p.y)/s.y)-c;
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
    for(int probe=0;probe<8;++probe) {
        PhotonCell* cell=params.photons+ix;
        unsigned stored=write?atomicCAS(&cell->key,0u,key):cell->key;
        if(stored==key || (!stored && write)) return cell;
        if(!stored) return nullptr;
        ix=(ix+1u)&params.photonMask;
    }
    return nullptr;
}
SG V photonFilter(V p,V n,V flux,bool deposit) {
    Chart c=chart(p,n);
    V total=gray(0.f);
    for(int y=0;y<2;++y) for(int x=0;x<2;++x) {
        PhotonCell* cell=findCell(cellKey(c,c.u+x,c.v+y),deposit);
        if(!cell) continue;
        float w=(x?c.fu:1.f-c.fu)*(y?c.fv:1.f-c.fv);
        if(deposit) {
            V f=flux*w;
            atomicAdd(&cell->r,f.x); atomicAdd(&cell->g,f.y); atomicAdd(&cell->b,f.z);
        } else total=total+vec(cell->r,cell->g,cell->b)*w;
    }
    return total*(c.projected/(params.photonCell*params.photonCell));
}
SG void followPhoton(V origin,V dir,Hit hit,Media media,V flux,int band,unsigned seed) {
    for(int bounce=0;bounce<9 && hit.t>0.f;++bounce) {
        Surface s=unpack(hit,origin,dir);
        flux=flux*beer(media.current,hit.t);
        if(!transmissive(s.material) || (s.coverage>0.f && random01(seed)<s.coverage)) {
            if(bounce>0) photonFilter(s.point,dot3(dir,s.ng)<0.f?s.ng:-s.ng,flux,true);
            return;
        }
        if(thinFilm(s.material)) {
            if(random01(seed)<filmInterface(dir,s.ng).fresnel) dir=dir-s.ng*(2.f*dot3(dir,s.ng));
            else flux=flux*s.albedo;
        } else {
            Boundary b=boundary(media,s.material,dot3(dir,s.ng)<0.f,s.contact);
            Interface f=interfaceAt(dir,s.ng,s.point,s.material,b,band,params.camera[C_TIME],params.wavePhase);
            // Photon transport carries flux. Fresnel Russian roulette already weights
            // the branches; an eta-squared factor here would overlight a flat pool.
            if(random01(seed)<f.fresnel) dir=f.reflected;
            else { dir=f.refracted; media=b.next; }
        }
        origin=offsetPoint(s.point,s.ng,dir);
        hit=trace(origin,dir);
    }
}
extern "C" __global__ void __raygen__photons() {
    uint3 id=optixGetLaunchIndex();
    if(!params.scene || params.photonGrid<=0 || !(params.flags&CAUSTICS) || sun().y<=.025f ||
       params.camera[C_DAYLIGHT]<=.001f) return;
    int g=params.photonGrid;
    unsigned seed=hash32(id.x+g*id.y+0x9e3779b9u*(1u+unsigned(params.frame)&63u));
    if(params.flags&REFERENCE) seed=hash32(seed^unsigned(params.staticFrames)*0x2545f491u);
    V s=sun(),c=footprintCenter();
    V origin=c+vec(((id.x+random01(seed))/g-.5f)*PHOTON_SPAN,0,
                   ((id.y+random01(seed))/g-.5f)*PHOTON_SPAN)+s*122.f;
    V dir=-s;
    Hit h=trace(origin,dir,260.f);
    if(h.t<0.f || !transmissive(materialOf(h))) return;  // exclude unscattered sunlight
    V flux=sunIrradiance()*(s.y*(PHOTON_SPAN/g)*(PHOTON_SPAN/g));
    if(!(params.flags&DISPERSION)) { followPhoton(origin,dir,h,{0,0},flux,1,seed); return; }
    // Common random numbers and matched positions keep planar caustics neutral.
    followPhoton(origin,dir,h,{0,0},vec(flux.x,0,0),0,seed);
    followPhoton(origin,dir,h,{0,0},vec(0,flux.y,0),1,seed);
    followPhoton(origin,dir,h,{0,0},vec(0,0,flux.z),2,seed);
}

// Straight shadow segment through glass, ice, water and thin films.
// Sun and sky (unbounded rays): Fresnel is evaluated with the refracted direction carried along
// the (straight) segment, so a parallel slab transmits (1-R1)(1-R2) instead of hitting false total
// internal reflection; Beer-Lambert uses the refracted path length; opaque frame texels count by
// coverage. A straight line is a light path only if every volume it enters is left through a
// parallel face (a slab does not turn a distant light, it only shifts it sideways). Other
// crossings (into or out of water, non-parallel glass) are occluded, and the BSDF strategy owns
// that light with MIS weight 1. Reference mode occludes every dielectric.
// Lamps (a connection to a point, limit < FAR_RAY): through a slab the light path between the two
// points is the refracted one, not this line. The line still tests what stands in between, and
// it measures the one parallel glass or ice slab it may cross: `entry` returns the slab's normal,
// `pane` its thickness (0: none) and `glass` its medium. Fresnel, absorption, direction and
// density of the refracted path are then the caller's (see the lamp job in walk()). Water, a
// second slab or a face that is not parallel occlude the connection; BSDF hits own that light.
// The segment keeps its line: it steps past surfaces along the ray, so it ends at the lamp point.
// `bend` is the flat-water key light: where the ray leaves water it continues along the
// air-side direction (Fresnel is already in E). `extra` is the contact gap cut off finite
// light connections; it still counts as optical path length.
SG V shadowRay(V o,V dir,float limit,float extra,Media medium,V bend,bool& crossed,unsigned& seed,
               V& entry,float& pane,unsigned& glass) {
    crossed=false;
    const bool finite=limit<FAR_RAY;
    const V end=o+dir*limit;
    const bool strict=params.flags&REFERENCE;
    bool probing=!medium.current, entered=false;
    V transmission=gray(1.f), optical=dir;
    entry=gray(0.f); pane=0.f; glass=0u;
    for(int i=probing?-1:0;i<64;++i) {
        // Probe and transmissive walk share this single optixTrace call site.
        Hit h=trace(o,dir,limit,probing?OPTIX_RAY_FLAG_TERMINATE_ON_FIRST_HIT:OPTIX_RAY_FLAG_NONE);
        if(probing) {
            // A miss of an unbounded ray (sun, sky) ends in the open haze layer, exactly as an escaping
            // camera/BSDF ray does; only finite connections use their remaining distance.
            if(h.t<0.f) return mediumTransmittance(0,finite?limit+extra:openDepth(0));
            unsigned m=materialOf(h);
            if(!transmissive(m) || (strict && dielectric(m))) return gray(0.f);
            probing=false;
            continue;
        }
        if(h.t<0.f) {
            if(entered) return gray(0.f);   // ends inside a volume it refracted into
            return transmission*mediumTransmittance(medium.current,finite?limit+extra:openDepth(medium.current));
        }
        Surface s=unpack(h,o,dir);
        if(!transmissive(s.material) || (strict && dielectric(s.material))) return gray(0.f);
        crossed=true;
        float path=entered?h.t*fabsf(dot3(dir,entry))/fmaxf(fabsf(dot3(optical,entry)),1e-3f):h.t;
        // Inside the slab of a lamp connection the caller absorbs along the refracted path.
        if(!(finite && entered)) transmission=transmission*mediumTransmittance(medium.current,path);
        transmission=transmission*(1.f-s.coverage);
        if(thinFilm(s.material)) transmission=transmission*s.albedo*(1.f-filmInterface(optical,s.ng).fresnel);
        else {
            bool front=dot3(dir,s.ng)<0.f;
            Boundary b=boundary(medium,s.material,front,s.contact);
            V face=front?s.ng:-s.ng;
            bool entering=!medium.current && b.next.current, leaving=medium.current && !b.next.current;
            if(leaving && !entered && maximum(bend)>0.f && kind(b.from)==3) {
                dir=bend; optical=bend; bend=gray(0.f); limit=FAR_RAY;
            } else if(finite) {
                if(entering && !entered && pane==0.f && kind(b.to)!=3) { entered=true; entry=face; }
                else if(leaving && entered && fabsf(dot3(face,entry))>.9999f) {
                    entered=false;
                    pane=h.t*fabsf(dot3(dir,entry)); glass=b.from;
                } else return gray(0.f);
            } else {
                if(entering && !entered) { entered=true; entry=face; }
                else if(leaving && entered && fabsf(dot3(face,entry))>.9999f) entered=false;
                else return gray(0.f);
                Interface f=interfaceAt(optical,s.ng,s.point,s.material,b,1,params.camera[C_TIME],params.wavePhase);
                if(f.fresnel>=1.f) return gray(0.f);
                transmission=transmission*(1.f-f.fresnel);
                optical=f.refracted;
            }
            medium=b.next;
        }
        // Weak or long chains end by roulette with compensation, not by a hard cut-off.
        float strength=maximum(transmission);
        float survive=fminf(1.f,strength*1e3f)*(i>=12?.85f:1.f);
        if(survive<1.f) {
            if(random01(seed)>=survive) return gray(0.f);
            transmission=transmission*(1.f/survive);
        }
        o=finite?stepAlong(s.point,s.ng,dir):offsetPoint(s.point,s.ng,dir);
        limit=finite?dot3(end-o,dir):limit-h.t;
        if(limit<=0.f) return entered?gray(0.f):transmission;
    }
    return gray(0.f);
}
// Deferred light estimate: contribution (crossed ? glassy : clear) * visibility, and its
// part carried by the first surface's diffuse lobe (crossed ? glassyD : clearD) * visibility.
// Connections to a lamp point also carry what is needed to move the estimate onto the refracted
// path if a slab turns out to lie in between: lamp, the density per unit area with which the point
// was drawn (0 for the sun and the sky), base, the estimate without its BSDF and MIS factors, and
// in `bend` the lamp's unit normal at the point.
// owned: a ReSTIR lamp sample (the strategy owns that light at the primary vertex: no MIS with BSDF sampling)
struct Shadow { V origin,dir,clear,glassy,clearD,glassyD,bend; float limit,extra,lamp; V base; bool owned; };

// ---------------------------------------------------------------- ReSTIR DI (Bitterli et al. 2020), real time
// Lamps at the camera-visible (primary) surface: every pixel draws restirCandidates (4) candidates as light sampling
// does (its light-grid cell's slots), keeps one by RIS, reuses the reservoir of the same surface in the previous frame
// (temporal, M capped at restirCap (20) x candidates, unbiased 1/Z normalisation), then shades the survivor with one
// shadow ray (walk). The target is the unshadowed contribution in area measure and is zero for lamps outside the
// pixel's cell slots, so the strategy covers exactly the lamps light sampling covers there; it owns their light at the
// primary vertex (BSDF-sampled hits of those lamps from it get weight 0, all others keep their weights). The reference
// mode (flag 32) never uses it. Spatial reuse (__raygen__restir) and visibility reuse exist as test modes
// (Params.restirMode): measured, spatial reuse raised the per-frame error and visibility reuse darkened the image.
SG bool lampInCell(int cell,int light) {
    if(cell<0 || light<0) return false;
    const LightSlot* slots=params.lightCells+cell*LIGHT_SLOTS;
    for(int k=0;k<LIGHT_SLOTS && slots[k].index!=0xffffffffu;++k) if(int(slots[k].index)==light) return true;
    return false;
}
struct LampPoint { V point, normal, L, wi; float d2, cosL; };
SG bool lampPoint(const ReservoirDI& r,V p,LampPoint& s) {
    if(r.light<0 || r.light>=params.emitterCount) return false;
    const Emitter& e=params.emitters[r.light];
    float tu,tv;
    emitterPoint(e,r.r0,r.r1,r.r2,s.point,tu,tv,s.normal);
    const V delta=s.point-p;
    s.d2=dot3(delta,delta);
    if(s.d2<1e-6f || e.corner.w<=0.f) return false;
    s.wi=delta*(1.f/sqrtf(s.d2));
    s.cosL=-dot3(s.normal,s.wi);
    if(s.cosL<=0.f) return false;
    s.L=emitterRadiance(e,tu,tv);
    return maximum(s.L)>0.f;
}
SG float restirTarget(const Scatter& v,int cell,const ReservoirDI& r,V p) {
    if(!lampInCell(cell,r.light)) return 0.f;
    LampPoint s;
    if(!lampPoint(r,p,s)) return 0.f;
    const BsdfEval e=evalScatter(v,s.wi);
    return fmaxf(luminance(e.value*s.L),0.f)*s.cosL/s.d2;
}
struct ResBuild { ReservoirDI r; float wsum; };
SG ResBuild resStart() { ResBuild b; b.r={-1,0.f,0.f,0.f,0.f,0.f,0.f,0.f}; b.wsum=0.f; return b; }
SG void resAdd(ResBuild& b,const ReservoirDI& c,float target,float w,float M,unsigned& seed) {
    b.r.M+=M;
    if(!(w>0.f) || !isfinite(w)) return;
    b.wsum+=w;
    if(random01(seed)*b.wsum<w) { b.r.light=c.light; b.r.r0=c.r0; b.r.r1=c.r1; b.r.r2=c.r2; b.r.target=target; }
}
// Unbiased normalisation (1/Z, Bitterli et al. 2020 Alg. 6): W = wsum / (Z target(y)) with Z the candidate count M of
// the combined reservoirs whose domain contains y. Dividing by the total M instead darkened the image by ~1.3% where
// neighbours or the previous frame sit in another light-grid cell (lamps outside their slots: they could never have
// produced y, yet their candidates counted).
SG ReservoirDI resEnd(const ResBuild& b,float Z) {
    ReservoirDI r=b.r;
    r.W=r.light>=0 && r.target>0.f && Z>0.f?b.wsum/(Z*r.target):0.f;
    if(!(r.W>0.f) || !isfinite(r.W)) { r.light=-1; r.W=0.f; }
    return r;
}
// Whether a pixel whose primary surface is (q, n) in light-grid cell `cell` can produce lamp sample y (its target is
// non-zero there, up to the BSDF itself): the lamp is in the cell's slots, faces q, and lies above the surface.
SG bool restirDomain(V q,V n,int cell,const ReservoirDI& r,const LampPoint& y) {
    if(!lampInCell(cell,r.light)) return false;
    const V d=y.point-q;
    return dot3(y.normal,d)<0.f && dot3(n,d)>0.f;
}
// Two primary surfaces are close enough to share lamp samples: normals within ~25 degrees, the other point within 2%
// of the distance off this surface's plane and the distances within 10%.
SG bool restirSimilar(V p,V n,float dist,F4 g,F4 gn) {
    if(!(g.w>0.f)) return false;
    if(dot3(n,vec(gn.x,gn.y,gn.z))<.9f) return false;
    if(fabsf(g.w-dist)>.1f*dist) return false;
    return fabsf(dot3(n,vec(g.x,g.y,g.z)-p))<.02f*dist+.01f;
}
SG void restirInvalid(int at) {
    params.restirGeom[at]=F4{0.f,0.f,0.f,-1.f};
    params.restirTemporal[at]=ReservoirDI{-1,0.f,0.f,0.f,0.f,0.f,0.f,0.f};
}


// What the first, camera-visible surface contributes through its diffuse lobe (albedo
// still included), its albedo, and whether the photon map lit it.
struct Demod { V diffuse,albedo; bool valid,caustic; };

// First diffuse-like surface along a camera path, for denoiser guides (primary surface
// replacement: through clear glass or water the guides describe what is seen behind it).
struct GuideSurface { V point,normal,albedo,f0; float alpha,distance; bool valid; };

// Iterative camera path. The only recursive transport is represented explicitly
// in this loop, keeping OptiX trace depth equal to one for every path length.
// maxScatter counts scattering vertices only; interface events do not use up bounces.
// nrc: 0 off; 1 training path (records its first vertices); 2 end at the second vertex into the
// neural radiance cache (a query for the batched inference pass, added to `pixel` afterwards);
// 3 training path whose image contribution still ends into the cache like its neighbours (the
// full path continues only to produce training targets).
SG V walk(V o,V dir,Hit h,bool traced,Media media,int band,unsigned seed,int maxScatter,
          V* guideAlbedo,bool skyNee,Demod* demod,int nrc,GuideSurface* surface=nullptr,unsigned pixel=0,
          bool sunDisc=true,bool scatterOnly=false) {
    float travelled=0.f;
    int recordSlot=-1;                 // NRC training record of this path (second vertex only)
    bool frozen=false;
    V imageRadiance=gray(0.f), imageDiffuse=gray(0.f);
    const bool strict=params.flags&REFERENCE;
    V radiance=gray(0.f),throughput=gray(1.f),share=gray(0.f),diffuseRadiance=gray(0.f),entry=gray(0.f);
    int scatterCount=0, chain=0;
    float prevPdf=0.f, eta2=1.f;
    V prevPos=o, prevDir=dir;
    int prevCell=-1;
    // keyVisible: in real time the sun seen through a dielectric belongs to the photon map
    // and the transmissive shadow rays. bent/entered: since the last scattering vertex the
    // path changed direction at an interface, or is inside a volume it refracted into, so
    // no light-sampling strategy can produce it and light reached now takes MIS weight 1.
    bool envSampled=false, keyVisible=true, bent=false, entered=false, direct=true, nee=false;
    bool restirPrev=false;       // the last vertex was the primary surface with ReSTIR DI (it owns its cell's lamps)
    // Lamps behind glass: light sampling connects a lamp point through ONE parallel slab along the
    // refracted path (see the lamp job below), so a BSDF path that crossed exactly that is the same
    // light path and shares it by MIS. slabPane, since the last vertex: 0 nothing crossed (or still
    // inside the first slab), > 0 the thickness of the one glass slab left through its parallel face
    // (+100 for ice), < 0 anything more (water, a second slab).
    float slabPane=0.f;
    // Share of a sun hit the BSDF strategy still owns after a dielectric crossing that no straight
    // shadow ray could follow: all of it, except the diffuse lobe where the photon map covers it.
    V sunShare=gray(1.f);
    // Under water, light sampling already covers the sun through the flat surface (refracted cone,
    // keyLightIn). exitOnly: the BSDF path from a water vertex has so far only left through the
    // surface (plus parallel slabs), i.e. the same light path; then the sun hit is not counted again.
    bool fromWater=false;
    int exitState=0;            // 0 nothing crossed yet, 1 left the water only, 2 anything else
    // last: the path reached its scattering cap; this segment only collects what it hits (emitters,
    // sky, sun) so every light keeps a sampling strategy at the final vertex.
    bool last=false;
    for(int events=0;events<(strict?4096:96);++events) {
        if(!traced) h=trace(o,dir);     // the walk's only closest-hit call site
        traced=false;
        if(!scatterCount && h.t>0.f) travelled+=h.t;
        Surface s;
        bool hit=h.t>=0.f, front=true;
        unsigned incident=media.current;
        if(hit) {
            s=unpack(h,o,dir);
            front=dot3(dir,s.ng)<0.f;
            if(dielectric(s.material) && kind(s.material)!=3 && !front && !incident) incident=s.material;
            // Denoiser guide: the first opaque surface along the camera path, recorded before any
            // random decision of this segment (medium scattering, coverage) so it is the same every frame.
            if(surface && !scatterCount && !surface->valid && (!transmissive(s.material) || s.coverage>=.5f)) {
                Bsdf gb=makeBsdf(s,-dir);
                *surface={s.point,gb.ns,gb.diffuse,s.f0,s.alpha,travelled,true};
            }
        }
        // Free flight. Only SCATTERING collisions are sampled (density sigmaS exp(-sigmaS t));
        // absorption is applied analytically along the segment. Sampling the full extinction
        // instead turned every absorbed photon into a "collision": through 4 blocks of water 40%
        // of the camera rays ended as dim scattered paths and the rest carried the compensation,
        // which is per-pixel noise on everything seen through water. The colour channel is picked
        // in proportion to the current throughput and the pdf is the matching mixture: unbiased.
        V sigmaS,sigmaT; float g;
        Scatter vertex;
        bool inMedium=false, scatters=scatteringMedium(incident,sigmaS,sigmaT,g);
        V p;
        if(scatters) {
            float tmax=hit?h.t:openDepth(incident);
            V pick=vec(fmaxf(throughput.x,0.f),fmaxf(throughput.y,0.f),fmaxf(throughput.z,0.f));
            float mass=pick.x+pick.y+pick.z;
            pick=mass>0.f?pick*(1.f/mass):gray(1.f/3.f);
            float u=random01(seed);
            int c=u<pick.x?0:u<pick.x+pick.y?1:2;
            float tau=-logf(1.f-random01(seed))/fmaxf(component(sigmaS,c),1e-7f);
            if(tau<tmax) {
                V T=vec(expf(-sigmaT.x*tau),expf(-sigmaT.y*tau),expf(-sigmaT.z*tau));
                V S=vec(expf(-sigmaS.x*tau),expf(-sigmaS.y*tau),expf(-sigmaS.z*tau));
                throughput=throughput*sigmaS*T*(1.f/fmaxf(dot3(pick,sigmaS*S),1e-30f));
                p=o+dir*tau;
                vertex.medium=true; vertex.g=g; vertex.wo=-dir;
                inMedium=true;
            } else {
                V T=vec(expf(-sigmaT.x*tmax),expf(-sigmaT.y*tmax),expf(-sigmaT.z*tmax));
                V S=vec(expf(-sigmaS.x*tmax),expf(-sigmaS.y*tmax),expf(-sigmaS.z*tmax));
                throughput=throughput*T*(1.f/fmaxf(dot3(pick,S),1e-30f));
            }
        } else if(hit) throughput=throughput*beer(incident,h.t);
        // In-scattering companion of a split first interface: only paths that scatter in the
        // camera's medium before the first surface belong to this start.
        if(scatterOnly && !scatterCount && !inMedium) break;
        if(!inMedium) {
            if(!hit) {
                V L;
                if(!scatterCount) L=skyRadiance(dir)+(sunDisc?keyRadiance(keyLight(),dir):gray(0.f));
                else {
                    bool unmatched=bent||entered;
                    L=(params.flags&SUN_ONLY)?gray(0.f):envRadiance(dir)*(envSampled && !unmatched?powerHeuristic(prevPdf,envPdf(dir)):1.f);
                    if(!media.current && (strict || keyVisible)) {
                        KeyLight k=keyLight();
                        L=L+keyRadiance(k,dir)*(unmatched?1.f:powerHeuristic(prevPdf,1.f/k.solid));
                    } else if(!media.current && unmatched && !(fromWater && exitState==1))
                        L=L+keyRadiance(keyLight(),dir)*sunShare;
                }
                V c=throughput*L*(scatters?gray(1.f):beer(media.current,openDepth(media.current)));
                radiance=radiance+c; diffuseRadiance=diffuseRadiance+c*share;
                break;
            }

            bool opaque=!transmissive(s.material) || (s.coverage>0.f && random01(seed)<s.coverage);
            if(!opaque) {
                if(thinFilm(s.material)) {
                    if(random01(seed)<filmInterface(dir,s.ng).fresnel) { dir=dir-s.ng*(2.f*dot3(dir,s.ng)); bent=true; exitState=2; }
                    else throughput=throughput*s.albedo;
                } else {
                    // The first dielectric event fixes the wavelength band of the path: at
                    // random in reference mode (one-sample spectral estimate), green in real time.
                    if(band<0) {
                        if(strict && (params.flags&DISPERSION)) {
                            band=min(2,int(random01(seed)*3.f));
                            throughput=throughput*vec(band==0?3.f:0.f,band==1?3.f:0.f,band==2?3.f:0.f);
                        } else band=1;
                    }
                    Boundary b=boundary(media,s.material,front,s.contact);
                    Interface f=interfaceAt(dir,s.ng,s.point,s.material,b,band,params.camera[C_TIME],params.wavePhase);
                    if(random01(seed)<f.fresnel) { dir=f.reflected; bent=true; exitState=2; }
                    else {
                        V face=front?s.ng:-s.ng;
                        bool entering=!media.current && b.next.current, leaving=media.current && !b.next.current;
                        if(entering && !entered) {
                            entered=true; entry=face;
                            if(slabPane!=0.f || kind(b.to)==3) slabPane=-1.f;
                        } else if(leaving && entered && fabsf(dot3(face,entry))>.9999f) {
                            entered=false;
                            slabPane=slabPane==0.f?h.t*fabsf(dot3(dir,entry))+(kind(b.from)==6?100.f:0.f):-1.f;
                        } else {
                            bent=true;
                            exitState=exitState==0 && fromWater && leaving && kind(media.current)==3?1:2;
                        }
                        dir=f.refracted; media=b.next;
                        throughput=throughput*(f.eta*f.eta);  // camera paths transport radiance
                        eta2*=f.eta*f.eta;
                    }
                    if(strict) bent=true;    // reference shadow rays stop at every dielectric
                }
                direct=false;
                if(scatterCount) keyVisible=false;
                // Long specular chains (light trapped by total internal reflection).
                if(++chain>(strict?32:6)) { if(random01(seed)>.8f) break; throughput=throughput*1.25f; }
                o=offsetPoint(s.point,s.ng,dir);
                continue;
            }
            if(kind(s.material)==5 && front) {
                float w=1.f;
                if(scatterCount && !(bent||entered) && slabPane>=0.f && restirPrev && emitterAreaPdf(prevCell,s)>0.f) {
                    w=0.f;          // a lamp ReSTIR owns at the primary vertex (restirHere)
                } else if(scatterCount && !(bent||entered) && slabPane>=0.f) {
                    // The density with which light sampling at the last vertex produces this very path:
                    // the lamp's area density over the solid angle a unit of its area spans there,
                    // 1 / distance^2 along a straight line, slabSpread along the refracted path through
                    // one slab. 0 if that vertex's light-grid cell cannot select the face.
                    V span=s.point-prevPos;
                    float spread=1.f/fmaxf(dot3(span,span),1e-12f);
                    if(slabPane>0.f) {
                        const bool ice=slabPane>=100.f;
                        const float thick=ice?slabPane-100.f:slabPane;
                        float cosI=fabsf(dot3(prevDir,entry)), tangent=sqrtf(fmaxf(0.f,1.f-cosI*cosI))/fmaxf(cosI,1e-4f);
                        spread=slabSpread(tangent,fabsf(dot3(span,entry))-thick,thick,indexOf(ice?6u:1u,1));
                    }
                    w=powerHeuristic(prevPdf,emitterAreaPdf(prevCell,s)/fmaxf(spread*fabsf(dot3(dir,s.ng)),1e-20f));
                }
                V c=throughput*s.emission*w;
                radiance=radiance+c; diffuseRadiance=diffuseRadiance+c*share;
            }
            p=s.point;
            vertex.medium=false;
            vertex.wo=-dir;
            vertex.bsdf=makeBsdf(s,vertex.wo);
            if(guideAlbedo && !scatterCount) *guideAlbedo=vec(sat(s.albedo.x+s.f0.x),sat(s.albedo.y+s.f0.y),sat(s.albedo.z+s.f0.z));
        }
        // The terminal segment ends at the next scattering event (its emission is already counted).
        if(last) break;
        // ---- next-event estimation at the scattering vertex
        bool split=demod && !scatterCount && direct && !inMedium;
        // continues: further scattering vertices follow. Either way one BSDF sample leaves this
        // vertex (at the cap it only collects emission), so light samples always use MIS weights.
        bool continues=(params.flags&GI) && scatterCount+1<maxScatter;
        // Real time with GI and light sampling stops at the cap without the terminal BSDF segment: light sampling is
        // then the only strategy for direct light at this vertex and takes the whole weight (a MIS share left to a
        // BSDF sample that is never traced was simply lost).
        const bool soleNee=!continues && !strict && (params.flags&GI) && !(params.flags&NO_NEE);
        // One shadow ray per vertex: every light strategy (key light, emitter RIS, environment) offers its
        // candidate to a streaming reservoir weighted by the unshadowed contribution; the one kept is
        // scaled by sum / weight (unbiased one-sample combination of the strategies).
        Shadow job; float jobWeight=0.f, jobSum=0.f;
        auto offer=[&](const Shadow& c) {
            float w=luminance(c.clear)+luminance(c.glassy);
            if(!(w>0.f)) return;
            jobSum+=w;
            if(random01(seed)*jobSum<w) { job=c; jobWeight=w; }
        };
        V ng=inMedium?gray(0.f):vertex.bsdf.ng;
        V origin=p;
        float mapped=0.f;
        KeyLight k=strict?keyLight():keyLightIn(media);
        if(!inMedium) {
            const Bsdf& m=vertex.bsdf;
            if(split) { demod->valid=true; demod->albedo=m.diffuse; }
            float nv=dot3(m.ns,vertex.wo);
            V c=gray(0.f);
            mapped=k.sun && !strict?photonCoverage(p):0.f;
            if(mapped>0.f) {
                // Caustic photons arrive along the (refracted) key-light direction they replace.
                c=diffuseBrdf(m,nv,fabsf(dot3(m.ns,k.dir)))*photonFilter(p,m.ng,gray(0.f),false)*(mapped*(1.f-m.translucency));
                if(split) demod->caustic=true;
            }
            // Optional artistic floor (off in reference mode) so sealed caves are not pure black.
            if(!scatterCount && !strict) c=c+diffuseIrradianceBrdf(m,nv)*vec(.80f,.90f,1.10f)*(PI*params.camera[C_AMBIENT]);
            c=throughput*c;
            radiance=radiance+c; diffuseRadiance=diffuseRadiance+c*(split?gray(1.f):share);
        }
        if(maximum(k.E)>1e-7f && !((params.flags&SUN_ONLY) && !k.sun)) {
            V wi=sampleKeyCone(k,seed);
            BsdfEval e=evalScatter(vertex,wi);
            if(maximum(e.value)>0.f) {
                // L/pdf = (E/solid)/(1/solid). Through a dielectric inside the photon footprint
                // the photon map owns the diffuse lobe; the glossy lobe keeps this ray.
                float w=soleNee?1.f:powerHeuristic(1.f/k.solid,e.pdf);
                V full=throughput*e.value*k.E*w, fullD=throughput*e.diffuse*k.E*w;
                V glassy=strict?full:throughput*(e.value-e.diffuse*mapped)*k.E;
                V glassyD=strict?fullD:throughput*e.diffuse*k.E*(1.f-mapped);
                if(!split) { fullD=full*share; glassyD=glassy*share; }
                offer({inMedium?origin:offsetPoint(origin,ng,wi),wi,full,glassy,fullD,glassyD,k.bend,FAR_RAY,0.f});
            }
        }
        // ReSTIR DI owns the lamps at the camera-visible surface (reservoir from the camera and spatial passes)
        const bool restirHere=(params.flags&RESTIR) && !strict && demod && !scatterCount && direct && !inMedium && params.restirFinal;
        if(restirHere && !(params.flags&(SUN_ONLY|NO_NEE))) {
            const ReservoirDI r=params.restirFinal[pixel];
            LampPoint lp;
            if(r.light>=0 && r.W>0.f && lampInCell(lightCellOf(p),r.light) && lampPoint(r,p,lp)) {
                const BsdfEval e=evalScatter(vertex,lp.wi);
                if(maximum(e.value)>0.f) {
                    const float inv=r.W*lp.cosL/lp.d2;          // contribution weight in solid angle (1 / effective pdf)
                    const V c=throughput*e.value*lp.L*inv, d=split?throughput*e.diffuse*lp.L*inv:c*share;
                    const V start=offsetPoint(origin,ng,lp.wi);
                    const V segment=offsetPoint(lp.point,lp.normal,-lp.wi)-start;
                    const float length=sqrtf(dot3(segment,segment)), distance=sqrtf(lp.d2);
                    if(length>1e-5f)
                        offer({start,segment*(1.f/length),c,c,d,d,lp.normal,length,fmaxf(0.f,distance-length),
                               1.f/r.W,throughput*lp.L*inv,true});
                }
            }
        } else if(!(params.flags&(SUN_ONLY|NO_NEE))) {
            // Resampled importance sampling over four light candidates: one is chosen in proportion
            // to its unshadowed contribution (BSDF x radiance x geometry) and gets the single shadow
            // ray. Unbiased: W = mean(candidate weights) / target(chosen). The MIS weight against BSDF
            // sampling uses the candidate pdf on both sides, so the strategies still sum to one.
            V wi=gray(0.f),L=gray(0.f),target=gray(0.f),targetNg=gray(0.f);
            float distance=0.f,pdf=0.f,wsum=0.f,chosen=0.f;
            BsdfEval e{};
            #pragma unroll 1
            for(int r=0,candidates=scatterCount?1:4;r<candidates;++r) {
                V cwi,cL,ct,cn; float cd,cp;
                if(!sampleEmitter(p,seed,cwi,cd,cL,cp,ct,cn)) continue;
                BsdfEval ce=evalScatter(vertex,cwi);
                float goal=luminance(ce.value*cL);
                if(!(goal>0.f)) continue;
                float weight=goal/cp;
                wsum+=weight;
                if(random01(seed)*wsum<weight) { wi=cwi; L=cL; target=ct; targetNg=cn; distance=cd; pdf=cp; e=ce; chosen=goal; }
            }
            if(chosen>0.f) {
                {
                    float w=(soleNee?1.f:powerHeuristic(pdf,e.pdf))*wsum/((scatterCount?1.f:4.f)*chosen);
                    V c=throughput*e.value*L*w, d=split?throughput*e.diffuse*L*w:c*share;
                    // Visibility runs between the offset receiver and the sampled emitter point lifted
                    // off its surface, so an occluder right in front of the lamp is still found; the
                    // remainder of the true distance still counts for extinction.
                    V start=inMedium?origin:offsetPoint(origin,ng,wi);
                    V segment=offsetPoint(target,targetNg,-wi)-start;
                    float length=sqrtf(dot3(segment,segment));
                    if(length>1e-5f)
                        offer({start,segment*(1.f/length),c,c,d,d,targetNg,length,fmaxf(0.f,distance-length),
                               pdf*fmaxf(-dot3(targetNg,wi),0.f)/(distance*distance),
                               throughput*L*(wsum/((scatterCount?1.f:4.f)*chosen))});
                }
            }
        }
        nee=skyNee && !scatterCount && !(params.flags&(SUN_ONLY|NO_NEE));
        if(nee) {
            V wi,L; float pdf;
            if(sampleEnv(seed,wi,L,pdf)) {
                BsdfEval e=evalScatter(vertex,wi);
                if(maximum(e.value)>0.f) {
                    float w=(soleNee?1.f:powerHeuristic(pdf,e.pdf))/pdf;
                    V c=throughput*e.value*L*w, d=split?throughput*e.diffuse*L*w:c*share;
                    offer({inMedium?origin:offsetPoint(origin,ng,wi),wi,c,c,d,d,gray(0.f),FAR_RAY,0.f});
                }
            }
        }
        // Every traced estimate survives Russian roulette with probability min(1, unshadowed contribution
        // on screen / 0.04); selection and roulette both divide by their probability (unbiased).
        if(jobWeight>0.f) {
            const float jobScale=jobSum/jobWeight;
            float keep=fminf(1.f,fmaxf(luminance(job.clear),luminance(job.glassy))*jobScale*currentExposure()*25.f);
            if(keep>0.f && random01(seed)<keep) {
                bool crossed;
                V slabNormal; float pane; unsigned glass;
                V T=shadowRay(job.origin,job.dir,job.limit,job.extra,media,
                              job.lamp>0.f?gray(0.f):job.bend,crossed,seed,slabNormal,pane,glass)*(jobScale/keep);
                // ReSTIR visibility reuse: a lamp sample found blocked is not handed to the next frame
                if(job.owned && (params.restirMode&2) && maximum(T)<=0.f) { ReservoirDI& r=params.restirFinal[pixel]; r.light=-1; r.W=0.f; }
                V c=crossed?job.glassy:job.clear, d=crossed?job.glassyD:job.clearD;
                if(pane>0.f) {
                    // The lamp point lies behind a parallel slab. Light reaches this vertex from it along the
                    // refracted path, not along the line the sample was drawn for: it arrives from `way`,
                    // crosses both faces at the angle of that path, and a unit of lamp area spans
                    // spread x cosine of solid angle here instead of cosine / distance^2. The estimate is
                    // rebuilt on that path: BSDF at the refracted direction, Fresnel and absorption, and
                    // the density of the refracted direction, which is exactly what a BSDF path through
                    // the slab computes for it, so the MIS weights of the two strategies sum to one.
                    const V line=job.dir, lampNormal=job.bend;
                    const float far=job.limit+job.extra, n=indexOf(glass,1);
                    V span=line*far, side=span-slabNormal*dot3(span,slabNormal);
                    float height=fabsf(dot3(span,slabNormal)), reach=sqrtf(dot3(side,side));
                    float tangent=slabTangent(reach,height-pane,pane,n);
                    V way=unit(side*(reach>1e-6f?tangent/reach:0.f)-slabNormal);
                    Interface in=solveInterface(way,slabNormal,1.f,n);
                    V through=beer(glass,pane/fmaxf(-dot3(in.refracted,slabNormal),1e-3f))*((1.f-in.fresnel)*(1.f-in.fresnel));
                    BsdfEval e=evalScatter(vertex,way);
                    // Density of `way` (solid angle), and of the line the sample was drawn along.
                    float light=job.lamp/fmaxf(slabSpread(tangent,height-pane,pane,n)*fmaxf(0.f,-dot3(lampNormal,way)),1e-20f);
                    float drawn=job.lamp*far*far/fmaxf(-dot3(lampNormal,line),1e-6f);
                    float w=light<1e19f?(soleNee || job.owned?1.f:powerHeuristic(light,e.pdf))*drawn/light:0.f;
                    c=job.base*e.value*through*w;
                    d=split?job.base*e.diffuse*through*w:c*share;
                }
                radiance=radiance+c*T;
                diffuseRadiance=diffuseRadiance+d*T;
            }
        }
        // Neural radiance cache, after this vertex's next-event estimation.
        if(nrc && !inMedium) {
            NrcRecord* store=static_cast<NrcRecord*>(params.nrcRecords);
            const V n=vertex.bsdf.ns, w=vertex.wo;
            // Reflectance factorization: the cache stores outgoing radiance / reflectance, and the
            // texture detail comes back from the actual material here.
            V reflect=vertex.bsdf.diffuse+specularAlbedo(vertex.bsdf.f0,sqrtf(vertex.bsdf.alpha),fabsf(dot3(n,w)));
            reflect=vec(fmaxf(reflect.x,.02f),fmaxf(reflect.y,.02f),fmaxf(reflect.z,.02f));
            const V weight=throughput*reflect;
            if((nrc==2 || nrc==3) && scatterCount==1 && continues) {
                // Direct light here was just estimated exactly (NEE, MIS weights as if the path went
                // on); the cache supplies the indirect remainder.
                unsigned slot=atomicAdd(params.nrcQueryCount,1u);
                if(slot<NRC_QUERY_CAPACITY && nrc==3) {
                    NrcQuery q;
                    q.p[0]=p.x; q.p[1]=p.y; q.p[2]=p.z; q.n[0]=n.x; q.n[1]=n.y; q.n[2]=n.z;
                    q.w[0]=w.x; q.w[1]=w.y; q.w[2]=w.z;
                    q.weight[0]=weight.x; q.weight[1]=weight.y; q.weight[2]=weight.z;
                    q.pixel=pixel;
                    static_cast<NrcQuery*>(params.nrcQueries)[slot]=q;
                    frozen=true; imageRadiance=radiance; imageDiffuse=diffuseRadiance;
                } else if(slot<NRC_QUERY_CAPACITY) {
                    NrcQuery q;
                    q.p[0]=p.x; q.p[1]=p.y; q.p[2]=p.z; q.n[0]=n.x; q.n[1]=n.y; q.n[2]=n.z;
                    q.w[0]=w.x; q.w[1]=w.y; q.w[2]=w.z;
                    q.weight[0]=weight.x; q.weight[1]=weight.y; q.weight[2]=weight.z;
                    q.pixel=pixel;
                    static_cast<NrcQuery*>(params.nrcQueries)[slot]=q;
                    break;
                }
            }
            if((nrc==1 || nrc==3) && scatterCount==1 && continues && recordSlot<0) {
                unsigned slot=atomicAdd(params.nrcCount,1u);
                if(slot<NRC_CAPACITY) {
                    NrcRecord r;
                    r.p[0]=p.x; r.p[1]=p.y; r.p[2]=p.z; r.n[0]=n.x; r.n[1]=n.y; r.n[2]=n.z;
                    r.w[0]=w.x; r.w[1]=w.y; r.w[2]=w.z;
                    r.throughput[0]=weight.x; r.throughput[1]=weight.y; r.throughput[2]=weight.z;
                    r.target[0]=radiance.x; r.target[1]=radiance.y; r.target[2]=radiance.z;
                    store[slot]=r;
                    recordSlot=int(slot);
                }
            }
        }
        // ---- continue the path
        ++scatterCount;
        // Real time with GI and light sampling: the cap is a declared truncation (no terminal segment).
        if(soleNee) break;
        last=!continues;
        fromWater=!strict && kind(media.current)==3; exitState=0;
        V wi;
        if(inMedium) {
            wi=sampleHenyeyGreenstein(dir,vertex.g,seed);
            prevPdf=henyeyGreenstein(dot3(dir,wi),vertex.g);
            sunShare=gray(1.f);
        } else {
            if(!sampleBsdf(vertex.bsdf,vertex.wo,seed,wi)) break;
            BsdfEval e=evalBsdf(vertex.bsdf,vertex.wo,wi);
            if(!(e.pdf>0.f) || maximum(e.value)<=0.f) break;
            throughput=throughput*e.value*(1.f/e.pdf);
            prevPdf=e.pdf;
            if(split) share=ratio3(e.diffuse,e.value);
            sunShare=gray(1.f)-ratio3(e.diffuse,e.value)*mapped;
        }
        if(scatterCount>=(strict?2:1)) {
            // Roulette on the radiometric throughput, without the eta^2 radiance scaling.
            float survive=clampf(maximum(throughput)/eta2,strict?.20f:.10f,strict?.86f:.90f);
            if(random01(seed)>survive) break;
            throughput=throughput/survive;
        }
        restirPrev=restirHere;
        prevPos=p; prevDir=wi; prevCell=params.flags&NO_NEE?-1:lightCellOf(p);
        envSampled=nee; keyVisible=true; bent=false; entered=false; chain=0; direct=false; slabPane=0.f;
        dir=wi;
        o=inMedium?p:offsetPoint(p,ng,dir);
    }
    if(demod) demod->diffuse=frozen?imageDiffuse:diffuseRadiance;
    // Training targets: radiance that arrived after each recorded vertex, divided by the
    // throughput there = a one-sample estimate of the radiance leaving that vertex.
    if(recordSlot>=0) {
        NrcRecord& r=static_cast<NrcRecord*>(params.nrcRecords)[recordSlot];
        float end[3]={radiance.x,radiance.y,radiance.z};
        for(int c=0;c<3;++c) r.target[c]=r.throughput[c]>1e-6f?(end[c]-r.target[c])/r.throughput[c]:0.f;
        if(!(r.throughput[0]>1e-6f && r.throughput[1]>1e-6f && r.throughput[2]>1e-6f)) r.throughput[0]=r.throughput[1]=r.throughput[2]=0.f;
    }
    return frozen?imageRadiance:radiance;
}
// Where a world point (or a direction, for the sky) was in the previous frame, in
// continuous pixel coordinates of the previous image.
SG bool previousPixel(V world,bool direction,float& px,float& py) {
    const float* c=params.previous;
    V rel=direction?world:world-read3(c);
    float z=dot3(rel,read3(c+3));
    if(!params.historyValid || z<=1e-4f) return false;
    px=(.5f+.5f*dot3(rel,read3(c+6))/(z*c[12]*c[13]))*params.prevWidth;
    py=(.5f+.5f*dot3(rel,read3(c+9))/(z*c[12]))*params.prevHeight;
    return true;
}
SG void writeMotion(uint3 id,int at,V world,bool direction,float gloss,V normal) {
    if(params.dlssOn) return;   // DLSS gets its own motion vectors (writeDlss)
    float px=0.f,py=0.f;
    bool ok=previousPixel(world,direction,px,py);
    if(params.motion) params.motion[at]=four(vec(px,py,gloss),ok?1.f:0.f);
    if(params.flow) {
        params.flow[2*at]=ok?id.x+.5f-px:0.f;
        params.flow[2*at+1]=ok?id.y+.5f-py:0.f;
    }
    if(params.normalGuide) params.normalGuide[at]=four(normal,0.f);
}
// DLSS Ray Reconstruction guides and motion from the jittered sample to its unjittered position in the
// previous frame (render pixels). The noisy colour is written by the finish pass.
SG void writeDlssGuides(uint3 id,int at,float jx,float jy,V world,bool direction,V diffuse,V specular,V normal,
                        float roughness,float depth) {
    if(!params.dlssOn) return;
    float px=0.f,py=0.f;
    bool ok=previousPixel(world,direction,px,py);
    // NGX (D3D/Vulkan convention) expects row 0 at the top: rows and the vertical motion flip.
    const int x=int(id.x), y=params.height-1-int(id.y);
    surf2Dwrite(make_float4(diffuse.x,diffuse.y,diffuse.z,1.f),params.dlssSurface[1],x*16,y);
    surf2Dwrite(make_float4(specular.x,specular.y,specular.z,1.f),params.dlssSurface[2],x*16,y);
    surf2Dwrite(make_float4(normal.x,normal.y,normal.z,roughness),params.dlssSurface[3],x*16,y);
    surf2Dwrite(depth,params.dlssSurface[4],x*4,y);
    surf2Dwrite(make_float2(ok?px-(id.x+jx):0.f,ok?(id.y+jy)-py:0.f),params.dlssSurface[5],x*8,y);
}
// Camera path starts after the primary hit. All of them run through one walk() site.
// ReSTIR DI, camera pass: initial candidates at the primary surface and the temporal reuse; leaves the surface for the
// spatial pass and the next frame.
SG void restirCamera(int at,const Hit& h,const Surface& first,V dir,unsigned seed) {
    const Bsdf m=makeBsdf(first,-dir);
    Scatter v; v.bsdf=m; v.wo=-dir; v.medium=false; v.g=0.f;
    const V p=first.point;
    const int cell=lightCellOf(p);
    ResBuild b=resStart();
    if(cell>=0) {
        const LightSlot* slots=params.lightCells+cell*LIGHT_SLOTS;
        for(int i=0;i<params.restirCandidates;++i) {
            const float u=random01(seed);
            int k=0;
            while(k<LIGHT_SLOTS-1 && slots[k].cdf<=u) ++k;
            ReservoirDI c{int(slots[k].index==0xffffffffu?-1:int(slots[k].index)),random01(seed),random01(seed),random01(seed),0.f,0.f,0.f,0.f};
            float target=0.f, w=0.f;
            if(c.light>=0) {
                LampPoint s;
                if(lampPoint(c,p,s)) {
                    const BsdfEval e=evalScatter(v,s.wi);
                    target=fmaxf(luminance(e.value*s.L),0.f)*s.cosL/s.d2;
                    const float pA=slotProbability(slots,k)/params.emitters[c.light].corner.w;   // area density
                    w=pA>0.f?target/pA:0.f;
                }
            }
            resAdd(b,c,target,w,1.f,seed);
        }
    } else b.r.M=float(params.restirCandidates);
    // Visibility reuse (Bitterli et al. 2020): the kept candidate is tested with one ray; behind an opaque occluder it is
    // dropped (W = 0, its candidate count stays), so the reused reservoirs carry lamps that are actually visible.
    // Transmissive occluders (glass, water, films) keep it: the walk's shadow ray resolves those connections.
    if(b.r.light>=0 && (params.restirMode&1)) {
        LampPoint s;
        if(lampPoint(b.r,p,s)) {
            const V start=offsetPoint(p,first.ng,s.wi);
            const V seg=offsetPoint(s.point,s.normal,-s.wi)-start;
            const float len=sqrtf(dot3(seg,seg));
            if(len>1e-5f) {
                const Hit o=trace(start,seg*(1.f/len),len);
                if(o.t>=0.f && !transmissive(materialOf(o))) { b.r.light=-1; b.wsum=0.f; }
            }
        }
    }
    const float Minit=b.r.M;
    // temporal: the same surface in the previous frame (motion by reprojection of the point)
    float px,py, Mprev=0.f; F4 pg{0.f,0.f,0.f,-1.f}, pn{0.f,0.f,0.f,0.f};
    if((params.restirMode&8) && params.restirPrev && params.restirPrevValid && params.historyValid && previousPixel(p,false,px,py)) {
        const int ix=int(floorf(px)), iy=int(floorf(py));
        if(ix>=0 && iy>=0 && ix<params.prevWidth && iy<params.prevHeight) {
            const int j=iy*params.prevWidth+ix;
            pg=params.restirPrevGeom[j]; pn=params.restirPrevNormal[j];
            if(restirSimilar(p,m.ns,h.t,pg,pn)) {
                ReservoirDI r=params.restirPrev[j];
                Mprev=fminf(r.M,params.restirCap*float(params.restirCandidates));
                const float t=restirTarget(v,cell,r,p);
                resAdd(b,r,t,t*r.W*Mprev,Mprev,seed);
            }
        }
    }
    float Z=Minit;
    if(!(params.restirMode&4)) Z=b.r.M;
    else if(Mprev>0.f && b.r.light>=0) {
        LampPoint y;
        if(lampPoint(b.r,p,y) && restirDomain(vec(pg.x,pg.y,pg.z),vec(pn.x,pn.y,pn.z),lightCellOf(vec(pg.x,pg.y,pg.z)),b.r,y)) Z+=Mprev;
    }
    params.restirTemporal[at]=resEnd(b,Z);
    params.restirGeom[at]=four(p,h.t);
    params.restirNormal[at]=four(m.ns,0.f);
    unsigned* hw=params.restirHit+4*size_t(at);
    hw[0]=__float_as_uint(h.t); hw[1]=h.primitive; hw[2]=h.instance; hw[3]=h.uv;
}
// ReSTIR DI, spatial pass (test mode 16, between the camera and walk passes): this pixel's reservoir and those of
// restirNeighbours random neighbours within restirRadius pixels whose primary surfaces are similar, re-targeted at
// this pixel's BSDF.
extern "C" __global__ void __raygen__restir() {
    const uint3 id=optixGetLaunchIndex();
    const int at=int(id.y)*params.width+int(id.x);
    const F4 g=params.restirGeom[at];
    if(!(g.w>0.f)) { params.restirFinal[at]=ReservoirDI{-1,0.f,0.f,0.f,0.f,0.f,0.f,0.f}; return; }
    const unsigned* hw=params.restirHit+4*size_t(at);
    const Hit h={__uint_as_float(hw[0]),hw[1],hw[2],hw[3]};
    const PixelInfo info=params.pixelInfo[at];
    const V eye=cameraOrigin(), dir=rayDirection(params.camera,id.x+info.jx,id.y+info.jy);
    const Surface s=unpack(h,eye,dir);
    Scatter v; v.bsdf=makeBsdf(s,-dir); v.wo=-dir; v.medium=false; v.g=0.f;
    const V p=s.point, n=v.bsdf.ns;
    const int cell=lightCellOf(p);
    unsigned seed=hash32(unsigned(at)*0x9e3779b9u^hash32(unsigned(params.frame)*0x7feb352du+0x3c6ef372u));
    ResBuild b=resStart();
    float Ms[9]; int idx[9]; int used=0;
    {
        const ReservoirDI r=params.restirTemporal[at];
        const float t=restirTarget(v,cell,r,p);
        resAdd(b,r,t,t*r.W*r.M,r.M,seed);
        Ms[used]=r.M; idx[used++]=at;
    }
    for(int i=0;i<((params.restirMode&16)?min(params.restirNeighbours,8):0);++i) {
        const float rad=params.restirRadius*sqrtf(random01(seed)), phi=2.f*PI*random01(seed);
        const int x=int(id.x)+int(rad*cosf(phi)), y=int(id.y)+int(rad*sinf(phi));
        if(x<0 || y<0 || x>=params.width || y>=params.height || (x==int(id.x) && y==int(id.y))) continue;
        const int j=y*params.width+x;
        if(!restirSimilar(p,n,g.w,params.restirGeom[j],params.restirNormal[j])) continue;
        const ReservoirDI r=params.restirTemporal[j];
        const float t=restirTarget(v,cell,r,p);
        resAdd(b,r,t,t*r.W*r.M,r.M,seed);
        Ms[used]=r.M; idx[used++]=j;
    }
    // Z: candidate counts of the combined reservoirs whose pixels could have produced the kept sample
    float Z=0.f;
    if(b.r.light>=0) {
        LampPoint y;
        if(lampPoint(b.r,p,y)) {
            Z=Ms[0];                                   // this pixel: its target is non-zero (the sample was kept)
            for(int k=1;k<used;++k) {
                const F4 q=params.restirGeom[idx[k]], qn=params.restirNormal[idx[k]];
                const V qp=vec(q.x,q.y,q.z);
                if(restirDomain(qp,vec(qn.x,qn.y,qn.z),lightCellOf(qp),b.r,y)) Z+=Ms[k];
            }
        }
    }
    params.restirFinal[at]=resEnd(b,(params.restirMode&4)?Z:b.r.M);
}
struct Start { V origin,dir,weight; Media media; int band; bool guide,skyNee,traced,demod,noSun,scatterOnly,light,reflect; };
extern "C" __global__ void __raygen__camera() {
    uint3 id=optixGetLaunchIndex();
    int at=id.y*params.width+id.x;
    unsigned seed=hash32(at^hash32(unsigned(params.frame)+0x548de12u));
    const bool reference=params.flags&REFERENCE;
    float jx=reference?random01(seed):params.dlssOn?params.jitter[0]:.5f;
    float jy=reference?random01(seed):params.dlssOn?params.jitter[1]:.5f;
    V eye=cameraOrigin(),dir=rayDirection(params.camera,id.x+jx,id.y+jy);
    float radius=params.camera[C_RADIUS]>0.f?params.camera[C_RADIUS]:FAR_RAY;
    Hit h=trace(eye,dir,radius*1.75f,OPTIX_RAY_FLAG_NONE,VIS_PRIMARY);   // entities: rasterized by vanilla
    Media medium={params.camera[C_UNDERWATER]>.5f?3u:0u,0u};
    V sigmaS,sigmaT; float g;
    bool cameraScatters=scatteringMedium(medium.current,sigmaS,sigmaT,g);
    if(h.t<0.f && !cameraScatters) {
        // Vanilla keeps drawing its own sky (clouds, celestial sprites) unless an HDRI replaces it.
        const V sky=skyRadiance(dir)+keyRadiance(keyLight(),dir);
        const float skyAlpha=params.hdri?1.f:0.f;
        if(!params.dlssOn) {
            params.sample[at]=four(sky,skyAlpha);
            params.guide[at]={0,0,0,0};
            params.lighting[at]={0,0,0,0};
            params.reflectance[at]={0,0,0,0};
        }
        writeMotion(id,at,dir,true,0.f,-dir);
        params.accum[at]=four(sky,0.f);
        params.pixelInfo[at]={skyAlpha,0.f,1.f,1.f,1.f,1.f,jx,jy};
        if(params.compositeDepth) params.compositeDepth[at]=1e4f;
        if(params.albedo) params.albedo[at]=four(gray(1.f),params.hdri?1.f:0.f);
        writeDlssGuides(id,at,jx,jy,dir,true,gray(0.f),gray(0.f),-dir,1.f,1e4f);
        if((params.flags&RESTIR) && params.restirGeom) restirInvalid(at);
        return;
    }
    bool hitSomething=h.t>=0.f;
    Surface first;
    if(hitSomething) first=unpack(h,eye,dir);
    if((params.flags&RESTIR) && !reference && params.restirGeom) {
        // ReSTIR DI at an opaque primary surface (the walk uses it only if the camera ray reaches it unscattered)
        if(hitSomething && !transmissive(first.material)) restirCamera(at,h,first,dir,hash32(seed^0x6a09e667u));
        else restirInvalid(at);
    }
    V guideAlbedo=hitSomething?first.albedo:gray(1.f);
    int maxScatter=reference?(1<<20):max(1,min(12,params.bounces));
    Start starts[6];
    int count=0;
    // The deterministic interface split needs a pure dielectric hit; glass frame texels take the
    // stochastic path. A scattering camera medium (under water, haze) is split too: both branches
    // start at the interface and carry the transmittance of the first segment, and one more start
    // (scatterOnly) follows the camera ray only if it scatters before the interface. A coin flip
    // between reflection and refraction here made the whole view through the surface noise.
    // Reference mode takes the stochastic interface instead: its band is fixed at this first
    // dielectric event and kept for the whole path (no green-only first refraction).
    bool glassy=hitSomething && dielectric(first.material) && first.coverage<=0.f && !reference;
    float virtualScale=1.f, slabDepth=0.f;
    V guideTint=gray(1.f);
    Boundary b{};
    if(!glassy) starts[count++]={eye,dir,gray(1.f),medium,-1,false,true,true,true};
    else {
        bool front=dot3(dir,first.ng)<0.f;
        b=boundary(medium,first.material,front,first.contact);
        Interface green=interfaceAt(dir,first.ng,first.point,first.material,b,1,params.camera[C_TIME],params.wavePhase);
        const V through=cameraScatters?mediumTransmittance(medium.current,h.t):beer(b.from,h.t);
        // Denoiser guides follow the stronger branch: the mirror image above 50% reflectance (grazing
        // views, total internal reflection), otherwise what is seen through the interface. Through a
        // single water surface the image of a point at distance d behind it appears at about d*ni/nt.
        const bool mirror=green.fresnel>.5f;
        if(kind(first.material)==3 && !mirror) virtualScale=green.eta;
        // Split bands only where glass acts as a prism. A parallel slab (panes, walls of
        // glass blocks) re-collimates every band, and water's dn ~ .006 is invisible.
        // Total reflection is decided per band: just past green's critical angle (glass to air,
        // 41.19 to 41.33 degrees) red still transmits about 30%, so green must not veto the split.
        bool split=(params.flags&DISPERSION) && kind(first.material)!=3 && (green.fresnel<1.f ||
            interfaceAt(dir,first.ng,first.point,first.material,b,0,params.camera[C_TIME],params.wavePhase).fresnel<1.f ||
            interfaceAt(dir,first.ng,first.point,first.material,b,2,params.camera[C_TIME],params.wavePhase).fresnel<1.f);
        // Parallel slab (pane, wall of glass blocks, ice sheet) entered from the camera's medium: the
        // exit face is probed once and the whole slab is resolved in closed form, internal reflections
        // and absorption included: T = (1-F1)(1-F2)a / (1 - F1 F2 a^2), R = F1 + (1-F1)^2 F2 a^2 / (1 - F1 F2 a^2)
        // with a = exp(-sigma * path inside). The transmitted walk starts behind the slab. Before, the
        // refracted walk tossed a coin at the exit face: in the ~5% of frames that chose the internal
        // reflection a pixel showed a different surface, radiance and denoiser guides alike, which is
        // the speckle seen through glass. Only the lateral offset of the weak repeated images is dropped.
        bool slab=false;
        V slabR=gray(0.f),slabT=gray(0.f),slabOrigin=gray(0.f),slabDir=gray(0.f);
        Media slabMedia{};
        // The probe only makes sense behind an entry face. Seen from inside glass the first interface
        // is already the exit: its bands leave in different directions whatever lies beyond.
        // A parallel surface met inside the glass that is not its exit (a wall the block rests on)
        // also ends the split: there the bands land within 0.4% of the glass thickness of each other.
        if(kind(first.material)!=3 && green.fresnel<1.f && front) {
            V inside=offsetPoint(first.point,first.ng,green.refracted);
            Hit exit=trace(inside,green.refracted,8.f,OPTIX_RAY_FLAG_NONE,VIS_PRIMARY);
            if(exit.t>0.f) {
                Surface back=unpack(exit,inside,green.refracted);
                if(fabsf(dot3(back.ng,first.ng))>.9999f) {
                    split=false;
                    Boundary bo=boundary(b.next,back.material,dot3(green.refracted,back.ng)<0.f,back.contact);
                    if(front && dielectric(back.material) && back.coverage<=0.f &&
                       bo.to==medium.current && bo.next.current==medium.current && !bo.next.outer) {
                        Interface out=interfaceAt(green.refracted,back.ng,back.point,back.material,bo,1,params.camera[C_TIME],params.wavePhase);
                        if(out.fresnel<1.f) {
                            V a=beer(b.next.current,exit.t);
                            float f1=green.fresnel,f2=out.fresnel, scale=green.eta*green.eta*out.eta*out.eta;
                            V d=gray(1.f)-a*a*(f1*f2);
                            slabT=vec(a.x/d.x,a.y/d.y,a.z/d.z)*((1.f-f1)*(1.f-f2)*scale);
                            slabR=gray(f1)+vec(a.x*a.x/d.x,a.y*a.y/d.y,a.z*a.z/d.z)*((1.f-f1)*(1.f-f1)*f2);
                            slabOrigin=offsetPoint(back.point,back.ng,out.refracted);
                            slabDir=out.refracted; slabMedia=bo.next;
                            slabDepth=exit.t;
                            slab=true;
                        }
                    }
                }
            }
        }
        // Deterministically split this first interface. Tiny Fresnel probabilities
        // no longer produce rare, very bright reflections while the camera moves.
        V fresnel=slab?slabR:gray(green.fresnel);
        Interface bands[3];
        bands[1]=green;
        if(split) for(int k=0;k<3;k+=2) {
            bands[k]=interfaceAt(dir,first.ng,first.point,first.material,b,k,params.camera[C_TIME],params.wavePhase);
            if(k==0) fresnel.x=bands[k].fresnel; else fresnel.z=bands[k].fresnel;
        }
        // Sun glitter (real time): water's capillary roughness spreads the sun's mirror image into
        // a glossy highlight, evaluated here by next-event estimation, instead of one reflected ray
        // per pixel hitting or missing the 0.27 degree disc (single-pixel sparkles while waves move).
        // The moon gets the same highlight: the reflected walk below never sees the key light's
        // disc (noSun), so whichever light is up needs this substitute, or its reflection is lost.
        const KeyLight key=keyLight();
        bool glitter=!reference && kind(first.material)==3 && front && !medium.current &&
                     !((params.flags&SUN_ONLY) && !key.sun);
        if(glitter) {
            V n=unit(green.reflected-dir), v=-dir, l=key.dir, hh=unit(l+v);
            float nl=dot3(n,l), nv=dot3(n,v);
            if(maximum(key.E)>0.f && nl>0.f && nv>0.f) {
                const float a2=.05f*.05f*.05f*.05f;
                V spec=schlick(gray(.02f),sat(dot3(v,hh)))*(ggxD(sat(dot3(n,hh)),a2)*smithVis(nl,nv,a2)*nl);
                // Same unbiased roulette as other shadow rays: away from the highlight the ray is rare.
                float keep=fminf(1.f,luminance(spec*key.E)*currentExposure()*25.f);
                // The shadow ray runs in the walk pass (its single call site): a light-only start.
                if(keep>0.f && random01(seed)<keep)
                    starts[count++]={offsetPoint(first.point,first.ng,l),l,spec*key.E*through*(1.f/keep),medium,1,
                                     false,false,false,false,false,false,true};
            }
        }
        starts[count++]={offsetPoint(first.point,first.ng,green.reflected),green.reflected,fresnel*through,
                         {b.from,medium.outer},reference?-1:1,mirror,true,false,false,glitter,false,false,true};
        // A prism refracts each band differently: all three bands are traced (each on its own channel),
        // so the colour is exact every frame. A single random band with weight 3 put pure-colour noise
        // into the 1-sample reconstruction input (neon speckles on glass edges).
        guideTint=slab?slabT*(1.f/fmaxf(green.eta*green.eta,1e-6f))*through:through*(1.f-bands[1].fresnel);
        if(slab) starts[count++]={slabOrigin,slabDir,slabT*through,slabMedia,reference?-1:1,!mirror,true,false,false};
        else for(int k=split?0:1;k<=(split?2:1);++k) if(bands[k].fresnel<1.f)
            starts[count++]={offsetPoint(first.point,first.ng,bands[k].refracted),bands[k].refracted,
                             (split?vec(k==0?1.f:0.f,k==1?1.f:0.f,k==2?1.f:0.f):gray(1.f))*through*((1.f-bands[k].fresnel)*bands[k].eta*bands[k].eta),
                             b.next,split?k:(reference?-1:1),!mirror && (!split || k==1),true,false,false};
        // The in-scattering companion is smooth: real time traces it for one pixel in four (weight 4).
        if(cameraScatters && (reference || random01(seed)<.25f))
            starts[count++]={eye,dir,gray(reference?1.f:4.f),medium,-1,false,true,true,false,false,true};
    }
    // Neural radiance cache: ~1/24 of the pixels trace full training paths each frame (a different
    // subset every frame); the rest stop at their second vertex once the cache is warm.
    int nrc=0;
    const bool nrcWarm=params.nrcReady && params.nrcValid && *params.nrcValid>=200000u;
    if((params.flags&NRC) && !reference && params.nrcParams && maxScatter>=3)
        nrc=hash32(unsigned(at)*9781u^unsigned(params.frame)*6271u)%24u==0u?1:nrcWarm?2:0;
    // Queue the starts for the walk pass (one atomic per pixel).
    unsigned base=atomicAdd(params.startCount,unsigned(count));
    for(int j=0;j<count;++j) {
        if(base+j>=params.startCapacity) break;
        const Start& s=starts[j];
        PathStart q;
        q.origin[0]=s.origin.x; q.origin[1]=s.origin.y; q.origin[2]=s.origin.z;
        q.dir[0]=s.dir.x; q.dir[1]=s.dir.y; q.dir[2]=s.dir.z;
        q.weight[0]=s.weight.x; q.weight[1]=s.weight.y; q.weight[2]=s.weight.z;
        q.media[0]=s.media.current; q.media[1]=s.media.outer;
        q.hit[0]=__float_as_uint(h.t); q.hit[1]=h.primitive; q.hit[2]=h.instance; q.hit[3]=h.uv;
        q.pixel=unsigned(at);
        const int mode=s.demod?(nrc==1?(nrcWarm?3:1):nrc):(nrc==1?1:0);
        q.bits=unsigned(s.band+1)|((s.guide?START_GUIDE:0u)|(s.skyNee?START_SKYNEE:0u)|(s.traced?START_TRACED:0u)|
               (s.demod?START_DEMOD:0u)|(s.noSun?START_NOSUN:0u)|(s.scatterOnly?START_SCATTERONLY:0u)|(s.light?START_LIGHT:0u)|(s.reflect?START_REFLECT:0u))<<2|
               unsigned(mode)<<12;
        params.starts[base+j]=q;
    }
    float coverage=1.f, distance=0.f, guideClass=1.f, gloss=1.f;
    V normal=-dir, point=dir;
    if(hitSomething) {
        V travel=dir*h.t;
        float edge=fmaxf(fabsf(travel.x),fmaxf(fabsf(travel.z),fabsf(travel.y)));
        float fade=sat((radius-edge)/fmaxf(4.f,radius*.42f));
        coverage=fade*fade*(3.f-2.f*fade);
        normal=dot3(dir,first.ng)<0.f?first.ng:-first.ng;
        guideClass=kind(first.material)==3?2.f:dielectric(first.material)?1.5f:1.f;
        distance=h.t;
        point=first.point;
        gloss=dielectric(first.material)?1.f:1.f-sqrtf(first.alpha);
    }
    if(params.albedo) params.albedo[at]=four(guideAlbedo,coverage);
    // Through glass or water the walk pass may replace the guides with the surface seen behind it:
    // it needs where that view starts (distance along the camera ray), how much it is compressed
    // (water), and the interface's transmittance to tint the albedo it reports.
    params.pixelInfo[at]={coverage,h.t+slabDepth,virtualScale,guideTint.x,guideTint.y,guideTint.z,jx,jy};
    if(!params.dlssOn) params.guide[at]=four(normal*guideClass,distance);
    writeMotion(id,at,point,!hitSomething,gloss,normal);
    // The composite is depth-tested against vanilla's depth buffer with the FIRST surface (glass and
    // water surfaces included), so geometry the tracer has not received yet is not painted over.
    if(params.compositeDepth) params.compositeDepth[at]=hitSomething?h.t*dot3(dir,read3(params.camera+3)):1e4f;
    if(params.dlssOn) {
        // Guides come from the first surface itself (deterministic per pixel, even when the camera
        // ray scattered in water first). Through clear glass or water they describe the surface seen
        // behind it, placed at its virtual position along the camera ray.
        // Mostly opaque texels of glass (frames of stained glass) are shaded as opaque surfaces.
        bool glass=hitSomething && dielectric(first.material) && first.coverage<.5f;
        V gNormal=normal, gPoint=point, diffuse=gray(0.f), f0=gray(0.f);
        float rough=1.f, distance=hitSomething?h.t:0.f;
        // Water is included: describing its surface as a rough mirror (roughness 0.5, no albedo) told
        // the reconstruction that everything seen through it is blurry lighting, and it blurred it.
        if(glass) {
            // Until the walk pass finds the surface behind it: a smooth dielectric mirror.
            f0=gray(kind(first.material)==3?.02f:.04f); rough=kind(first.material)==3?.05f:.02f;
        } else if(hitSomething) {
            // Ray Reconstruction wants the normal the BRDF was shaded with (normal maps included).
            Bsdf m=makeBsdf(first,-dir);
            diffuse=m.diffuse; f0=first.f0; rough=sqrtf(first.alpha); gNormal=m.ns;
        }
        float nv=fabsf(dot3(dir,gNormal));
        float depth=hitSomething?distance*dot3(dir,read3(params.camera+3)):1e4f;
        writeDlssGuides(id,at,jx,jy,gPoint,!hitSomething,diffuse,hitSomething?specularAlbedo(f0,rough,nv):gray(0.f),
                        gNormal,rough,depth);
    }
}

// Walk pass: one thread per queued start. Light-only starts (water glitter) trace their shadow ray here,
// so the whole frame has two trace call sites per loop (walk, shadowRay) and no primary-pass state.
extern "C" __global__ void __raygen__walk() {
    const unsigned index=optixGetLaunchIndex().x;
    const unsigned count=min(*params.startCount,params.startCapacity);
    if(index>=count) return;
    const PathStart q=params.starts[index];
    const unsigned flags=(q.bits>>2)&1023u;
    const int band=int(q.bits&3u)-1, mode=int(q.bits>>12);
    unsigned seed=hash32(index^hash32(q.pixel*0x9e3779b9u^unsigned(params.frame)*0x85ebca6bu));
    const V origin=vec(q.origin[0],q.origin[1],q.origin[2]), dir=vec(q.dir[0],q.dir[1],q.dir[2]);
    const V weight=vec(q.weight[0],q.weight[1],q.weight[2]);
    const Media media={q.media[0],q.media[1]};
    V result;
    if(flags&START_LIGHT) {
        bool crossed; V slabNormal; float pane; unsigned glass;
        result=shadowRay(origin,dir,FAR_RAY,0.f,media,gray(0.f),crossed,seed,slabNormal,pane,glass);
    } else {
        Hit h={__uint_as_float(q.hit[0]),q.hit[1],q.hit[2],q.hit[3]};
        const bool reference=params.flags&REFERENCE;
        int maxScatter=reference?(1<<20):max(1,min(12,params.bounces));
        // Real time: mirror images in glass and water get two scattering vertices (the main view keeps all).
        if(!reference && (flags&START_REFLECT)) maxScatter=min(maxScatter,2);
        V guideAlbedo=gray(-1.f);
        Demod demod{gray(0.f),gray(0.f),false,false};
        GuideSurface behind{};
        const bool guide=flags&START_GUIDE, skyNee=flags&START_SKYNEE;
        result=walk(origin,dir,h,flags&START_TRACED,media,band,seed,maxScatter,
                    guide && params.albedo?&guideAlbedo:nullptr,skyNee,(flags&START_DEMOD)?&demod:nullptr,mode,
                    guide && skyNee && params.dlssOn?&behind:nullptr,q.pixel,!(flags&START_NOSUN),flags&START_SCATTERONLY);
        if(guideAlbedo.x>=0.f) { F4& a=params.albedo[q.pixel]; a.x=guideAlbedo.x; a.y=guideAlbedo.y; a.z=guideAlbedo.z; }
        if(demod.valid && params.accumDiffuse) {
            params.accumDiffuse[q.pixel]=four(finite3(demod.diffuse),demod.caustic?2.f:1.f);
            params.reflectance[q.pixel]=four(demod.albedo,0.f);
        }
        if(behind.valid) {
            // Primary surface replacement: the guides describe the surface seen through the glass or
            // water, at its virtual position along the camera ray, with the interface's tint.
            const PixelInfo info=params.pixelInfo[q.pixel];
            const uint3 id=make_uint3(q.pixel%unsigned(params.width),q.pixel/unsigned(params.width),0u);
            const V eye=cameraOrigin(), view=rayDirection(params.camera,id.x+info.jx,id.y+info.jy);
            const V n=dot3(behind.normal,view)<0.f?behind.normal:-behind.normal;
            const float distance=info.guideBase+behind.distance*info.virtualScale, rough=sqrtf(behind.alpha);
            const V tint=vec(info.tintR,info.tintG,info.tintB);
            writeDlssGuides(id,int(q.pixel),info.jx,info.jy,eye+view*distance,false,behind.albedo*tint,
                            specularAlbedo(behind.f0,rough,fabsf(dot3(view,n)))*tint,n,rough,distance*dot3(view,read3(params.camera+3)));
        }
    }
    const V c=finite3(weight*result);
    if(maximum(c)>0.f) {
        F4* a=params.accum+q.pixel;
        atomicAdd(&a->x,c.x); atomicAdd(&a->y,c.y); atomicAdd(&a->z,c.z);
    }
}
// Finish pass: the summed radiance becomes the DLSS colour input, or the classic resolve inputs with the
// first surface's diffuse illumination demodulated (stored divided by its albedo; channels with almost
// no diffuse albedo stay in the remainder, as do emission, reflections and views through glass/water).
extern "C" __global__ void __raygen__finish() {
    const uint3 id=optixGetLaunchIndex();
    const int at=id.y*params.width+id.x;
    const PixelInfo info=params.pixelInfo[at];
    const V result=finite3(color3(params.accum[at]));
    if(params.dlssOn) {
        const float limit=64.f/currentExposure();
        surf2Dwrite(make_float4(fminf(result.x,limit),fminf(result.y,limit),fminf(result.z,limit),info.coverage),
                    params.dlssSurface[0],int(id.x)*16,params.height-1-int(id.y));
        return;
    }
    V other=result, lighting=gray(0.f), albedo=gray(0.f);
    const F4 dd=params.accumDiffuse[at];
    if(dd.w>0.f) {
        const V a=color3(params.reflectance[at]), d=color3(dd);
        const V mask=vec(a.x>=.02f?1.f:0.f,a.y>=.02f?1.f:0.f,a.z>=.02f?1.f:0.f);
        albedo=a*mask;
        other=other-d*mask;
        lighting=vec(mask.x>0.f?d.x/a.x:0.f,mask.y>0.f?d.y/a.y:0.f,mask.z>0.f?d.z/a.z:0.f);
    }
    params.sample[at]=four(other,info.coverage);
    params.lighting[at]=four(lighting,dd.w);
    params.reflectance[at]=four(albedo,0.f);
}

// ------------------------------------------------------------- Exposure and output
SG float exposureValue() { return currentExposure(); }
// Display pixel (x,y) of an ow x oh output: the nearest first-hit depth around the render pixel it
// shows (3x3), so jittered and upscaled silhouettes never fall behind vanilla's copy of the same edge.
SG void writeOutputDepth(int at,unsigned x,unsigned y,int ow,int oh) {
    if(!params.outputDepth || !params.compositeDepth) return;
    int rx=min(params.width-1,int((x+.5f)*params.width/float(ow))), ry=min(params.height-1,int((y+.5f)*params.height/float(oh)));
    float z=1e4f;
    for(int dy=-1;dy<=1;++dy) for(int dx=-1;dx<=1;++dx) {
        int sx=min(params.width-1,max(0,rx+dx)), sy=min(params.height-1,max(0,ry+dy));
        z=fminf(z,params.compositeDepth[sy*params.width+sx]);
    }
    params.outputDepth[at]=z;
}
SG unsigned displayColor(V c,float alpha) {
    // Continuous filmic shoulder with a neutral white point followed by sRGB.
    float a[3]={c.x,c.y,c.z}, exposure=exposureValue();
    unsigned out=__float2uint_rn(sat(alpha)*255.f)<<24;
    for(int i=0;i<3;++i) {
        float x=fmaxf(0.f,a[i])*exposure;
        float film=sat((x*(2.51f*x+.03f))/(x*(2.43f*x+.59f)+.14f));
        float gamma=film<=.0031308f?12.92f*film:1.055f*powf(film,1.f/2.4f)-.055f;
        out|=(__float2uint_rn(sat(gamma)*255.f)<<(8*i));
    }
    return out;
}
// Center-weighted log-luminance histogram over a sparse 1/16 pixel subset of a width x height image.
SG void meter(uint3 id,V c,int width,int height) {
    if(!params.histogram || (id.x&3u) || (id.y&3u)) return;
    float ev=log2f(fmaxf(luminance(c),1e-7f));
    int bin=min(EXPOSURE_BINS-1,max(0,int((ev+16.f)*(EXPOSURE_BINS/20.f))));
    float cx=(id.x+.5f)/width-.5f, cy=(id.y+.5f)/height-.5f;
    atomicAdd(params.histogram+bin,cx*cx+cy*cy<.09f?3u:1u);
}
extern "C" __global__ void __raygen__resolve() {
    uint3 id=optixGetLaunchIndex();
    int at=id.y*params.width+id.x;
    F4 current=params.sample[at], guide=params.guide[at], lit=params.lighting[at];
    V c=finite3(color3(current)), albedo=color3(params.reflectance[at]), lc=finite3(color3(lit));
    bool demodulated=lit.w>0.f;
    if(params.meterOnly) {
        // DLSS does the temporal work (and exposure is metered on its output): readLinear sees
        // this frame's raw radiance.
        params.resolved[at]=four(c+albedo*lc,1.f);
        return;
    }
    if(params.flags&REFERENCE) {
        // Progressive reference: running mean of independent jittered frames while camera,
        // scene and resolution stay unchanged. No spatial filter, no cap, no denoiser.
        V total=c+albedo*lc;
        F4 hist=params.prevHistory[at];
        bool keep=params.staticFrames>0 && params.historyValid && hist.w>0.f &&
                  params.prevWidth==params.width && params.prevHeight==params.height;
        float count=keep?hist.w+1.f:1.f;
        V mean=keep?mix3(color3(hist),total,1.f/count):total;
        meter(id,mean,params.width,params.height);
        params.history[at]=four(mean,count);
        params.lightingHistory[at]={0,0,0,0};
        params.resolved[at]=four(mean,count);
        params.output[at]=displayColor(mean,current.w);
        writeOutputDepth(at,id.x,id.y,params.width,params.height);
        return;
    }
    // Real time: radiance that carries texture detail (albedo, emission, reflections, views
    // through glass) keeps only a short history. The first surface's diffuse illumination,
    // which is smooth, gets a long motion-compensated history and is multiplied by THIS
    // frame's albedo, so moving textures are never blurred by repeated resampling.
    V other=c, light=lc;
    float countO=1.f, countL=1.f;
    F4 mv=params.motion[at];
    if(params.historyValid && mv.w>0.f) {
        bool sky=guide.w<=0.f;
        V n=color3(guide);
        float n2=dot3(n,n);
        V nUnit=n*rsqrtf(fmaxf(n2,1e-12f));
        V prevEye=read3(params.previous);
        V world=cameraOrigin()+rayDirection(params.camera,id.x+.5f,id.y+.5f)*guide.w;
        V rel=world-prevEye;
        float predicted=sqrtf(dot3(rel,rel));
        float fx=mv.x-.5f, fy=mv.y-.5f;
        int x0=__float2int_rd(fx), y0=__float2int_rd(fy);
        float ax=fx-x0, ay=fy-y0, wO=0.f, nO=0.f, wL=0.f, nL=0.f;
        V sumO=gray(0.f), sumL=gray(0.f);
        for(int k=0;k<4;++k) {
            int x=x0+(k&1), y=y0+(k>>1);
            float w=((k&1)?ax:1.f-ax)*((k>>1)?ay:1.f-ay);
            if(w<=1e-4f || unsigned(x)>=unsigned(params.prevWidth) || unsigned(y)>=unsigned(params.prevHeight)) continue;
            int prev=y*params.prevWidth+x;
            F4 g=params.prevGuide[prev];
            bool ok;
            if(sky) ok=g.w<=0.f;
            else {
                // Same surface: the previous sample lies on this pixel's tangent plane (robust
                // at grazing angles) and has the same normal and material class.
                V previousPoint=prevEye+rayDirectionSized(params.previous,x+.5f,y+.5f,params.prevWidth,params.prevHeight)*g.w;
                ok=g.w>0.f && fabsf(dot3(previousPoint-world,nUnit))<.02f+.003f*predicted &&
                   fabsf(dot3(n,color3(g))-n2)<.07f;
            }
            if(!ok) continue;
            F4 ho=params.prevHistory[prev];
            if(ho.w>0.f) { sumO=sumO+color3(ho)*w; wO+=w; nO+=ho.w*w; }
            if(demodulated) {
                F4 hl=params.prevLightingHistory[prev];
                if(hl.w>0.f) { sumL=sumL+color3(hl)*w; wL+=w; nL+=hl.w*w; }
            }
        }
        bool still=params.staticFrames>0;
        bool animated=params.camera[C_TIME]!=params.previous[C_TIME];
        bool movingWater=animated && n2>3.f;
        float gloss=mv.z;
        float capO=movingWater?5.f:still?64.f:n2>3.f?8.f:n2>1.8f?6.f:6.f-2.f*gloss*gloss;
        float capL=still?64.f:32.f;
        if(animated && lit.w>1.5f) capL=fminf(capL,8.f);   // moving caustics on this surface
        capO=fminf(capO,params.historyCap);
        capL=fminf(capL,params.historyCap);
        if(wO>.05f) { countO=fminf(nO/wO+1.f,capO); other=mix3(sumO*(1.f/wO),c,1.f/countO); }
        if(wL>.05f) { countL=fminf(nL/wL+1.f,capL); light=mix3(sumL*(1.f/wL),lc,1.f/countL); }
    }
    V combined=other+albedo*light;
    meter(id,combined,params.width,params.height);
    // Diagnostics: mean temporal history length over the metered pixels.
    if(params.histogram && !(id.x&3u) && !(id.y&3u)) {
        atomicAdd(params.histogram+EXPOSURE_BINS,unsigned(demodulated?countL:countO));
        atomicAdd(params.histogram+EXPOSURE_BINS+1,1u);
    }
    params.history[at]=four(other,countO);
    params.lightingHistory[at]=four(light,demodulated?countL:0.f);
    // The OptiX denoiser works in half precision: radiance far above display white (the
    // sun disc is ~6.6e4, its glints and refractions too) overflows it into flat blocks.
    // Clamp only its input, at 64x the current white point; history stays unclamped.
    V shown=combined;
    if(params.flags&DENOISE) {
        float limit=64.f/currentExposure();
        shown=vec(fminf(shown.x,limit),fminf(shown.y,limit),fminf(shown.z,limit));
    }
    params.resolved[at]=four(shown,countO);
    if(!(params.flags&DENOISE)) { params.output[at]=displayColor(combined,current.w); writeOutputDepth(at,id.x,id.y,params.width,params.height); }
}
// Runs once after the frame: robust mean of the 45..97th percentile in log2 space,
// partial adaptation (dark scenes end ~1 stop darker than daylight), asymmetric speed.
extern "C" __global__ void __raygen__exposure() {
    unsigned* bins=params.histogram;
    float* state=params.exposure;
    if(!bins || !state) return;
    float total=0.f;
    for(int i=0;i<EXPOSURE_BINS;++i) total+=float(bins[i]);
    if(total<1.f) return;
    float lo=.45f*total,hi=.97f*total,acc=0.f,sum=0.f,weight=0.f;
    for(int i=0;i<EXPOSURE_BINS;++i) {
        float c=float(bins[i]), a=fmaxf(acc,lo), b=fminf(acc+c,hi);
        if(b>a) { sum+=((i+.5f)*(20.f/EXPOSURE_BINS)-16.f)*(b-a); weight+=b-a; }
        acc+=c;
        bins[i]=0u;
    }
    if(bins[EXPOSURE_BINS+1]) state[2]=float(bins[EXPOSURE_BINS])/float(bins[EXPOSURE_BINS+1]);
    bins[EXPOSURE_BINS]=bins[EXPOSURE_BINS+1]=0u;
    if(weight<=0.f) return;
    float average=sum/weight;
    float target=clampf(log2f(.30f)-.70f*average+params.camera[C_EV],-4.f,7.f);
    float now=state[0]>0.f?log2f(state[0]):target;
    if(!(now==now)) now=target;
    now+=(target-now)*(target>now?.035f:.07f);
    state[0]=exp2f(now);
    state[1]=exp2f(average);
}

extern "C" __global__ void __raygen__display() {
    uint3 id=optixGetLaunchIndex();
    if(params.dlssOutput) {
        // Display-size DLSS result; DLSS upscales the vanilla-blend alpha together with the colour.
        int at=id.y*params.outWidth+id.x;
        float4 c=tex2D<float4>(params.dlssOutput,id.x+.5f,params.outHeight-id.y-.5f);   // NGX rows: top down
        // Exposure follows the reconstructed image: the log-average of noisy input samples drops
        // with their noise, so metering the input would change exposure with the noise level.
        meter(id,vec(c.x,c.y,c.z),params.outWidth,params.outHeight);
        params.output[at]=displayColor(vec(c.x,c.y,c.z),sat(c.w));
        writeOutputDepth(at,id.x,id.y,params.outWidth,params.outHeight);
        return;
    }
    int at=id.y*params.width+id.x;
    params.output[at]=displayColor(color3(params.denoised[at]),params.albedo[at].w);
    writeOutputDepth(at,id.x,id.y,params.width,params.height);
}

