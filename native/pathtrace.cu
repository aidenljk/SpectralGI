#define SPECTRALGI_OPTIX
#define SPECTRALGI_REALTIME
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
// non-zero there, up to the BSDF itself): the lamp is in the cell's slots, faces q, and lies above the surface - or on
// either side of a translucent surface (foliage transmits: its target is non-zero for lamps behind it). n.w > 0 marks
// translucency (restirNormal). Testing "above" only for leaves left the previous frame's candidates out of Z whenever a
// lamp behind the leaf was kept, although their weights were in the sum: up to (4 + 80) / 4 = 21x too bright (white
// leaves next to lamps; the OptiX denoiser smeared them into white sheets).
SG bool restirDomain(V q,F4 n,int cell,const ReservoirDI& r,const LampPoint& y) {
    if(!lampInCell(cell,r.light)) return false;
    const V d=y.point-q;
    return dot3(y.normal,d)<0.f && (dot3(vec(n.x,n.y,n.z),d)>0.f || n.w>0.f);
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
    if(params.restirTemporal) params.restirTemporal[at]=ReservoirDI{-1,0.f,0.f,0.f,0.f,0.f,0.f,0.f};
}

// ---------------------------------------------------------------- ReSTIR GI (Ouyang et al. 2021), real time
// The light the primary surface x1 receives from the DIFFUSE LOBE of the surface x2 its BSDF sample reaches straight
// (nothing in between, no medium vertex) is resampled: the walk computes, for its own continuation, x2's outgoing
// diffuse-lobe radiance towards x1 (direct light at x2 plus everything its continuation brings, through that lobe) and
// hands it over instead of adding it (giCandidate); the GI pass combines that candidate with the previous frame's
// reservoir of the same surface and shades the survivor. All other light (x1's direct light, x2's emission and specular
// lobe, paths through glass / water / a medium vertex, ...) stays with the walk, so the techniques partition the paths.
// Reconnection at x2 is exact for that lobe: in area measure the shift keeps x2 (Jacobian 1), and the lobe's value
// depends on the outgoing direction only through coupling(ns.wo) (Ashikhmin-Shirley diffuse, bsdf.cuh), which the
// stored Dt leaves out; x2's light samples and continuation keep their own sampling densities (any wo is integrated
// correctly with them, and their MIS weights were computed with one consistent pair). Domain of a pixel: x2 in front of
// both normals' sides for this x1, no shading-normal fallback at x2 for this direction (makeBsdf), x1's BSDF non-zero,
// x2 visible straight from x1 (nothing at all in between). Spatio-temporal reuse with pairwise MIS (__raygen__restirGi).
SG unsigned octPack(V n) {
    const float s=fabsf(n.x)+fabsf(n.y)+fabsf(n.z);
    float u=n.x/s, v=n.y/s;
    if(n.z<0.f) { const float a=(1.f-fabsf(v))*(u>=0.f?1.f:-1.f), b=(1.f-fabsf(u))*(v>=0.f?1.f:-1.f); u=a; v=b; }
    const unsigned qu=unsigned(fminf(65535.f,fmaxf(0.f,(u*.5f+.5f)*65535.f+.5f)));
    const unsigned qv=unsigned(fminf(65535.f,fmaxf(0.f,(v*.5f+.5f)*65535.f+.5f)));
    return qu|(qv<<16);
}
SG V octUnpack(unsigned w) {
    const float u=float(w&65535u)*(2.f/65535.f)-1.f, v=float(w>>16)*(2.f/65535.f)-1.f;
    V n=vec(u,v,1.f-fabsf(u)-fabsf(v));
    if(n.z<0.f) { const float a=(1.f-fabsf(v))*(u>=0.f?1.f:-1.f), b=(1.f-fabsf(u))*(v>=0.f?1.f:-1.f); n.x=a; n.y=b; }
    return unit(n);
}
SG ReservoirGI giEmpty() { ReservoirGI r{}; return r; }
// x2 on a leaf: the lowest bit of its packed shading normal (1/65535 of the octahedral u coordinate). Exact reconnection
// needs reflection = transmission (translucency .5, the vanilla-leaf default of PbrAtlas): see the walk.
SG bool giLeafExact(const Bsdf& m) { return m.leaf && m.translucency>=.499f; }
SG unsigned giPackNs(V ns,bool leaf) { return (octPack(ns)&~1u)|(leaf?1u:0u); }
SG bool giLeaf(const ReservoirGI& r) { return r.ns&1u; }
SG unsigned short f2h(float f) { unsigned short h; asm("cvt.rn.f16.f32 %0, %1;" : "=h"(h) : "f"(f)); return h; }
SG float h2f(unsigned short h) { float f; asm("cvt.f32.f16 %0, %1;" : "=f"(f) : "h"(h)); return f; }
SG void giSetDt(ReservoirGI& r,V dt,float M) {
    r.dt0=unsigned(f2h(fminf(dt.x,65000.f)))|(unsigned(f2h(fminf(dt.y,65000.f)))<<16);
    r.dt1=unsigned(f2h(fminf(dt.z,65000.f)))|(unsigned(f2h(fminf(M,65000.f)))<<16);
}
SG V giDt(const ReservoirGI& r) { return vec(h2f(r.dt0&65535u),h2f(r.dt0>>16),h2f(r.dt1&65535u)); }
SG float giM(const ReservoirGI& r) { return h2f(r.dt1>>16); }
SG float length3(V v) { return sqrtf(dot3(v,v)); }
SG unsigned pack8(V c,float a) {
    const auto q=[](float x) { return unsigned(fminf(255.f,fmaxf(0.f,x*255.f+.5f))); };
    return q(c.x)|(q(c.y)<<8)|(q(c.z)<<16)|(q(a)<<24);
}
SG V unpack8(unsigned w,float& a) {
    a=float(w>>24)*(1.f/255.f);
    return vec(float(w&255u),float((w>>8)&255u),float((w>>16)&255u))*(1.f/255.f);
}
// Walk scratch in the candidate's x1 fields (the GI pass fills those from the home surface afterwards): target = the
// candidate density (BSDF pdf x survival at x1, then x cos2 / d^2 x no-scatter at x2), x1..z1 = 1 / (throughput at x2 x
// coupling(ns2.wo2)) per channel, n1g / n1s / diffuse1 = x2's own diffuse-lobe light (pixel units, float bits).
SG void giScratchStart(ReservoirGI& r,float pdf) { r.target=pdf; }
SG float giScratchPdf(const ReservoirGI& r) { return r.target; }
SG void giScratchArrive(ReservoirGI& r,float pdf,V invT) {
    r.target=pdf; r.x1=invT.x; r.y1=invT.y; r.z1=invT.z; r.n1g=r.n1s=r.diffuse1=0u;   // (0u = 0.f)
}
SG V giScratchLocal(const ReservoirGI& r) { return vec(__uint_as_float(r.n1g),__uint_as_float(r.n1s),__uint_as_float(r.diffuse1)); }
SG void giScratchAdd(ReservoirGI& r,V c) {
    const V l=giScratchLocal(r)+c;
    r.n1g=__float_as_uint(l.x); r.n1s=__float_as_uint(l.y); r.diffuse1=__float_as_uint(l.z);
}
// The primary surface a reservoir belongs to: point and BSDF (for other pixels' MIS weights).
SG void giHome(ReservoirGI& r,V p,const Bsdf& m) {
    r.x1=p.x; r.y1=p.y; r.z1=p.z; r.n1g=octPack(m.ng); r.n1s=octPack(m.ns);
    // translucency <= .5 (decodeSpec); a leaf (Bsdf::leaf) is marked by + .5
    r.diffuse1=pack8(m.diffuse,m.translucency+(m.leaf?.5f:0.f)); r.f01=pack8(m.f0,sqrtf(fmaxf(m.alpha,0.f)));
}
// The BSDF of a reservoir's x1 as other pixels evaluate it (8-bit parameters, seen from `eye`: the camera of the frame
// that wrote it). The same function gives the stored target, so every MIS weight uses one target function per input.
SG Scatter giHomeScatter(const ReservoirGI& r,V eye) {
    Scatter v; v.medium=false; v.g=0.f;
    float t,a;
    v.bsdf.diffuse=unpack8(r.diffuse1,t);
    v.bsdf.leaf=t>.502f; v.bsdf.translucency=v.bsdf.leaf?t-.5f:t;
    v.bsdf.f0=unpack8(r.f01,a); v.bsdf.alpha=a*a;
    v.bsdf.ng=octUnpack(r.n1g); v.bsdf.ns=octUnpack(r.n1s);
    v.wo=unit(eye-vec(r.x1,r.y1,r.z1));
    if(v.bsdf.leaf && dot3(v.bsdf.ns,v.wo)<0.f) v.bsdf.ns=-v.bsdf.ns;
    v.bsdf.pSpec=specularProbability(v.bsdf.diffuse,v.bsdf.f0,dot3(v.bsdf.ns,v.wo));
    return v;
}
// Unshadowed integrand of a GI sample at the primary vertex v (x1 = p in medium m), RGB, area measure at x2:
// f1d |cos1| x cos2 / d^2 x transmittance x coupling(ns2.wo2) Dt. Zero outside the pixel's domain (see above).
// f1d: x1's DIFFUSE part only (diffuse + translucent lobes). Reusing samples through x1's specular lobe made reflections
// on polished / smooth / glazed blocks a resampled, neighbour- and history-reused estimate: blurred, lagging behind the
// view, changing from frame to frame. The specular share of the same light stays with the walk (path traced, see walk).
SG V giIntegrand(const Scatter& v,V p,unsigned m,const ReservoirGI& r,V& wi,float& dist) {
    const V x2=vec(r.x,r.y,r.z), delta=x2-p;
    const float d2=dot3(delta,delta);
    if(!(d2>1e-8f)) return gray(0.f);
    dist=sqrtf(d2); wi=delta*(1.f/dist);
    float c2=-dot3(octUnpack(r.ng),wi), nv2=-dot3(octUnpack(r.ns),wi);
    if(giLeaf(r)) nv2=fabsf(nv2);          // two-sided leaf with reflection = transmission
    if(c2<=0.f || nv2<=1e-4f) return gray(0.f);
    const BsdfEval e=evalScatter(v,wi);
    if(maximum(e.diffuse)<=0.f) return gray(0.f);
    V sS,sT; float g;
    const V tr=scatteringMedium(m,sS,sT,g)?mediumTransmittance(m,dist):beer(m,dist);
    return e.diffuse*tr*giDt(r)*(c2/d2*coupling(nv2));
}


// First diffuse-like surface along a camera path, for denoiser guides (primary surface
// replacement: through clear glass or water the guides describe what is seen behind it).
SG void guideBehind(unsigned pixel,V normal,V albedo,V f0,float alpha,float travelled);

// Iterative camera path. The only recursive transport is represented explicitly
// in this loop, keeping OptiX trace depth equal to one for every path length.
// maxScatter counts scattering vertices only; interface events do not use up bounces.
// nrc: 0 off; 1 training path (records its first vertices); 2 end at the second vertex into the
// neural radiance cache (a query for the batched inference pass, added to `pixel` afterwards);
// 3 training path whose image contribution still ends into the cache like its neighbours (the
// full path continues only to produce training targets).
// GI_WALK: the build with the ReSTIR GI bookkeeping (__raygen__walkGi); the other build has none of it.
template<bool GI_WALK>
SG V walk(V o,V dir,Hit h,bool traced,Media media,int band,unsigned seed,int maxScatter,
          bool guideAlbedo,bool skyNee,bool demod,int nrc,bool surface,unsigned pixel,
          bool sunDisc=true,bool scatterOnly=false) {
    // The walk's outputs besides its radiance go to their buffers where they arise (guide albedo, reflectance, the
    // surface behind glass): carried to the end of the path they were saved and restored at every segment.
    bool surfaceSeen=false;
    // demod: what the first, camera-visible surface contributes through its diffuse lobe (albedo still included,
    // accumDiffuse), its albedo (reflectance), and whether the photon map lit it (demodMark 2, else 1; 0: no split)
    float demodMark=0.f;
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
    // ReSTIR GI (see giIntegrand): -1 not used; 0 primary vertex eligible, no candidate yet; 1 it continued; 2 at x2 or
    // later, collecting x2's diffuse-lobe light into giLo; 4 closed with a valid candidate (image frozen by the cache);
    // 3 the continuation is not a GI sample (its light stays with the walk)
    // The candidate's density, 1 / (throughput at x2 x coupling) and x2's own light live in the pixel's candidate record
    // (giScratch): values kept alive across optixTrace cost registers in every path, GI on or off (+1 ms walk).
    int giState=-1;
    float segKeep=1.f;           // probability the last free-flight segment had no scattering collision
    V giShare=gray(0.f);         // after x2: the share of later light that went through x2's diffuse lobe
    V giRouted=gray(0.f);        // light after x2 routed to the GI sample, pixel units (also the cache's training target)
    bool giVertex=false;         // the current vertex is x2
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
    // Light added to the pixel: after x2 (ReSTIR GI) the share that went through x2's diffuse lobe goes to the GI sample.
    auto deposit=[&](V c,V d) {
        if(giState==2 && !giVertex) {
            const V gc=c*giShare;
            giRouted=giRouted+gc;
            c=c-gc; d=d-d*giShare;
        }
        radiance=radiance+c; diffuseRadiance=diffuseRadiance+d;
    };
    for(int events=0;events<(strict?4096:96);++events) {
        // the walk's only closest-hit call site; before the first scattering vertex the ray still looks (VIS_LOOK: foliage
        // as drawn, see scene.cuh foliageTested), after it it carries light
        const bool eyeSegment=traced;        // the camera's own ray (the primary pass traced it)
        if(!traced) h=trace(o,dir,FAR_RAY,OPTIX_RAY_FLAG_NONE,scatterCount?RAY_LIGHT:255u,true);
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
            if(surface && !scatterCount && !surfaceSeen && (!transmissive(s.material) || s.coverage>=.5f)) {
                Bsdf gb=makeBsdf(s,-dir);
                surfaceSeen=true;
                guideBehind(pixel,gb.ns,gb.diffuse,s.f0,s.alpha,travelled);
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
        segKeep=1.f;
        if(scatters) {
            // The camera's own ray through open water (a view along the sea from under water) runs on for OPEN_VIEW
            // blocks: with the 16 of every other ray the horizon sky showed through the water as a bright band where the
            // traced region ends. No light-sampling strategy produces this segment, so the two depths never meet in MIS.
            float tmax=hit?h.t:eyeSegment && kind(incident)==3?OPEN_VIEW:openDepth(incident);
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
                segKeep=fmaxf(dot3(pick,S),1e-30f);
                throughput=throughput*T*(1.f/segKeep);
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
                deposit(c,c*share);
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
                deposit(c,c*share);
            }
            p=s.point;
            vertex.medium=false;
            vertex.wo=-dir;
            vertex.bsdf=makeBsdf(s,vertex.wo);
            // ReSTIR GI: the primary vertex's continuation reached x2 straight (no interface, no medium vertex) on a plain
            // opaque surface whose shading normal needs no fallback for this direction: a GI sample (see giIntegrand).
            // A leaf only with translucency .5 (reflection = transmission, giLeafExact): then the light its diffuse lobes
            // send towards x1 is the same on both sides of the leaf, a function of coupling(|ns.wo|) alone. With any other
            // translucency it depends on the side of the leaf a receiver is on (reconnection would not be exact).
            if(giState==1) {
                giState=3;
                const float side=dot3(vertex.wo,s.ng)>=0.f?1.f:-1.f;
                const bool x2ok=s.leaf?giLeafExact(vertex.bsdf) && dot3(vertex.bsdf.ns,vertex.wo)>1e-4f
                                      :dot3(s.ns*side,vertex.wo)>1e-4f;
                if(scatterCount==1 && chain==0 && !bent && !entered && !transmissive(s.material) && x2ok) {
                    ReservoirGI& r=params.giCandidate[pixel];
                    const V span=p-prevPos;
                    const float d2=dot3(span,span);
                    const float pdf=giScratchPdf(r)*fabsf(dot3(s.ng,dir))/fmaxf(d2,1e-12f)*segKeep;
                    if(pdf>0.f && isfinite(pdf)) {
                        const float k=1.f/fmaxf(coupling(dot3(vertex.bsdf.ns,vertex.wo)),1e-6f);
                        r.x=p.x; r.y=p.y; r.z=p.z; r.ng=octPack(vertex.bsdf.ng); r.ns=giPackNs(vertex.bsdf.ns,s.leaf);
                        giScratchArrive(r,pdf,vec(throughput.x>0.f?k/throughput.x:0.f,throughput.y>0.f?k/throughput.y:0.f,
                                                  throughput.z>0.f?k/throughput.z:0.f));
                        giState=2; giVertex=true;
                    }
                }
            }
            if(guideAlbedo && !scatterCount) {
                F4& a=params.albedo[pixel];
                a.x=sat(s.albedo.x+s.f0.x); a.y=sat(s.albedo.y+s.f0.y); a.z=sat(s.albedo.z+s.f0.z);
            }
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
            if(split) { demodMark=1.f; if(params.accumDiffuse) params.reflectance[pixel]=four(m.diffuse,0.f); }
            float nv=dot3(m.ns,vertex.wo);
            V c=gray(0.f);
            mapped=k.sun && !strict?photonCoverage(p):0.f;
            if(mapped>0.f) {
                // Caustic photons arrive along the (refracted) key-light direction they replace.
                c=diffuseBrdf(m,nv,fabsf(dot3(m.ns,k.dir)))*photonFilter(p,m.ng,gray(0.f),false)*(mapped*(1.f-m.translucency));
                if(split) demodMark=2.f;
            }
            // Optional artistic floor (off in reference mode) so sealed caves are not pure black.
            if(!scatterCount && !strict && params.camera[C_AMBIENT]>0.f)   // (< 0 in old eye-model snapshots)
                c=c+diffuseIrradianceBrdf(m,nv)*vec(.80f,.90f,1.10f)*(PI*params.camera[C_AMBIENT]);
            c=throughput*c;
            if(giVertex) giScratchAdd(params.giCandidate[pixel],c);   // caustic photons on x2's diffuse lobe: the GI sample's
            else deposit(c,c*(split?gray(1.f):share));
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
                if(!split && !giVertex) { fullD=full*share; glassyD=glassy*share; }   // (at x2: x2's diffuse part)
                offer({inMedium?origin:offsetPoint(origin,ng,wi),wi,full,glassy,fullD,glassyD,k.bend,FAR_RAY,0.f});
            }
        }
        // ReSTIR DI owns the lamps at the camera-visible surface (reservoir from the camera and spatial passes)
        const bool restirHere=(params.flags&RESTIR) && !strict && demod && !scatterCount && direct && !inMedium && params.restirFinal;
        // ReSTIR GI at the camera-visible surface (it needs a continuation: the GI pass adds its sample in its place)
        if(GI_WALK && giState<0 && split && continues && (params.flags&RESTIR_GI) && !strict && params.giCandidate && !transmissive(s.material)) {
            giState=0;
            params.giThroughput[pixel]=four(throughput,1.f);
            params.giCandidate[pixel].W=0.f;
        }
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
                    V c=throughput*e.value*L*w, d=(split||giVertex)?throughput*e.diffuse*L*w:c*share;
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
                    d=(split||giVertex)?job.base*e.diffuse*through*w:c*share;
                }
                if(giVertex) {                           // x2's light sample: its diffuse part is the GI sample's
                    giScratchAdd(params.giCandidate[pixel],d*T);
                    const V rest=(c-d)*T;
                    radiance=radiance+rest; diffuseRadiance=diffuseRadiance+rest*share;
                } else deposit(c*T,d*T);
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
                    if(giState==2) giState=4;      // the GI sample ends here too (the rest only trains the cache)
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
            if(giVertex) giShare=ratio3(e.diffuse,e.value);   // later light: x2's diffuse-lobe share goes to the GI sample
            sunShare=gray(1.f)-ratio3(e.diffuse,e.value)*mapped;
        }
        giVertex=false;
        float survive=1.f;
        if(scatterCount>=(strict?2:1)) {
            // Roulette on the radiometric throughput, without the eta^2 radiance scaling.
            survive=clampf(maximum(throughput)/eta2,strict?.20f:.10f,strict?.86f:.90f);
            if(random01(seed)>survive) break;
            throughput=throughput/survive;
        }
        if(giState==0) { giScratchStart(params.giCandidate[pixel],prevPdf*survive); giState=1; }
        restirPrev=restirHere;
        prevPos=p; prevDir=wi; prevCell=params.flags&NO_NEE?-1:lightCellOf(p);
        envSampled=nee; keyVisible=true; bent=false; entered=false; chain=0; direct=false; slabPane=0.f;
        dir=wi;
        o=inMedium?p:offsetPoint(p,ng,dir);
    }
    if(demodMark>0.f && params.accumDiffuse) params.accumDiffuse[pixel]=four(finite3(frozen?imageDiffuse:diffuseRadiance),demodMark);
    V giSpecular=gray(0.f);      // the routed light's share through x1's specular lobe: the pixel's (path traced)
    if(giState>=0) {             // the frame's GI candidate (W = 0: none; the candidate still counts in M)
        ReservoirGI& r=params.giCandidate[pixel];
        const bool ok=giState==2 || giState==4;   // (the scratch was written at x2: pdf > 0 and finite)
        const V routed=ok?finite3(giScratchLocal(r)+giRouted):gray(0.f);
        // Dt: x2's diffuse-lobe outgoing radiance towards x1 / coupling(ns2.wo2)
        const V lo=ok?finite3(routed*vec(r.x1,r.y1,r.z1)):gray(0.f);
        r.W=ok?1.f/giScratchPdf(r):0.f;
        giSetDt(r,lo,1.f);
        giSpecular=routed*(gray(1.f)-share);   // share: x1's diffuse share of the continuation (set at x1)
    }
    // Training targets: radiance that arrived after each recorded vertex, divided by the
    // throughput there = a one-sample estimate of the radiance leaving that vertex.
    if(recordSlot>=0) {
        NrcRecord& r=static_cast<NrcRecord*>(params.nrcRecords)[recordSlot];
        // (light after x2 that went to the ReSTIR GI sample is still light leaving x2: it belongs to the target)
        const V all=radiance+giRouted;
        float end[3]={all.x,all.y,all.z};
        for(int c=0;c<3;++c) r.target[c]=r.throughput[c]>1e-6f?(end[c]-r.target[c])/r.throughput[c]:0.f;
        if(!(r.throughput[0]>1e-6f && r.throughput[1]>1e-6f && r.throughput[2]>1e-6f)) r.throughput[0]=r.throughput[1]=r.throughput[2]=0.f;
    }
    // (after the training target, which already counts all routed light)
    radiance=radiance+giSpecular; imageRadiance=imageRadiance+giSpecular;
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
// A traced entity moves on its own: where the point of a hit on its section was one frame ago, from the previous
// positions of its quad's corners (Params.entityPrevious). Any other surface is where it was.
SG V previousPoint(Hit h,V point) {
    if(!params.entityPrevious || h.t<0.f || h.instance!=params.entityInstance) return point;
    const float* corner=params.entityPrevious+12u*(h.primitive>>1);
    const unsigned tri=h.primitive&1u;
    const float v=(h.uv&65535u)*(1.f/65535.f), w=(h.uv>>16)*(1.f/65535.f);
    const V a=read3(corner), b=read3(corner+3u*(1u+tri)), c=read3(corner+3u*(2u+tri));
    return a+(b-a)*v+(c-a)*w;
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
    // A distant surface loses its texture in the fog. Do not let RR demodulate
    // the horizon with a dark green leaf, including the guides behind glass.
    const float fade=params.pixelInfo[at].fog;
    diffuse=mix3(diffuse,gray(.5f),fade);
    specular=specular*(1.f-fade);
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
        if(lampPoint(b.r,p,y) && restirDomain(vec(pg.x,pg.y,pg.z),pn,lightCellOf(vec(pg.x,pg.y,pg.z)),b.r,y)) Z+=Mprev;
    }
    params.restirTemporal[at]=resEnd(b,Z);
    params.restirGeom[at]=four(p,h.t);
    params.restirNormal[at]=four(m.ns,m.translucency);
    unsigned* hw=params.restirHit+4*size_t(at);
    hw[0]=__float_as_uint(h.t); hw[1]=h.primitive; hw[2]=h.instance; hw[3]=h.uv;
}
// The primary surface alone (ReSTIR GI without ReSTIR DI): what the reuse passes and the next frame need.
SG void restirSurface(int at,const Hit& h,const Surface& first,V dir) {
    params.restirGeom[at]=four(first.point,h.t);
    { const Bsdf m=makeBsdf(first,-dir); params.restirNormal[at]=four(m.ns,m.translucency); }
    unsigned* hw=params.restirHit+4*size_t(at);
    hw[0]=__float_as_uint(h.t); hw[1]=h.primitive; hw[2]=h.instance; hw[3]=h.uv;
}
// ReSTIR GI pass (after the walk): the frame's candidate of this pixel (the walk's own continuation) and previous-frame
// reservoirs (the reprojected pixel and random similar neighbours), resampled with pairwise MIS over targets that
// include the visibility of x2 from each x1. The survivor is shaded into accum and kept for the next frame.
// Measured (GiCheck, raw per-frame radiance vs a 6000-frame reference, relative L1): sunlit room lit through a ceiling
// opening 1.12 (no GI reuse) / .82 temporal / .45 + 2 neighbours / .40 + 4; open sunlit floor .159 / .137 / .140 / .141;
// means within 0.2% everywhere. (The 1/Z normalisation instead of MIS was unbiased in theory but, with neighbours whose
// targets differ, produced outliers: +7.6% in one region of the open scene, -0.7..-2% overall in the room.)
extern "C" __global__ void __raygen__restirGi() {
    const uint3 id=optixGetLaunchIndex();
    const int at=int(id.y)*params.width+int(id.x);
    const F4 T1=params.giThroughput[at];
    const F4 g=params.restirGeom[at];
    if(!(T1.w>0.f) || !(g.w>0.f)) { params.giCurrent[at]=giEmpty(); return; }
    const unsigned* hw=params.restirHit+4*size_t(at);
    const Hit h={__uint_as_float(hw[0]),hw[1],hw[2],hw[3]};
    // the camera pass's sample position (never the reference mode here: the frame's DLSS jitter or the centre)
    const float jx=params.dlssOn?params.jitter[0]:.5f, jy=params.dlssOn?params.jitter[1]:.5f;
    const V eye=cameraOrigin(), dir=rayDirection(params.camera,id.x+jx,id.y+jy);
    const Surface s=unpack(h,eye,dir);
    Scatter v; v.bsdf=makeBsdf(s,-dir); v.wo=-dir; v.medium=false; v.g=0.f;
    const V p=s.point;
    const unsigned medium=params.camera[C_UNDERWATER]>.5f?3u:0u;
    unsigned seed=hash32(unsigned(at)*0x2c1b3c6du^hash32(unsigned(params.frame)*0x297a2d39u+0x51633e2du));
    const ReservoirGI cand=params.giCandidate[at];
    // Inputs: the canonical candidate c (this frame's walk, confidence 1) and k previous-frame reservoirs: the reprojected
    // pixel (temporal, giMode & 1) and giNeighbours random pixels within giRadius of it (giMode & 2) whose surfaces are
    // similar. Pairwise MIS (Lin et al. 2022, GRIS): the canonical technique is split into k copies, each paired with one
    // reused input i under the balance heuristic with confidences (c_i = M_i, c_c / k), the pair's share being
    // (c_i + c_c / k) / C; the weights of all inputs sum to one at every sample (unbiased) and only need the targets
    // p_c(X_i) and p_i(X_c): 2k evaluations, each with the visibility of x2 from that x1 (one ray). Every target includes
    // that visibility: only x2 visible from an x1 can be produced there.
    constexpr int GI_REUSE=1+8;
    int idx[GI_REUSE]; float Mi[GI_REUSE], tci[GI_REUSE], tii[GI_REUSE], tic[GI_REUSE];
    int k=0;
    float px,py;
    if(params.giPrev && params.giPrevValid && params.historyValid && previousPixel(p,false,px,py)) {
        const int reuse=((params.giMode&1)?1:0)+((params.giMode&2)?params.giNeighbours:0);
        for(int t=0;t<reuse;++t) {
            float qx=px, qy=py;
            if(t>0 || !(params.giMode&1)) {
                const float r=params.giRadius*sqrtf(random01(seed)), phi=2.f*PI*random01(seed);
                qx+=r*cosf(phi); qy+=r*sinf(phi);
            }
            const int ix=int(floorf(qx)), iy=int(floorf(qy));
            if(ix<0 || iy<0 || ix>=params.prevWidth || iy>=params.prevHeight) continue;
            const int j=iy*params.prevWidth+ix;
            bool dup=false;
            for(int e=0;e<k;++e) dup|=idx[e]==j;
            if(dup || !restirSimilar(p,v.bsdf.ns,h.t,params.restirPrevGeom[j],params.restirPrevNormal[j])) continue;
            const float M=fminf(giM(params.giPrev[j]),params.giCap);
            if(!(M>0.f)) continue;
            idx[k]=j; Mi[k]=M; tci[k]=tii[k]=tic[k]=0.f; ++k;
        }
    }
    // the canonical sample's own target (visible by construction)
    float tcc=0.f;
    {
        V wi; float dist;
        if(cand.W>0.f) tcc=fmaxf(luminance(giIntegrand(v,p,medium,cand,wi,dist)),0.f);
    }
    // 2k targets, one trace call site: steps 0..k-1 p_c(X_i) (from this x1), k..2k-1 p_i(X_c) (from x1_i)
    for(int step=0;step<2*k;++step) {
        const bool own=step<k;
        const int e=own?step:step-k;
        const ReservoirGI r=params.giPrev[idx[e]];
        V o=gray(0.f), d=gray(0.f), x2=gray(0.f); float want=-1.f, t=0.f;
        if(own) {
            if(r.W>0.f) {
                V wi; float dist;
                t=fmaxf(luminance(giIntegrand(v,p,medium,r,wi,dist)),0.f);
                if(t>0.f) { o=offsetPoint(p,v.bsdf.ng,wi); d=wi; x2=vec(r.x,r.y,r.z); }
                tii[e]=r.target;           // the input's own target of its sample, stored with it
            }
        } else if(tcc>0.f) {
            const Scatter home=giHomeScatter(r,read3(params.previous));
            const V q=vec(r.x1,r.y1,r.z1);
            V wi; float dist;
            t=fmaxf(luminance(giIntegrand(home,q,medium,cand,wi,dist)),0.f);
            if(t>0.f) { o=offsetPoint(q,home.bsdf.ng,wi); d=wi; x2=vec(cand.x,cand.y,cand.z); }
        }
        if(t>0.f) {
            // occlusion only (any hit short of x2 ends the ray): nothing in between = visible
            want=length3(x2-o);
            const float limit=want-(.002f*want+.02f);
            if(limit>0.f) {
                const Hit th=trace(o,d,limit,OPTIX_RAY_FLAG_TERMINATE_ON_FIRST_HIT);
                if(th.t>=0.f) t=0.f;
            }
        }
        if(own) tci[e]=t; else tic[e]=t;
    }
    // MIS weights and streaming selection
    float C=1.f;
    for(int e=0;e<k;++e) C+=Mi[e];
    const float cc=k>0?1.f/float(k):1.f;      // the canonical copy's confidence in each pair
    float wsum=0.f;
    int kept=-1;                              // -1 none, k canonical, 0..k-1 reused input
    float keptT=0.f;
    if(tcc>0.f) {
        float m=0.f;
        if(k==0) m=1.f;
        else for(int e=0;e<k;++e) {
            const float share=(Mi[e]+cc)/C, den=Mi[e]*tic[e]+cc*tcc;
            m+=den>0.f?share*cc*tcc/den:0.f;
        }
        const float w=m*tcc*cand.W;
        if(w>0.f && isfinite(w)) { wsum=w; kept=k; keptT=tcc; }
    }
    for(int e=0;e<k;++e) {
        if(!(tci[e]>0.f)) continue;
        const ReservoirGI r=params.giPrev[idx[e]];
        const float share=(Mi[e]+cc)/C, den=Mi[e]*tii[e]+cc*tci[e];
        const float m=den>0.f?share*Mi[e]*tii[e]/den:0.f;
        const float w=m*tci[e]*r.W;
        if(w>0.f && isfinite(w)) {
            wsum+=w;
            if(random01(seed)*wsum<w) { kept=e; keptT=tci[e]; }
        }
    }
    ReservoirGI out=kept==k?cand:kept>=0?params.giPrev[idx[kept]]:giEmpty();
    giSetDt(out,giDt(out),C);
    giHome(out,p,v.bsdf);
    out.target=0.f;
    if(kept>=0) {             // this x1's target of the kept sample as the next frame evaluates it (visible: kept)
        V wi; float dist;
        out.target=fmaxf(luminance(giIntegrand(giHomeScatter(out,eye),p,medium,out,wi,dist)),0.f);
    }
    if(kept>=0) {
        V wi; float dist;
        const V F=giIntegrand(v,p,medium,out,wi,dist);
        out.W=keptT>0.f?wsum/keptT:0.f;
        if(!(out.W>0.f) || !isfinite(out.W)) out.W=0.f;
        const V c=finite3(color3(T1)*F*out.W);
        F4& a=params.accum[at];
        a.x+=c.x; a.y+=c.y; a.z+=c.z;
        if(params.accumDiffuse && params.accumDiffuse[at].w>0.f) {
            // the classic denoiser's demodulated diffuse part: all of it (the GI sample goes through x1's diffuse lobe)
            F4& ad=params.accumDiffuse[at];
            ad.x+=c.x; ad.y+=c.y; ad.z+=c.z;
        }
    } else out.W=0.f;
    params.giCurrent[at]=out;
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
    const float jx=params.dlssOn?params.jitter[0]:.5f, jy=params.dlssOn?params.jitter[1]:.5f;
    const V eye=cameraOrigin(), dir=rayDirection(params.camera,id.x+jx,id.y+jy);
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
                if(restirDomain(qp,qn,lightCellOf(qp),b.r,y)) Z+=Ms[k];
            }
        }
    }
    params.restirFinal[at]=resEnd(b,(params.restirMode&4)?Z:b.r.M);
}
struct Start { V origin,dir,weight; Media media; int band; unsigned flags; };    // flags: START_* (shared.h)
// DLSS reconstructs colour but not the depth the vanilla composite tests. With a fixed
// projection and terrain, keep the front of each pixel's jitter footprint. Do not feed
// this conservative depth back to motion, DLSS guides or light transport.
SG void compositeHit(int at,float z) {
    if(!params.compositeDepth) return;
    if(params.dlssOn) {
        // Retire old minima once a fresh cycle covers the full footprint. Animated
        // cutouts (kelp, fire) can disappear without a terrain rebuild.
        float& cycle=params.compositeDepth[params.width*params.height+at];
        cycle=params.depthCycle<0?z:fminf(z,cycle);
        if(params.depthCycle>0) z=cycle;
        else if(params.staticFrames>0) z=fminf(z,params.compositeDepth[at]);
    }
    params.compositeDepth[at]=z;
}
SG float primaryLimit(V dir,float radius) {
    float limit=radius*1.75f;
    // A fully fogged hit is indistinguishable from the vanilla background. Giving
    // RR a depth and a saturated colour there outlined otherwise invisible trees.
    const TerrainFog& fog=params.fog;
    if(fog.invRange>0.f && fog.alpha>=1.f && !params.hdri) {
        const float scale=fog.sphere?1.f:fmaxf(sqrtf(dir.x*dir.x+dir.z*dir.z),fabsf(dir.y));
        limit=fminf(limit,fmaxf(.001f,(fog.start+1.f/fog.invRange)/scale));
    }
    return limit;
}
extern "C" __global__ void __raygen__camera() {
    uint3 id=optixGetLaunchIndex();
    int at=id.y*params.width+id.x;
    unsigned seed=hash32(at^hash32(unsigned(params.frame)+0x548de12u));
    const bool reference=params.flags&REFERENCE;
    float jx=reference?random01(seed):params.dlssOn?params.jitter[0]:.5f;
    float jy=reference?random01(seed):params.dlssOn?params.jitter[1]:.5f;
    V eye=cameraOrigin(),dir=rayDirection(params.camera,id.x+jx,id.y+jy);
    float radius=params.camera[C_RADIUS]>0.f?params.camera[C_RADIUS]:FAR_RAY;
    Hit h=trace(eye,dir,primaryLimit(dir,radius),OPTIX_RAY_FLAG_NONE,VIS_PRIMARY|VIS_LOOK);   // entities: rasterized by vanilla
    Media medium={params.camera[C_UNDERWATER]>.5f?3u:0u,0u};
    V sigmaS,sigmaT; float g;
    bool cameraScatters=scatteringMedium(medium.current,sigmaS,sigmaT,g);
    if(h.t<0.f && (!cameraScatters || (!reference && !medium.current && !params.hdri))) {
        // Vanilla keeps drawing its own sky (clouds, celestial sprites) unless an HDRI replaces it.
        // Air haze still scatters on the way to surfaces. Replacing only the visible sky
        // with the traced one would leave a blue contour of vanilla fog along the canopy.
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
        params.pixelInfo[at]={skyAlpha,0.f,1.f,1.f,1.f,1.f,0.f,0};
        compositeHit(at,1e4f);
        if(params.albedo) params.albedo[at]=four(gray(1.f),params.hdri?1.f:0.f);
        writeDlssGuides(id,at,jx,jy,dir,true,gray(0.f),gray(0.f),-dir,1.f,1e4f);
        if((params.flags&(RESTIR|RESTIR_GI)) && params.restirGeom) restirInvalid(at);
        return;
    }
    bool hitSomething=h.t>=0.f;
    Surface first;
    if(hitSomething) first=unpack(h,eye,dir);
    if((params.flags&(RESTIR|RESTIR_GI)) && !reference && params.restirGeom) {
        // ReSTIR DI at an opaque primary surface (the walk uses it only if the camera ray reaches it unscattered);
        // ReSTIR GI needs the surface record as well
        if(hitSomething && !transmissive(first.material)) {
            if(params.flags&RESTIR) restirCamera(at,h,first,dir,hash32(seed^0x6a09e667u));
            else restirSurface(at,h,first,dir);
        } else restirInvalid(at);
    }
    // Leaf albedo in transport is R+T. A one-sided guide (R) overmeters a backlit
    // crown, while R+T lifts dense foliage too far. Split the difference in EV.
    V guideAlbedo=hitSomething?first.albedo:gray(1.f);
    if(hitSomething && first.leaf && !reference) guideAlbedo=guideAlbedo*sqrtf(1.f-first.translucency);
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
    if(!glassy) starts[count++]={eye,dir,gray(1.f),medium,-1,START_SKYNEE|START_TRACED|START_DEMOD};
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
            Hit exit=trace(inside,green.refracted,8.f,OPTIX_RAY_FLAG_NONE,VIS_PRIMARY|VIS_LOOK);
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
                    starts[count++]={offsetPoint(first.point,first.ng,l),l,spec*key.E*through*(1.f/keep),medium,1,START_LIGHT};
            }
        }
        starts[count++]={offsetPoint(first.point,first.ng,green.reflected),green.reflected,fresnel*through,
                         {b.from,medium.outer},reference?-1:1,
                         (mirror?START_GUIDE:0u)|START_SKYNEE|(glitter?START_NOSUN:0u)|START_REFLECT};
        // A prism refracts each band differently: all three bands are traced (each on its own channel),
        // so the colour is exact every frame. A single random band with weight 3 put pure-colour noise
        // into the 1-sample reconstruction input (neon speckles on glass edges).
        guideTint=slab?slabT*(1.f/fmaxf(green.eta*green.eta,1e-6f))*through:through*(1.f-bands[1].fresnel);
        if(slab) starts[count++]={slabOrigin,slabDir,slabT*through,slabMedia,reference?-1:1,(mirror?0u:START_GUIDE)|START_SKYNEE};
        else for(int k=split?0:1;k<=(split?2:1);++k) if(bands[k].fresnel<1.f)
            starts[count++]={offsetPoint(first.point,first.ng,bands[k].refracted),bands[k].refracted,
                             (split?vec(k==0?1.f:0.f,k==1?1.f:0.f,k==2?1.f:0.f):gray(1.f))*through*((1.f-bands[k].fresnel)*bands[k].eta*bands[k].eta),
                             b.next,split?k:(reference?-1:1),(!mirror && (!split || k==1)?START_GUIDE:0u)|START_SKYNEE};
        // The in-scattering companion is smooth: real time traces it for one pixel in four (weight 4).
        if(cameraScatters && (reference || random01(seed)<.25f))
            starts[count++]={eye,dir,gray(reference?1.f:4.f),medium,-1,START_SKYNEE|START_TRACED|START_SCATTERONLY};
    }
    // Neural radiance cache: ~1/24 of the pixels trace full training paths each frame (a different
    // subset every frame); the rest stop at their second vertex once the cache is warm.
    int nrc=0;
    const bool nrcWarm=params.nrcReady && params.nrcValid && *params.nrcValid>=200000u;
    if((params.flags&NRC) && !reference && params.nrcParams && maxScatter>=3)
        nrc=hash32(unsigned(at)*9781u^unsigned(params.frame)*6271u)%24u==0u?1:nrcWarm?2:0;
    // Distance tier: a primary hit beyond tierDistance (16-block stochastic transition, no ring) gets the far tier's
    // bounce cap (walkPass). Its sun / sky / lamp light at the first vertices stays exact; deeper bounces are cut.
    const bool farTier=!reference && params.tierDistance>0.f && hitSomething &&
                       h.t>params.tierDistance+16.f*(random01(seed)-.5f);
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
        const int mode=(s.flags&START_DEMOD)?(nrc==1?(nrcWarm?3:1):nrc):(nrc==1?1:0);
        q.bits=unsigned(s.band+1)|(s.flags|(farTier?START_FAR:0u))<<2|unsigned(mode)<<12;
        params.starts[base+j]=q;
    }
    float coverage=1.f, distance=0.f, guideClass=1.f, gloss=1.f;
    V normal=-dir, point=dir;
    if(hitSomething) {
        V travel=dir*h.t;
        float edge=fmaxf(fabsf(travel.x),fmaxf(fabsf(travel.z),fabsf(travel.y)));
        float fade=sat((radius-edge)/(params.coverageBand>0.f?params.coverageBand:fmaxf(4.f,radius*.42f)));
        // (camera under water: no fade to vanilla's picture, which is its fog colour at that distance - see the depth below)
        coverage=params.camera[C_UNDERWATER]>.5f?1.f:fade*fade*(3.f-2.f*fade);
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
    params.pixelInfo[at]={coverage,h.t+slabDepth,virtualScale,guideTint.x,guideTint.y,guideTint.z,0.f,0};
    if(!params.dlssOn) params.guide[at]=four(normal*guideClass,distance);
    // (a traced entity's pixel follows the entity, not the terrain behind it)
    const V was=hitSomething?previousPoint(h,point):point;
    writeMotion(id,at,was,!hitSomething,gloss,normal);
    // The composite is depth-tested against vanilla's depth buffer with the FIRST surface (glass and
    // water surfaces included), so geometry the tracer has not received yet is not painted over.
    // A camera under water sees nothing beyond the traced region through the water: a ray that leaves the region covers
    // vanilla's terrain behind it (drawn in vanilla's fog colour: a bright band along the horizon of every under-water view)
    // from where it leaves - its depth is that distance, not the sky's. Vanilla's entities in front of it stay visible.
    float missDepth=1e4f;
    if(!hitSomething && params.camera[C_UNDERWATER]>.5f)
        missDepth=radius/fmaxf(fabsf(dir.x),fmaxf(fabsf(dir.y),fabsf(dir.z)))*dot3(dir,read3(params.camera+3));
    compositeHit(at,hitSomething?h.t*dot3(dir,read3(params.camera+3)):missDepth);
    if(hitSomething && params.fog.invRange>0.f) {
        // Use the primary hit, not a virtual point behind glass or the dilated depth for GL.
        const TerrainFog& f=params.fog;
        const float d=f.sphere?h.t:h.t*fmaxf(sqrtf(dir.x*dir.x+dir.z*dir.z),fabsf(dir.y));
        const float fade=f.alpha*smooth01((d-f.start)*f.invRange);
        const float range=fmaxf(h.t-8.f,0.f)/88.f;
        const float air=f.aerial*range*range/(1.f+range*range);
        // Only RR needs the inverse film curve. Split its tail into coverage over the fogged
        // horizon to bound the inverse near white. OptiX applies the full fade after denoising.
        const float total=fade+(1.f-fade)*air;
        const float blend=params.dlssOn && !params.hdri && f.alpha>=1.f ? fminf(total,.85f) : total;
        params.pixelInfo[at].fog=blend;
        if(total>blend) params.pixelInfo[at].coverage*=(1.f-total)/(1.f-blend);
    }
    if(params.flags&DENOISE) {
        // Reflections, water, glass and emissive sprites can move even with a stationary camera.
        if(hitSomething && (transmissive(first.material) || kind(first.material)==5 ||
                            (kind(first.material)==4 && !first.leaf) || first.alpha<.2f))
            params.pixelInfo[at].displayKind=DISPLAY_DYNAMIC;
        else if(hitSomething && first.leaf && first.alpha>=.7f && first.translucency>.49f)
            params.pixelInfo[at].displayKind=DISPLAY_LEAF;
    }
    if(params.dlssOn) {
        // Guides come from the first surface itself (deterministic per pixel, even when the camera
        // ray scattered in water first). Through clear glass or water they describe the surface seen
        // behind it, placed at its virtual position along the camera ray.
        // Mostly opaque texels of glass (frames of stained glass) are shaded as opaque surfaces.
        bool glass=hitSomething && dielectric(first.material) && first.coverage<.5f;
        V gNormal=normal, diffuse=gray(0.f), f0=gray(0.f);
        float rough=1.f, distance=hitSomething?h.t:0.f;
        // Water is included: describing its surface as a rough mirror (roughness 0.5, no albedo) told
        // the reconstruction that everything seen through it is blurry lighting, and it blurred it.
        if(glass) {
            // Until the walk pass finds the surface behind it: a smooth dielectric mirror.
            f0=gray(kind(first.material)==3?.02f:.04f); rough=kind(first.material)==3?.05f:.02f;
        } else if(hitSomething) {
            // Ray Reconstruction wants the normal the BRDF was shaded with (normal maps included).
            Bsdf m=makeBsdf(first,-dir);
            diffuse=m.leaf?guideAlbedo:m.diffuse; f0=first.f0; rough=sqrtf(first.alpha); gNormal=m.ns;
        }
        float nv=fabsf(dot3(dir,gNormal));
        float depth=hitSomething?distance*dot3(dir,read3(params.camera+3)):1e4f;
        writeDlssGuides(id,at,jx,jy,was,!hitSomething,diffuse,hitSomething?specularAlbedo(f0,rough,nv):gray(0.f),
                        gNormal,rough,depth);
    }
}

// Primary surface replacement: the guides describe the surface seen through the glass or
// water, at its virtual position along the camera ray, with the interface's tint.
SG void guideBehind(unsigned pixel,V normal,V albedo,V f0,float alpha,float travelled) {
    const PixelInfo info=params.pixelInfo[pixel];
    const uint3 id=make_uint3(pixel%unsigned(params.width),pixel/unsigned(params.width),0u);
    const float jx=params.jitter[0], jy=params.jitter[1];
    const V eye=cameraOrigin(), view=rayDirection(params.camera,id.x+jx,id.y+jy);
    const V n=dot3(normal,view)<0.f?normal:-normal;
    const float distance=info.guideBase+travelled*info.virtualScale, rough=sqrtf(alpha);
    const V tint=vec(info.tintR,info.tintG,info.tintB);
    writeDlssGuides(id,int(pixel),jx,jy,eye+view*distance,false,albedo*tint,
                    specularAlbedo(f0,rough,fabsf(dot3(view,n)))*tint,n,rough,distance*dot3(view,read3(params.camera+3)));
}

// Walk pass: one thread per queued start. Light-only starts (water glitter) trace their shadow ray here,
// so the whole frame has two trace call sites per loop (walk, shadowRay) and no primary-pass state.
template<bool GI_WALK>
SG void walkPass() {
    const unsigned index=optixGetLaunchIndex().x;
    const unsigned count=min(*params.startCount,params.startCapacity);
    if(index>=count) return;
    const PathStart q=params.starts[index];
    const unsigned flags=(q.bits>>2)&1023u;
    const int band=int(q.bits&3u)-1, mode=int(q.bits>>12);
    unsigned seed=hash32(index^hash32(q.pixel*0x9e3779b9u^unsigned(params.frame)*0x85ebca6bu));
    const V origin=vec(q.origin[0],q.origin[1],q.origin[2]), dir=vec(q.dir[0],q.dir[1],q.dir[2]);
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
        // Far tier: capped, except the neural cache's training paths (modes 1 / 3): their targets must keep every bounce,
        // or the cache would learn the far region too dark and pass that on to every query there.
        if(!reference && (flags&START_FAR) && mode!=1 && mode!=3) maxScatter=min(maxScatter,params.tierBounces);
        const bool guide=flags&START_GUIDE, skyNee=flags&START_SKYNEE;
        result=walk<GI_WALK>(origin,dir,h,flags&START_TRACED,media,band,seed,maxScatter,
                    guide && params.albedo,skyNee,flags&START_DEMOD,mode,
                    guide && skyNee && params.dlssOn,q.pixel,!(flags&START_NOSUN),flags&START_SCATTERONLY);
    }
    // (read again: kept from before the walk, the pixel and the weight would be part of every segment's saved state)
    const PathStart& done=params.starts[index];
    const V c=finite3(vec(done.weight[0],done.weight[1],done.weight[2])*result);
    if(maximum(c)>0.f) {
        F4* a=params.accum+done.pixel;
        atomicAdd(&a->x,c.x); atomicAdd(&a->y,c.y); atomicAdd(&a->z,c.z);
    }
}
extern "C" __global__ void __raygen__walk() { walkPass<false>(); }
extern "C" __global__ void __raygen__walkGi() { walkPass<true>(); }
// Vanilla fades in display space. Inverting its sky colour BEFORE the blend
// turns a near-white blue channel into several stops of spurious blue light.
// Invert the mixed colour instead, retaining over-range energy for bloom.
SG float foggedLight(float x,float fog,float t) {
    const float c=sat(filmEncode(x)*(1.f-t)+fog*t);
    const float y=c<=.04045f?c/12.92f:powf((c+.055f)/1.055f,2.4f);
    const float a=2.43f*y-2.51f, b=.59f*y-.03f;
    return (-b-sqrtf(b*b-.56f*a*y))/(2.f*a)+(1.f-t)*fmaxf(0.f,x-7.24166f);
}
// Display-only approximation to diffusion in a cluster of thin leaves. Share
// a little light over roughly one leaf, not across gaps, sky or distant trees.
// The walk, shadows, material guides and cutout coverage stay independent.
SG V canopyLight(int x,int y,float depth,V lit,float exposure) {
    const float footprint=depth*(2.f*params.camera[12]/params.height);
    const int step=int(clampf(.075f/fmaxf(footprint,.001f)+.5f,1.f,5.f));
    V sum=gray(0.f);
    float weights=0.f;
    for(int k=0;k<4;++k) {
        const int sx=x+(k==0?-step:k==1?step:0), sy=y+(k==2?-step:k==3?step:0);
        if(unsigned(sx)>=unsigned(params.width) || unsigned(sy)>=unsigned(params.height)) continue;
        const int j=sy*params.width+sx;
        const PixelInfo& other=params.pixelInfo[j];
        if(other.displayKind!=DISPLAY_LEAF) continue;
        const float w=sat(1.f-fabsf(other.guideBase-depth)*.6f);
        const V c=finite3(color3(params.accum[j]));
        const float safe=w/(1.f+exposure*luminance(c));
        sum=sum+c*safe;
        weights+=safe;
    }
    return lit+(sum-lit*weights)*(.28f/fmaxf(2.f,weights));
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
        const float exposure=currentExposure(), limit=64.f/exposure, k=params.dlssPreExposure>0.f?params.dlssPreExposure:1.f;
        V lit=vec(fminf(result.x,limit),fminf(result.y,limit),fminf(result.z,limit));
        if(info.displayKind==DISPLAY_LEAF) lit=canopyLight(int(id.x),int(id.y),info.guideBase,lit,exposure);
        V c=lit*k;
        if(info.fog>0.f) {
            const V f=read3(params.fog.rgb), d=lit*exposure;
            c=vec(foggedLight(d.x,f.x,info.fog),foggedLight(d.y,f.y,info.fog),
                  foggedLight(d.z,f.z,info.fog))*(k/exposure);
        }
        surf2Dwrite(make_float4(c.x,c.y,c.z,info.coverage),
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
// Filmic shoulder with a neutral white point and sRGB; premultiplied alpha (the composite blends ONE,
// ONE_MINUS_SRC_ALPHA). Fallback of post.cu's display (no light look here).
SG unsigned displayColor(V c,float alpha) {
    const V d=c*exposureValue();
    const float a=sat(alpha);
    return __float2uint_rn(a*255.f)<<24 | __float2uint_rn(filmEncode(d.z)*a*255.f)<<16 |
           __float2uint_rn(filmEncode(d.y)*a*255.f)<<8 | __float2uint_rn(filmEncode(d.x)*a*255.f);
}
// Center-weighted log-luminance histogram over a sparse 1/16 pixel subset of a width x height image.
SG void meter(uint3 id,V c,int width,int height) {
    if(!params.histogram || (id.x&3u) || (id.y&3u)) return;
    const float Y=luminance(c);
    float cx=(id.x+.5f)/width-.5f, cy=(id.y+.5f)/height-.5f;
    atomicAdd(params.histogram+exposureBin(log2f(fmaxf(Y,1e-12f))),cx*cx+cy*cy<.09f?3u:1u);
}
// The classic denoiser copies the centre ray's binary sky mask. At an upscaled
// silhouette measure coverage instead: eight fixed visibility rays, no shading
// or history. Keep the centre sample and its depth for motion and metering.
SG void silhouetteCoverage(uint3 id,int at) {
    if(params.hdri || params.camera[C_UNDERWATER]>.5f) return;
    const bool sky=params.compositeDepth[at]>=1e3f;
    bool edge=false;
    for(int y=-1;y<=1;++y) for(int x=-1;x<=1;++x) {
        const int i=int(id.x)+x, j=int(id.y)+y;
        if(unsigned(i)<unsigned(params.width) && unsigned(j)<unsigned(params.height))
            edge|=(params.compositeDepth[j*params.width+i]>=1e3f)!=sky;
    }
    if(!edge) return;
    const float radius=params.camera[C_RADIUS]>0.f?params.camera[C_RADIUS]:FAR_RAY;
    int hits=sky?0:1;
    #pragma unroll 1
    for(int i=0;i<8;++i) {
        // A rotated grid with a different x and y in each stratum.
        const float x=(i+.5f)*.125f, y=(((3*i+1)&7)+.5f)*.125f;
        const V dir=rayDirection(params.camera,id.x+x,id.y+y);
        hits+=trace(cameraOrigin(),dir,primaryLimit(dir,radius),OPTIX_RAY_FLAG_TERMINATE_ON_FIRST_HIT,
                    VIS_PRIMARY|VIS_LOOK).t>=0.f;
    }
    params.pixelInfo[at].coverage=(sky?1.f:params.albedo[at].w)*(hits*(1.f/9.f));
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
    // Denoised frames are metered once, in display. Adding reflected light here too
    // gave sky pixels a vote and mixed two incompatible histograms on the OptiX path.
    if(!(params.flags&DENOISE)) meter(id,combined,params.width,params.height);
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
    else silhouetteCoverage(id,at);
}
// Runs once after the frame: robust mean of the 45..97th percentile in log2 space,
// partial adaptation (dark scenes end ~1 stop darker than daylight), asymmetric speed.
// (Fallback for post.cu's exposure kernel.)
extern "C" __global__ void __raygen__exposure() {
    unsigned* bins=params.histogram;
    float* state=params.exposure;
    if(!bins || !state) return;
    if(bins[EXPOSURE_BINS+1]) state[2]=float(bins[EXPOSURE_BINS])/float(bins[EXPOSURE_BINS+1]);
    bins[EXPOSURE_BINS]=bins[EXPOSURE_BINS+1]=bins[EXPOSURE_BINS+2]=bins[EXPOSURE_BINS+3]=0u;
    float average,bright;
    const bool ok=exposureMean(bins,average,bright);
    for(int i=0;i<EXPOSURE_BINS;++i) bins[i]=0u;
    if(!ok) return;
    float target=clampf(log2f(.30f)-.70f*average+params.camera[C_EV],-4.f,7.f);
    float now=state[0]>0.f?log2f(state[0]):target;
    if(!(now==now) || now>9.f) now=target;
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
        const float k=params.dlssPreExposure>0.f?1.f/params.dlssPreExposure:1.f;          // pre-exposed output
        c.x*=k; c.y*=k; c.z*=k;
        // Exposure follows the reconstructed image: the log-average of noisy input samples drops
        // with their noise, so metering the input would change exposure with the noise level.
        meter(id,vec(c.x,c.y,c.z),params.outWidth,params.outHeight);
        params.output[at]=displayColor(vec(c.x,c.y,c.z),sat(c.w));
        writeOutputDepth(at,id.x,id.y,params.outWidth,params.outHeight);
        return;
    }
    int at=id.y*params.width+id.x;
    meter(id,color3(params.denoised[at]),params.width,params.height);
    params.output[at]=displayColor(color3(params.denoised[at]),params.albedo[at].w);
    writeOutputDepth(at,id.x,id.y,params.width,params.height);
}
