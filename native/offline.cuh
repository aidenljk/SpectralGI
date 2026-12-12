#pragma once
// Offline integrators shared by the GPU (OptiX raygen in pathtrace.cu) and the CPU workers (offline.cpp,
// Embree). Tracing goes through a Tracer: `Hit closest(V o,V d,float tmax,bool look,bool sort) const` (alpha cutouts already
// resolved like the real-time any-hit program).
//
// Spectral path tracing with multiple importance sampling, unbiased with respect to the scene model when
// OfflineParams.strict is set:
//  - 4 hero wavelengths per path (visible-importance pdf); RGB textures, emitters and the sky are upsampled
//    (sigmoid spectra, illuminant E white); dispersion of glass (BK7) and optionally water terminates the
//    secondary wavelengths at a refraction;
//  - lights: sun/moon cone, sky (tabulated pdf, exact radiance), every emitter face (local grid mixed with a
//    global power CDF, so every face has p > 0), combined with BSDF sampling by the power heuristic with
//    sample counts; light reached through a dielectric is owned by BSDF paths (weight 1), shadow rays stop
//    at dielectrics and pass thin films;
//  - participating media: water (measured pure-water absorption, biome tint, scattering), glass/ice
//    absorption, air haze (spectral), height fog (grey, delta tracking / ratio tracking);
//  - termination by Russian roulette only (maxDepth 0); with maxDepth > 0 the estimate is of the truncated
//    path space and a terminal BSDF segment still collects emission at the last vertex;
//  - branched path tracing: at every vertex up to splitDepth the BSDF is sampled bsdfSplits times; the
//    expected branch count q (splits x roulette survival) is realised by stochastic rounding, each branch
//    weighted 1/q (unbiased), and limited by a per-sample branch budget and the explicit stack size.
#include "scene.cuh"
#include "spectrum.cuh"

#define OFF (*params.offline)
#include "guide.cuh"

SG float spectralIndex(unsigned m,float lambda) {
    const unsigned k=kind(m);
    if(k==3) return OFF.waterDispersion?waterIndex(lambda):indexOf(m,1);
    if(!OFF.dispersion) return indexOf(m,1);
    if(k==1 || k==2) return glassIndex(lambda);
    if(k==6) return iceIndex(lambda);
    return 1.f;
}
SG bool dispersive(unsigned from,unsigned to) {
    const unsigned a=kind(from), b=kind(to);
    const bool water=OFF.waterDispersion && (a==3 || b==3);
    const bool solid=OFF.dispersion && (a==1 || a==2 || a==6 || b==1 || b==2 || b==6);
    return water || solid;
}
// Water's wave normal, chosen reciprocally. A direction is "admissible" when it meets the wave normal of the side it
// comes from head-on (dot < -1e-3); the interface is solved on the wave normal for admissible directions and on the
// face otherwise, and an event (reflection or refraction) is only taken when its REVERSE - the outgoing direction
// turned around - is admissible exactly when the incoming one was. The reverse then picks the same normal and retraces
// the same pair with the same Fresnel factor, so camera paths, light paths and photons sample one and the same
// interface: a BSDF and its adjoint share their support (Veach 1997, ch. 5). (The old rule fell back to the face when
// a direction hit the back of a wave, which the reverse direction did not do: low sun entering the water had 31%
// transmission one way and total reflection the other.) Events that fail the test are absorbed - grazing light on the
// back of a wave, a mirror direction below the face: the masking a real wave does there.
// (The wave normal of the other side of a face is exactly the negated one - waterNormal depends on the face only through
// its sign - so the reverse test needs no second evaluation: -out comes from dir's side when out leaves on that side,
// where it meets ns, and from the other side otherwise, where it meets -ns.)
SG bool reverseAdmissible(V out,V face,V ns) {
    return (dot3(out,face)>0.f?-dot3(out,ns):dot3(out,ns))<-1e-3f;
}
SG float interfaceIndex(unsigned m,float lambda) { return m?spectralIndex(m,lambda):1.f; }
// The solved interface of one hit: the normal it was solved with (the wave normal, or the face), whether that was the
// wave normal, and whether reflection / refraction may be taken (reciprocal choice above; no refraction at total
// internal reflection); ns (the wave normal of dir's side, the face for other materials) for further wavelengths
// (interfaceOnNormal). The face and the normal used follow from dir and ng (sideFace / sideNormal): the record stays as
// small as the single normal it replaces (hit records live across traces).
struct InterfaceSide { V ns; bool wave, water, rOk, tOk; };
SG V sideFace(V dir,V ng) { return dot3(dir,ng)<0.f?ng:-ng; }
SG V sideNormal(const InterfaceSide& s,V dir,V ng) { return s.wave?s.ns:sideFace(dir,ng); }
SG Interface interfaceSpectralN(V dir,V ng,V point,unsigned material,Boundary b,float lambda,float time,InterfaceSide& side) {
    const V face=sideFace(dir,ng);
    const float ni=interfaceIndex(b.from,lambda), nt=interfaceIndex(b.to,lambda);
    side.water=kind(material)==3;
    if(!side.water) {
        const Interface f=solveInterface(dir,face,ni,nt);
        side.ns=face; side.wave=false; side.rOk=true; side.tOk=f.fresnel<1.f;
        return f;
    }
    const V ns=waterNormalAt(face,point,time);
    side.ns=ns; side.wave=dot3(dir,ns)<-1e-3f;
    const Interface f=solveInterface(dir,side.wave?ns:face,ni,nt);
    side.rOk=reverseAdmissible(f.reflected,face,ns)==side.wave;
    side.tOk=f.fresnel<1.f && reverseAdmissible(f.refracted,face,ns)==side.wave;
    return f;
}
// Another wavelength on the same normal (dispersion: the normal choice depends on the direction only); tOk as above.
SG Interface interfaceOnNormal(V dir,V ng,Boundary b,float lambda,const InterfaceSide& side,bool& tOk) {
    const V face=sideFace(dir,ng);
    const Interface f=solveInterface(dir,side.wave?side.ns:face,interfaceIndex(b.from,lambda),interfaceIndex(b.to,lambda));
    tOk=f.fresnel<1.f && (!side.water || reverseAdmissible(f.refracted,face,side.ns)==side.wave);
    return f;
}
// Wavelength splitting (dispersive refraction): band 0 = the packet's four wavelengths travel together, band 1..NW =
// wavelength band-1 alone. A path of four wavelengths that refracts dispersively becomes four single-wavelength
// branches, each refracted with its own index and carrying only its own channel (the other channels zero), weighted
// (1-F_i)/(1-F_hero) against the hero's sampling of the event. Every branch is a path of its own wavelength sampled
// with that wavelength's density, so its channel keeps the ordinary 1/NW share of the packet estimate - unlike the
// collapse to the hero (x NW, the other three dropped: every caustic of a dispersive interface turned into one
// saturated wavelength per path; under water that was all sunlight, relMSE 8.5x that without dispersion).
// (Selects, not array indexing with a run-time lane: a dynamically indexed per-thread array lives in local memory,
// which cost the path tracer 24% when the interface wavelength was read as w.l[lane].)
SG float laneWavelength(const Wavelengths& w,int band) { return band<=1?w.l[0]:band==2?w.l[1]:band==3?w.l[2]:w.l[3]; }
SG SP bandOnly(const SP& s,int lane) {
    SP r;
#pragma unroll
    for(int i=0;i<NW;++i) r.v[i]=i==lane?s.v[i]:0.f;
    return r;
}

// ---- spectral media
// Absorption coefficient spectrum of an RGB extinction (per block). Weak absorbers (clear glass, ice, pool water:
// transmission per block close to 1) upsample the coefficient itself: its RGB is mid-cube after normalisation,
// where the sigmoid table is accurate. Upsampling the near-white transmission and taking -log there amplified the
// table's interpolation error near white several-fold in the small coefficient. Strong absorbers (stained glass)
// keep the transmission upsampling, which bounds the per-block transmission to [0,1] for any colour.
SG SP spectralTransmissionPerBlock(V extinctionRgb,const Wavelengths& w) {
    if(maximum(extinctionRgb)<=.5f) return unboundedSpectrum(OFF.rgbTable,extinctionRgb,w);
    const V T=vec(expf(-extinctionRgb.x),expf(-extinctionRgb.y),expf(-extinctionRgb.z));
    const SP t=albedoSpectrum(OFF.rgbTable,T,w);
    SP s; for(int i=0;i<NW;++i) s.v[i]=-logf(fmaxf(t.v[i],1e-7f));
    return s;
}
struct MediumSpec { SP sigmaA, sigmaS; float g; };
SG MediumSpec mediumSpectral(unsigned m,const Wavelengths& w) {
    MediumSpec r; r.sigmaA=sp(0.f); r.sigmaS=sp(0.f); r.g=0.f;
    const unsigned k=kind(m);
    if(k==3) {
        const SP biome=spectralTransmissionPerBlock(waterAbsorption(m),w);
        for(int i=0;i<NW;++i) {
            const float l=w.l[i];
            r.sigmaA.v[i]=fmaxf(pureWaterAbsorption(l),biome.v[i]);
            r.sigmaS.v[i]=OFF.volumes?OFF.waterTurbidity*(550.f/l)+.0017f*powf(500.f/l,4.32f):0.f;
        }
        r.g=.8f;
    } else if(k==1 || k==2 || k==6) {
        r.sigmaA=spectralTransmissionPerBlock(extinction(m),w);
    } else if(!k && OFF.volumes) {
        for(int i=0;i<NW;++i) r.sigmaS.v[i]=params.camera[C_HAZE]*powf(465.f/w.l[i],1.5f);
        r.g=.7f;
    }
    return r;
}
// ---- The atmosphere as a region of space (the same for camera paths, light paths and shadow rays):
//  - air haze: a sphere of HAZE_RANGE blocks around the camera (camera rays see it over that distance, as before);
//  - height fog: below its top (base density down to 1e-4) inside a sphere of FOG_RANGE blocks around the camera;
//  - water / glass escaping the traced geometry: openDepth() blocks along the ray (as before; only camera-side
//    strategies reach those vertices, see the escape weights).
// Light paths of the sun and sky start on a disc that covers the scene AND these spheres (bidir::makeLights), so
// every medium vertex a camera path can produce is also reachable from the lights.
constexpr float HAZE_RANGE=96.f, FOG_RANGE=512.f;
SG bool sphereSpan(V o,V d,V c,float r,float& t0,float& t1) {
    const V oc=o-c; const float b=dot3(oc,d), q=dot3(oc,oc)-r*r, disc=b*b-q;
    if(disc<=0.f) return false;
    const float h=sqrtf(disc); t0=-b-h; t1=-b+h;
    return t1>0.f;
}
SG bool hazeActive() { return OFF.volumes && params.camera[C_HAZE]>0.f && !(params.flags&SUN_ONLY); }
SG bool fogActive() { return OFF.volumes && OFF.fogDensity>0.f; }
SG float atmosphereRadius() { return fogActive()?FOG_RANGE:hazeActive()?HAZE_RANGE:0.f; }
// Water or glass a ray is in when it leaves the traced geometry (an ocean beyond the loaded sections) continues to
// the boundary of the snapshot's bounding sphere: a region of space as well (the same for every strategy), not a
// fixed depth along each ray.
SG float openWaterEnd(V o,V d) {
    float t0,t1;
    const V c=vec(OFF.sceneCenter[0],OFF.sceneCenter[1],OFF.sceneCenter[2]);
    return sphereSpan(o,d,c,OFF.sceneRadius,t0,t1)?fmaxf(t1,0.f):0.f;
}
// Interval [a,b] of the ray o + t d, t in [0,tEnd], in which the homogeneous medium m has its coefficients
// (escaped: the ray left the geometry, tEnd = infinity).
SG void mediumSpan(unsigned m,V o,V d,float tEnd,bool escaped,float& a,float& b) {
    if(m) { a=0.f; b=escaped?openWaterEnd(o,d):tEnd; return; }
    float t0,t1;
    if(!sphereSpan(o,d,cameraOrigin(),HAZE_RANGE,t0,t1)) { a=b=0.f; return; }
    a=fmaxf(t0,0.f); b=fmaxf(a,fminf(t1,tEnd));
}
SG float fogAt(V p) {
    if(!fogActive()) return 0.f;
    return OFF.fogDensity*expf(-fmaxf(0.f,p.y-OFF.fogHeight)/fmaxf(OFF.fogFalloff,.01f));
}
// Interval of the ray inside the fog region (in air): below the fog top and inside the fog sphere.
SG bool fogSpan(V p,V d,float tEnd,float& a,float& b) {
    if(!fogActive()) return false;
    float t0,t1;
    if(!sphereSpan(p,d,cameraOrigin(),FOG_RANGE,t0,t1)) return false;
    a=fmaxf(t0,0.f); b=fminf(t1,tEnd);
    const float top=OFF.fogHeight+9.2f*fmaxf(OFF.fogFalloff,.01f);
    if(fabsf(d.y)>1e-6f) {
        const float tt=(top-p.y)/d.y;
        if(d.y>0.f) b=fminf(b,tt); else a=fmaxf(a,tt);
    } else if(p.y>=top) return false;
    return b>a;
}
// Random numbers for the shared media code: a plain seed (path tracer) or the bidirectional samplers (Rng, primary
// sample space), all with next().
struct SeedRng { unsigned& s; float next() { return random01(s); } };
// Delta tracking of the fog collision in its span (majorant = fogDensity, an upper bound): no iteration cap, the
// expected number of steps is the optical depth of the majorant over the bounded span.
template<class R> SG float fogCollision(V p,V d,float tEnd,R& rng) {
    float a,b;
    if(!fogSpan(p,d,tEnd,a,b)) return 1e30f;
    const float maj=OFF.fogDensity;
    for(float t=a;;) {
        t-=logf(fmaxf(1.f-rng.next(),1e-12f))/maj;
        if(t>=b) return 1e30f;
        if(rng.next()*maj<fogAt(p+d*t)) return t;
    }
}
// Ratio tracking of the fog between p and p + d*tEnd (compensated roulette on small weights, no cap).
SG float fogTransmittance(V p,V d,float tEnd,unsigned& seed) {
    float a,b;
    if(!fogSpan(p,d,tEnd,a,b)) return 1.f;
    const float maj=OFF.fogDensity;
    float T=1.f;
    for(float t=a;;) {
        t-=logf(fmaxf(1.f-random01(seed),1e-12f))/maj;
        if(t>=b) break;
        T*=1.f-fogAt(p+d*t)/maj;
        if(T<1e-3f) { if(random01(seed)>.5f) return 0.f; T*=2.f; }   // roulette, compensated
    }
    return T;
}
// Exact fog optical depth along p + t d over [t0, t1] (the density fogAt: rho below fogHeight, rho exp(-(y-H)/F) above,
// zero outside the fog region). The MIS weights of equiangular sampling need the free-flight density of fog
// collisions, which is fogAt(x) exp(-depth) - ratio tracking only estimates exp(-depth).
SG float fogDepth(V p,V d,float t0,float t1) {
    float a,b;
    if(t1<=t0 || !fogSpan(p,d,t1,a,b)) return 0.f;
    a=fmaxf(a,t0);
    if(b<=a) return 0.f;
    const float rho=OFF.fogDensity, F=fmaxf(OFF.fogFalloff,.01f), H=OFF.fogHeight;
    auto piece=[&](float s0,float s1) {
        if(s1<=s0) return 0.f;
        const float y0=p.y+s0*d.y-H, y1=p.y+s1*d.y-H;
        if(.5f*(y0+y1)<=0.f) return rho*(s1-s0);                 // below the fog height: constant density
        const float dy=d.y*(s1-s0);
        // rho exp(-y0/F) (1 - exp(-dy/F)) F / d.y, written with expm1 (tends to rho exp(-y0/F) (s1-s0) as d.y -> 0)
        const float e0=expf(-fmaxf(y0,0.f)/F);
        return fabsf(dy)>1e-6f*F?rho*e0*(-expm1f(-dy/F))*F/d.y:rho*e0*(s1-s0);
    };
    if(fabsf(d.y)>1e-7f) {
        const float tH=(H-p.y)/d.y;
        if(tH>a && tH<b) return piece(a,tH)+piece(tH,b);
    }
    return piece(a,b);
}
// Equiangular sampling (Kulla & Fajardo 2012) of a point on the ray o + t d, t in [a, b], for a light point y:
// density D / ((theta_b - theta_a) (D^2 + (t - tc)^2)), proportional to 1 / distance^2 to y.
struct Equi { float tc, D, th0, th1; };
SG Equi equiSetup(V o,V d,V y,float a,float b) {
    Equi e;
    e.tc=dot3(y-o,d);
    const V q=o+d*e.tc-y;
    e.D=fmaxf(sqrtf(dot3(q,q)),1e-4f);
    e.th0=atan2f(a-e.tc,e.D); e.th1=atan2f(b-e.tc,e.D);
    return e;
}
SG float equiSample(const Equi& e,float u) { return e.tc+e.D*tanf(e.th0+u*(e.th1-e.th0)); }
SG float equiPdf(const Equi& e,float t) {
    const float x=t-e.tc, range=e.th1-e.th0;
    return range>0.f?e.D/(range*(e.D*e.D+x*x)):0.f;
}
SG float misWeight3(float a,float b,float c) { a*=a; b*=b; c*=c; return a+b+c>0.f?a/(a+b+c):0.f; }

// ---- light selection
SG float globalEmitterProbability(int i) {
    if(!OFF.emitterCdf || i<0) return 0.f;
    return OFF.emitterCdf[i]-(i?OFF.emitterCdf[i-1]:0.f);
}
SG int emitterIndexOf(unsigned instance,unsigned quad) {
    if(!OFF.emitterHash) return -1;
    unsigned h=hash32(instance*0x9e3779b9u^quad)&OFF.hashMask;
    for(unsigned probe=0;probe<=OFF.hashMask;++probe) {
        const unsigned k=OFF.emitterHash[3*h];
        if(!k) return -1;
        if(k==instance+1u && OFF.emitterHash[3*h+1]==quad) return int(OFF.emitterHash[3*h+2])-1;
        h=(h+1)&OFF.hashMask;
    }
    return -1;
}
SG float localEmitterProbability(int cell,int index) {
    if(cell<0) return 0.f;
    const LightSlot* slots=params.lightCells+cell*LIGHT_SLOTS;
    for(int k=0;k<LIGHT_SLOTS && slots[k].index!=0xffffffffu;++k)
        if(int(slots[k].index)==index) return slotProbability(slots,k);
    return 0.f;
}
SG bool cellHasLights(int cell) { return cell>=0 && params.lightCells[cell*LIGHT_SLOTS].index!=0xffffffffu; }
// Probability (per face) of choosing emitter `index` from a vertex in `cell`: half local grid, half global.
SG float emitterChoice(int cell,int index) {
    const bool local=cellHasLights(cell);
    return (local?.5f*localEmitterProbability(cell,index):0.f)+(local?.5f:1.f)*globalEmitterProbability(index);
}
struct LightPick { int sun, emitters, env; float pSun, pEmitters, pEnv; };
SG LightPick lightStrategies() {
    LightPick s{0,0,0,0.f,0.f,0.f};
    const KeyLight k=keyLight();
    s.sun=maximum(k.E)>1e-9f && !((params.flags&SUN_ONLY) && !k.sun);
    s.emitters=params.emitterCount>0 && !(params.flags&SUN_ONLY);
    s.env=envTotal()>0.f && !(params.flags&SUN_ONLY);
    const float n=float(s.sun+s.emitters+s.env);
    if(n>0.f) { s.pSun=s.sun/n; s.pEmitters=s.emitters/n; s.pEnv=s.env/n; }
    return s;
}

// Lamp choice of light sampling from a vertex in `cell` (probability emitterChoice(cell, index)).
SG int pickEmitter(int cell,unsigned& seed) {
    if(cellHasLights(cell) && random01(seed)<.5f) {
        const LightSlot* slots=params.lightCells+cell*LIGHT_SLOTS;
        const float r=random01(seed);
        int j=0;
        while(j<LIGHT_SLOTS-1 && slots[j+1].index!=0xffffffffu && slots[j].cdf<=r) ++j;
        return int(slots[j].index);
    }
    return min(params.emitterCount-1,upperBound(OFF.emitterCdf,params.emitterCount,random01(seed)));
}

// first surface behind the camera's specular chain: albedo = diffuse + specular albedo (OIDN / OptiX guides), the
// specular part and roughness separately for Ray Reconstruction
struct OfflineAov { V albedo, normal, position; bool valid; V specular; float roughness; };
// Water plane that manifold sampling solves on for one vertex (deterministic in the vertex, see mneePlane), and the
// disc of surface points it accepts roots in: the support of mneeSun(). A BSDF path is owned by it exactly when it
// leaves the water through this plane inside this disc.
struct MneePlane { float y, x0, z0, r0; };
struct PathState {
    V o,d; SP beta; Wavelengths w; Media media;
    V prevPos; float prevPdf, prevCount; int prevCell, depth;
    unsigned flags;       // 1 bent since the last vertex (light sampling cannot produce it), 2 camera path,
                          // 4 last segment (collect only), 8 delta since the camera (AOV not yet taken)
    MneePlane mnee;       // with PATH_MNEE: the last vertex's manifold support
    V exit;               // with PATH_REFRACT1: where the path left the water
    float vcDVC;          // with PATH_MCAM: the VCM camera-path quantity dVC carried from that medium vertex (caustic MIS)
    int band;             // 0: all wavelengths of the packet; 1..NW: a single-wavelength branch (wavelength splitting)
    int fresh;            // after a split, at the next scattering vertex: 1 stop there, 2 the one branch going on (x NW)
    int trailMark;        // guide training: trail entries this branch shares with the path it split from
    float travel;         // camera path, before its first scattering vertex: distance travelled (pixel footprint)
    unsigned crn;         // a wavelength branch: the random state its split left (common random numbers, bdpt.cuh rngSave)
};
constexpr unsigned PATH_BENT=1u, PATH_CAMERA=2u, PATH_LAST=4u, PATH_SPECULAR=8u;
// Manifold sampling ownership: the last vertex was under water with manifold NEE on (16), and since then exactly
// one refraction out through the water surface happened (32). Such a path reaching the sun belongs to mneeSun().
constexpr unsigned PATH_MNEE=16u, PATH_REFRACT1=32u;
// The last non-delta vertex (where this segment chain was sampled) was a surface, not a medium (caustic ownership);
// MSTRAIGHT: it was a medium vertex reached by a straight segment from a SURFACE vertex; MCAM: a medium vertex seen
// straight by the camera.
constexpr unsigned PATH_SURF=64u, PATH_MSTRAIGHT=128u, PATH_MCAM=256u;
// MVOL: the last non-delta vertex was a water vertex whose caustic in-scattering was estimated by volume merging.
constexpr unsigned PATH_MVOL=512u;
// EQUI: the last vertex was the free-flight vertex of the camera segment, which also sampled a lamp equiangularly.
constexpr unsigned PATH_EQUI=1024u;
// RECON: the camera ray refracted dispersively into water; its next scattering vertex reconnects the other wavelengths
// (recon.cuh) or, failing that, the path collapses to the hero there.
constexpr unsigned PATH_RECON=2048u;
// Caustic hook of offlineSample (Adaptive path-traced tiles, offline.cu PtCaustics). With `active`, the paths whose
// last non-delta vertex y is followed by one or more specular events and then the sun / moon / a lamp belong to
// estimators over pure caustic photons, weight 1, and the path tracer's own BSDF hit of them gets weight 0:
//  - y a surface: merging at y (pure caustic surface photons);
//  - y a medium vertex reached by a straight segment from a SURFACE vertex x: connection x -> y (medium photons) with
//    MIS against merging at x of photons that scattered at y (PtCaustics::connect / merge);
//  - y in water on a straight camera segment with cameraWaterBeam(): gather the caustic water photons along the
//    segment (PtCaustics::beam). No light splats or PT hits for these paths, even on an empty gather.
//  - other medium vertices seen straight by the camera: light tracing of the medium photons (splats,
//    __raygen__tilePT), MIS (balance) with this path tracer, weight sunWeight / emitterWeight here;
//  - y a WATER vertex behind a specular event or straight after another medium vertex: volume merging of pure caustic
//    medium photons at y (PtCaustics::mergeVolume, 3D kernel, radius shrinking ~ i^((alpha-1)/3)), weight 1. Left to
//    the path tracer these were its heaviest tail (a phase sample must hit the refracted sun: ~1e-4 per sample, 1e4x
//    the mean); the noise of a deep-water view rose with time while pixels were hit for the first time;
//  - other medium vertices in those positions (haze, fog): the path tracer keeps them.
// All other paths keep the path tracer's BSDF / light-sampling MIS. Every path has exactly one last non-delta vertex,
// so the techniques partition the paths: no double counting, nothing left out. rel: 1 / reference brightness of the
// pixel's tile (relMSE weight of the guide training).
// Camera-chain wavelength reconnection (recon.cuh): where it starts, what one sample hands to the splatting raygen,
// and the per-lane arrival directions at the reconnection vertex.
struct ReconStart { V s0, face; unsigned material; Boundary b; float heroIn; };
// Arrival direction of every lane at the reconnection vertex (BSDF / phase evaluated per lane there) and the surface's
// shading normal before the ns -> ng fallback (applied per lane, as makeBsdf does for one direction).
struct LaneWo { V wo[NW]; V nsRaw; SP d, f; };      // d, f: the surface's diffuse / f0 reflectance spectra
// One sample's reconnection state: start, lanes' directions, lane accumulators (radiance / wavelength pdf per lane:
// spectrumToRgb without the CIE weights), the lanes' film points and wavelengths. It lives in MEMORY (a local array the
// caller indexes at run time), not in registers: values live across optixTrace are saved and restored at every trace,
// and ~45 of them made every path-traced sample 1.8x slower even when no sample reconnected.
struct ReconMem {
    ReconStart rs; LaneWo lw; SP acc; float px[NW], py[NW], l[NW];
    V sk[NW], x1; float dens[NW], Zp; int medium;     // roots, vertex, MIS densities for reconValidate (recon.cuh)
    float qHero;                    // film density at the hero's film point: the path carries beta x qHero (recon.cuh)
};
struct NoPtMerge {
    bool active=false; float rel=1.f;
    ReconMem* mem=nullptr; mutable int recOn=0;
    bool fixedWavelengths() const { return false; }
    Wavelengths wavelengths() const { return Wavelengths{}; }
    bool reconnect() const { return false; }
    float filmDensity(float,float) const { return 0.f; }
    V merge(V,const Scatter&,const SP&,const Wavelengths&,int,float,bool,const LaneWo* =nullptr,SP* =nullptr) const { return gray(0.f); }
    template<class T> V connect(const T&,V,const Scatter&,const SP&,const Wavelengths&,const Media&,unsigned&,float,const LaneWo* =nullptr,SP* =nullptr) const { return gray(0.f); }
    V mergeVolume(V,const Scatter&,const SP&,const Wavelengths&,const Media&,const LaneWo* =nullptr,SP* =nullptr) const { return gray(0.f); }
    float sunWeight(V,V,float) const { return 1.f; }
    float emitterWeight(int,float,float) const { return 1.f; }
    void note(V) const {}
    V beam(V,V,float,const SP&,const MediumSpec&,unsigned) const { return gray(0.f); }
};
constexpr int OFFLINE_STACK=6;

SG float misWeight(float a,float b) { a*=a; b*=b; return a+b>0.f?a/(a+b):0.f; }
// Offline rays reach across the whole snapshot (the real-time FAR_RAY = 320 would cut off light paths from the
// infinite-light disc and distant geometry); RAY_INFINITE marks connections to the sun / sky.
constexpr float RAY_INFINITE=1e20f;
// (Medium vertices of the atmosphere can lie outside the scene's bounding sphere, so offline rays are unbounded.)
SG float offlineFar() { return 1e19f; }
// Medium the camera starts in: the snapshot's material word (biome-tinted water, glass, ice), else the flag.
SG unsigned cameraMediumOf() { return OFF.cameraMedium?OFF.cameraMedium:(params.camera[C_UNDERWATER]>.5f?3u:0u); }
// The light and camera passes must agree before either relinquishes the straight-through
// caustic. A missing photon in this iteration is a zero estimate, never a fallback to PT.
SG bool cameraWaterBeam() {
    return OFF.ptCaustics && OFF.mediumHead && OFF.volumes && kind(cameraMediumOf())==3 &&
           !(OFF.ptcOff&(1|8|16));
}

// Medium around a point from the geometry alone (older snapshots without the medium outside each emitter face,
// keyframed cinema cameras): six rays along the axes; the first dielectric face each one meets decides (seen from
// behind: inside that block's medium; from the front: the medium beyond a shared face, or air). Opaque faces, films
// and cutouts are stepped through, so the lamp itself or a pool wall does not hide the water around the point. The
// majority of the rays that decided wins, ties go to the upward ray. Rays that leave the world do not vote.
constexpr unsigned EMITTER_MEDIUM_UNKNOWN=0xffffffffu;
template<class T> SG unsigned mediumAt(const T& tracer,V p) {
    unsigned vote[6]; int n=0, upIndex=-1;
    for(int r=0;r<6;++r) {
        const V d=vec(r==2?1.f:r==3?-1.f:0.f,r==0?1.f:r==1?-1.f:0.f,r==4?1.f:r==5?-1.f:0.f);
        V o=p;
        for(int k=0;k<32;++k) {
            const Hit h=tracer.closest(o,d,offlineFar());
            if(h.t<0.f) break;
            const Surface s=unpack(h,o,d);
            if(dielectric(s.material)) {
                unsigned own=kind(s.material)==1 || kind(s.material)==6?kind(s.material):s.material;
                unsigned m=dot3(d,s.ng)>0.f?own:(s.contact?s.contact:0u);
                if(kind(m)==1 || kind(m)==6) m=kind(m);
                if(r==0) upIndex=n;
                vote[n++]=m;
                break;
            }
            o=stepAlong(s.point,s.ng,d);
        }
    }
    if(n==0) return 0u;
    int best=-1, bestCount=0;
    for(int i=0;i<n;++i) {
        int c=0;
        for(int j=0;j<n;++j) c+=sameMedium(vote[i],vote[j])?1:0;
        if(c>bestCount || (c==bestCount && i==upIndex)) { best=i; bestCount=c; }
    }
    return vote[best];
}

// Transmittance of a shadow segment (light sampling): media along the way, thin films pass, dielectrics
// stop it (their light belongs to BSDF paths).
template<class T>
SG SP shadowSpectral(const T& tracer,V o,V d,float limit,Media media,const Wavelengths& w,unsigned& seed,bool look=false) {
    SP Tr=sp(1.f);
    const bool finite=limit<RAY_INFINITE;
    const V end=o+d*limit;                 // fixed end point: film offsets must not push it onto the light
    for(int i=0;;++i) {
        // no crossing cap: long chains of films end by compensated roulette (unbiased)
        if(i>=64) { if(random01(seed)>=.9f) return sp(0.f); Tr=Tr*(1.f/.9f); }
        Hit h=tracer.closest(o,d,limit,look);
        const bool escaped=h.t<0.f;
        const float tEnd=escaped?(finite?limit:1e30f):h.t;
        float a,b; mediumSpan(media.current,o,d,tEnd,escaped && !finite,a,b);
        const MediumSpec m=mediumSpectral(media.current,w);
        Tr=Tr*spExp((m.sigmaA+m.sigmaS)*(-(b-a)));
        if(!media.current) Tr=Tr*fogTransmittance(o,d,tEnd,seed);
        if(h.t<0.f) return Tr;
        Surface s=unpack(h,o,d);
        if(!transmissive(s.material) || dielectric(s.material)) return sp(0.f);
        // thin film: colour filter and the transmitted Fresnel share
        Tr=Tr*albedoSpectrum(OFF.rgbTable,s.albedo,w)*((1.f-filmInterface(d,s.ng).fresnel)*(1.f-s.coverage));
        if(spMax(Tr)<=0.f) return Tr;
        o=stepAlong(s.point,s.ng,d);
        if(finite) { const V rem=end-o; if(dot3(rem,d)<=0.f) return Tr; limit=sqrtf(dot3(rem,rem)); }
        else limit-=h.t;
        if(limit<=0.f) return Tr;
    }
}


// ---- Spectral BSDF: the reflectance parameters are upsampled as reflectance spectra and the BSDF is evaluated per
// wavelength (passive at every wavelength whenever the RGB model is passive for reflectances in [0,1]). Upsampling the
// finished RGB BSDF value as an unbounded spectrum instead scaled a bounded shape by 2 max(rgb): a passive red
// material reflected more than it received at long wavelengths (hemispherical albedo 1.7 at 700 nm, review 1).
SG SP bsdfSpectrum(const Bsdf& m,const BsdfParts& p,const Wavelengths& w) {
    if(p.spec<=0.f && p.diff<=0.f) return sp(0.f);
    const SP d=albedoSpectrum(OFF.rgbTable,m.diffuse,w), f=albedoSpectrum(OFF.rgbTable,m.f0,w);
    SP r; for(int i=0;i<NW;++i) r.v[i]=p.spec*(p.fres+(1.f-p.fres)*f.v[i])+p.diff*d.v[i]*(1.f-f.v[i]);
    return r;
}
struct SpecEval { SP value; float pdf; };
// value = f(wo,wi) |ns.wi| per wavelength (medium: the phase function), pdf: density of sampling wi from wo.
SG SpecEval evalScatterSpectral(const Scatter& v,V wi,const Wavelengths& w) {
    if(v.medium) { const float ph=henyeyGreenstein(-dot3(v.wo,wi),v.g); return {sp(ph),ph}; }
    const BsdfParts p=evalBsdfParts(v.bsdf,v.wo,wi);
    return {bsdfSpectrum(v.bsdf,p,w),p.pdf};
}

// ---- Specular manifold sampling of sunlight through the (wavy) water surface into a vertex under water.
// Unbiased SMS (Zeltner, Georgiev, Jakob 2020): Newton's method on the surface point X where the refracted sun ray
// passes through p, started from random points of a disc around the flat-water solution; 1/p(X) is estimated by
// Bernoulli trials (restarts until X is found again). The irradiance of the refracted beam at p follows from the area
// ratio between the water plane and the receiver plane (finite differences of the mapping X -> landing point), so
// focusing by the waves (caustics, god rays in the volume) is exact per solution.
// Support: the plane and the start disc are a deterministic function of the vertex (mneePlane, along the key light's
// axis), and only roots inside the disc are accepted. Every such root is reached with p > 0 (Newton converges from
// a neighbourhood of a regular root), so BSDF paths that leave through the plane inside the disc are exactly the
// paths mneeSun() can produce; they are owned by it, all others stay with BSDF sampling (weight 1, PATH_BENT).
// Returns the radiance factor value(wo,wi) * E / |N.wi| * (trials); the caller divides by the strategy pdf.
constexpr float MNEE_MIN_SUN=.05f;
#ifndef MNEE_SAME_ROOT2
#define MNEE_SAME_ROOT2 1e-8f
#endif      // sun elevation (sin) below which BSDF sampling keeps these paths
SG bool mneeResidual(V toSun,float yw,float x,float z,float n,float time,V& t,float& F) {
    const V X=vec(x,yw,z);
    const V nrm=waterNormalAt(vec(0.f,1.f,0.f),X,time);
    const Interface f=solveInterface(-toSun,nrm,1.f,n);
    if(f.fresnel>=1.f) return false;
    t=f.refracted; F=f.fresnel;
    return true;
}
// Squared residual (refracted sun direction minus the direction to p) at the surface point (x, yw, z); 1e30 when the
// sun cannot refract there.
SG float mneeResidual2(V p,V toSun,float yw,float x,float z,float n,float time) {
    V t; float F;
    if(!mneeResidual(toSun,yw,x,z,n,time,t,F)) return 1e30f;
    const V r=t-unit(p-vec(x,yw,z));
    return dot3(r,r);
}
SG bool mneeSolve(V p,V toSun,float yw,float n,float time,float& x,float& z) {
    int polish=-1;
    for(int it=0;it<32;++it) {
        V t; float F;
        if(!mneeResidual(toSun,yw,x,z,n,time,t,F)) return false;
        const V d=unit(p-vec(x,yw,z)), r=t-d;
        const float r2=r.x*r.x+r.y*r.y+r.z*r.z;
        // Converged: polish with up to 3 more Newton steps, each kept only if it lowers the residual, so the root's
        // position is as precise as float allows. The Bernoulli trials of mneeSun identify "the same root" by position:
        // an imprecise root made the 1/p estimate depend on that tolerance (a loose one merged neighbouring roots near
        // caustic folds: ~4% too dark on a real pool; a tight one split one root: too bright).
        if(r2<1e-11f && polish<0) polish=0;
        if(polish>=3) return true;
        const float h=1e-3f;
        V tx,tz; float Fx,Fz;
        if(!mneeResidual(toSun,yw,x+h,z,n,time,tx,Fx) || !mneeResidual(toSun,yw,x,z+h,n,time,tz,Fz)) return false;
        const V rx=tx-unit(p-vec(x+h,yw,z)), rz=tz-unit(p-vec(x,yw,z+h));
        const float a=(rx.x-r.x)/h, b=(rz.x-r.x)/h, c=(rx.z-r.z)/h, e=(rz.z-r.z)/h, det=a*e-b*c;
        if(fabsf(det)<1e-14f) return polish>=0;
        float dx=(e*r.x-b*r.z)/det, dz=(-c*r.x+a*r.z)/det;
        const float len=sqrtf(dx*dx+dz*dz);
        if(len>.5f) { dx*=.5f/len; dz*=.5f/len; }
        if(polish>=0) {
            if(!(mneeResidual2(p,toSun,yw,x-dx,z-dz,n,time)<r2)) return true;   // no further improvement
            ++polish;
        }
        x-=dx; z-=dz;
    }
    return polish>=0;
}
// Landing point on the plane (p, N) of the refracted sun ray through the surface point (x, yw, z).
SG bool mneeLanding(V p,V N,V toSun,float yw,float x,float z,float n,float time,V& q) {
    V t; float F;
    if(!mneeResidual(toSun,yw,x,z,n,time,t,F)) return false;
    const V X=vec(x,yw,z);
    const float den=dot3(N,t);
    if(fabsf(den)<1e-6f) return false;
    q=X+t*(dot3(N,p-X)/den);
    return true;
}
// Landing offset D (landing point minus surface point) for the surface point shifted by (dx, 0, dz) from X, with
// pX = p - X: relative vectors only, so finite differences of D keep float precision at any world coordinate.
SG bool mneeOffset(V pX,V N,V toSun,float yw,float x,float z,float dx,float dz,float n,float time,V& D) {
    V t; float F;
    if(!mneeResidual(toSun,yw,x+dx,z+dz,n,time,t,F)) return false;
    const float den=dot3(N,t);
    if(fabsf(den)<1e-6f) return false;
    D=t*((dot3(N,pX)-N.x*dx-N.z*dz)/den);
    return true;
}
SG bool waterTop(Hit h,V o,V d) {
    if(h.t<0.f || kind(materialOf(h))!=3) return false;
    return fabsf(unpack(h,o,d).ng.y)>.92f;
}
// The water plane above the vertex along the flat refraction of the key light's axis (or straight up when that is
// blocked) and the disc of start points / accepted roots around the flat solution. False: no manifold support.
template<class T>
SG bool mneePlane(const T& tracer,V p,bool medium,V ng,const KeyLight& key,float n,MneePlane& out) {
    if(!key.sun || key.dir.y<MNEE_MIN_SUN) return false;
    const Interface flat=solveInterface(-key.dir,vec(0.f,1.f,0.f),1.f,n);
    if(flat.fresnel>=1.f) return false;
    const V t0=flat.refracted;
    const V up0=medium?p:offsetPoint(p,ng,-t0);
    Hit hs=tracer.closest(up0,-t0,offlineFar());
    float yw=up0.y-t0.y*hs.t;
    if(!waterTop(hs,up0,-t0)) {
        const V upV=medium?p:offsetPoint(p,ng,vec(0.f,1.f,0.f));
        hs=tracer.closest(upV,vec(0.f,1.f,0.f),offlineFar());
        if(!waterTop(hs,upV,vec(0.f,1.f,0.f))) return false;
        yw=upV.y+hs.t;
    }
    if(yw<=p.y) return false;
    const float s0=(p.y-yw)/t0.y;
    const V X0=p-t0*s0;
    out={yw,X0.x,X0.z,.3f+.1f*(yw-p.y)};
    return true;
}
SG bool mneeOwns(const MneePlane& m,V exit) {
    const float dx=exit.x-m.x0, dz=exit.z-m.z0;
    return fabsf(exit.y-m.y)<2e-3f*fmaxf(1.f,fabsf(m.y)) && dx*dx+dz*dz<m.r0*m.r0;
}
template<class T>
SG SP mneeSun(const T& tracer,V p,const Scatter& vertex,V ng,const Wavelengths& w,const KeyLight& key,unsigned& seed,
              unsigned waterMedium,const MneePlane& plane) {
    const V toSun=sampleKeyCone(key,seed);
    const float n=spectralIndex(3u,w.l[0]), time=params.camera[C_TIME];
    const float yw=plane.y, R0=plane.r0;
    float x=plane.x0, z=plane.z0;
    {
        const float r=R0*sqrtf(random01(seed)), phi=2.f*PI*random01(seed);
        x+=r*cosf(phi); z+=r*sinf(phi);
    }
    if(!mneeSolve(p,toSun,yw,n,time,x,z)) return sp(0.f);
    if((x-plane.x0)*(x-plane.x0)+(z-plane.z0)*(z-plane.z0)>=R0*R0) return sp(0.f);   // outside the support
    // Bernoulli trials: restarts until the same solution is found again, E[k] = 1/p. k = sum over j >= 0 of
    // 1[the first j restarts fail]; terms beyond 256 restarts are kept by compensated roulette, so the estimate of
    // 1/p stays unbiased without a trial cap and its expected cost stays bounded.
    float k=1.f, weight=1.f;
    for(int trial=1;;++trial) {
        if(trial>256) { if(random01(seed)>=.95f) break; weight*=1.f/.95f; }
        const float r=R0*sqrtf(random01(seed)), phi=2.f*PI*random01(seed);
        float x2=plane.x0+r*cosf(phi), z2=plane.z0+r*sinf(phi);
        if(mneeSolve(p,toSun,yw,n,time,x2,z2) && (x2-x)*(x2-x)+(z2-z)*(z2-z)<MNEE_SAME_ROOT2) break;
        k+=weight;
    }
    const V X=vec(x,yw,z);
    V wi=X-p; const float dist=sqrtf(dot3(wi,wi));
    if(!(dist>1e-5f)) return sp(0.f);
    wi=wi*(1.f/dist);
    const SpecEval e=evalScatterSpectral(vertex,wi,w);
    if(spMax(e.value)<=0.f) return sp(0.f);
    // p sees the water surface at X (nothing in between)
    const V from=vertex.medium?p:offsetPoint(p,ng,wi);
    const Hit hx=tracer.closest(from,wi,dist*1.01f+1e-3f);
    if(hx.t<0.f || fabsf(hx.t-dist)>2e-3f*fmaxf(1.f,dist) || kind(materialOf(hx))!=3) return sp(0.f);
    // X sees the sun
    const SP Tair=shadowSpectral(tracer,X+vec(0.f,2e-3f,0.f),toSun,RAY_INFINITE,Media{0u,0u},w,seed);
    if(spZero(Tair)) return sp(0.f);
    V tX; float F;
    if(!mneeResidual(toSun,yw,x,z,n,time,tX,F)) return sp(0.f);
    // beam compression: receiver plane through p (surface: geometric normal; medium: across the beam)
    const V N=vertex.medium?wi:ng;
    // Beam compression |dA_receiver / dA_plane| by CENTRAL differences of the landing map (relative offsets): the
    // one-sided difference's first-order error, divided into 1/area (convex) near the focusing folds of the waves,
    // made the caustics systematically too bright (+3..4% on a real pool, +15% in its brightest regions).
    const float h=5e-4f;
    const V pX=p-vec(x,yw,z);
    V Dxp,Dxm,Dzp,Dzm;
    if(!mneeOffset(pX,N,toSun,yw,x,z,h,0.f,n,time,Dxp) || !mneeOffset(pX,N,toSun,yw,x,z,-h,0.f,n,time,Dxm) ||
       !mneeOffset(pX,N,toSun,yw,x,z,0.f,h,n,time,Dzp) || !mneeOffset(pX,N,toSun,yw,x,z,0.f,-h,n,time,Dzm)) return sp(0.f);
    const V qx=vec(1.f,0.f,0.f)+(Dxp-Dxm)*(.5f/h), qz=vec(0.f,0.f,1.f)+(Dzp-Dzm)*(.5f/h);
    const float area=fabsf(dot3(cross3(qx,qz),N));
    if(!(area>1e-8f)) return sp(0.f);
    const MediumSpec water=mediumSpectral(waterMedium,w);      // the actual (biome-tinted) water of this vertex
    const SP Tw=spExp((water.sigmaA+water.sigmaS)*(-dist));
    const float cosN=fmaxf(fabsf(dot3(N,wi)),1e-4f);
    SP c=e.value*unboundedSpectrum(OFF.rgbTable,key.E,w)*Tw*Tair*(toSun.y*(1.f-F)/area/cosN*k);
    // The root depends on the wavelength with water dispersion: only the hero is valid. Applied once: a packet
    // that already collapsed (secondary pdf 0) carries the hero weight through its pdf.
    if(OFF.waterDispersion && !singleWavelength(w)) { for(int i=1;i<NW;++i) c.v[i]=0.f; c.v[0]*=float(NW); }
    return c;
}

// Free flight through the current medium of one segment (shared by the path tracer and, through the same rules, the
// bidirectional core): scattering in the medium's span (water, glass, haze sphere) by spectral tracking (absorption
// analytic), the grey height fog by delta tracking in its region. Invalid candidates (beyond their own region) are
// discarded before the earliest valid event is chosen: an expired haze candidate must not hide a fog collision.
struct FreeFlight { float t; bool medium, fog; };
template<class R> SG FreeFlight freeFlight(const MediumSpec& ms,unsigned medium,V o,V d,bool hit,float tHit,SP& beta,
                                           const Wavelengths& w,R& rng) {
    const float rnd0=rng.next(), rnd1=rng.next();
    float a,b; mediumSpan(medium,o,d,hit?tHit:1e30f,!hit,a,b);
    float tScatter=1e30f; int c=0;
    SP pick; float mass=0.f;
    for(int i=0;i<NW;++i) { pick.v[i]=w.pdf[i]>0.f?fmaxf(beta.v[i],0.f):0.f; mass+=pick.v[i]; }
    if(mass>0.f) {
        for(int i=0;i<NW;++i) pick.v[i]/=mass;
        float acc=0.f; c=NW-1;
        for(int i=0;i<NW;++i) { acc+=pick.v[i]; if(rnd0<acc) { c=i; break; } }
        if(ms.sigmaS.v[c]>0.f) tScatter=a-logf(fmaxf(1.f-rnd1,1e-12f))/ms.sigmaS.v[c];
        if(tScatter>=b) tScatter=1e30f;
    }
    const float tFog=medium?1e30f:fogCollision(o,d,hit?tHit:1e30f,rng);
    const bool inMedium=fminf(tScatter,tFog)<1e30f;
    const bool fog=inMedium && tFog<tScatter;
    const float travel=inMedium?fminf(tScatter,tFog):(hit?tHit:1e30f);
    const float span=fmaxf(0.f,fminf(travel,b)-a);
    // weight: analytic absorption, and the scattering survival / collision density over its pdf
    const SP Ta=spExp(ms.sigmaA*(-span)), S=spExp(ms.sigmaS*(-span));
    float pdf=0.f;
    if(inMedium && !fog) {
        for(int i=0;i<NW;++i) pdf+=pick.v[i]*ms.sigmaS.v[i]*S.v[i];
        beta=beta*ms.sigmaS*Ta*S*(1.f/fmaxf(pdf,1e-30f));
    } else if(mass>0.f && spMax(ms.sigmaS)>0.f) {
        for(int i=0;i<NW;++i) pdf+=pick.v[i]*S.v[i];
        beta=beta*Ta*S*(1.f/fmaxf(pdf,1e-30f));
    } else beta=beta*Ta;
    return {travel,inMedium,fog};
}
// Density with which freeFlight() (same segment, same throughput it picks the channel from) produces a collision of
// the given kind at t: a medium collision (spectral tracking in the medium's span, mixture over the picked channel)
// that the fog did not pre-empt, or a fog collision (delta tracking) that the medium did not pre-empt. Used by the
// MIS weights between free-flight vertices with light sampling / phase sampling and equiangular sampling.
SG float flightPdf(const MediumSpec& ms,unsigned medium,V o,V d,bool hit,float tHit,const SP& beta,const Wavelengths& w,
                   float t,bool fog) {
    float a,b; mediumSpan(medium,o,d,hit?tHit:1e30f,!hit,a,b);
    float pick[NW]; float mass=0.f;
    for(int i=0;i<NW;++i) { pick[i]=w.pdf[i]>0.f?fmaxf(beta.v[i],0.f):0.f; mass+=pick[i]; }
    float survive=1.f, collide=0.f;
    if(mass>0.f) {
        survive=0.f;
        const float span=fmaxf(0.f,fminf(t,b)-a);
        const bool inside=t>=a && t<b;
        for(int i=0;i<NW;++i) {
            const float p=pick[i]/mass, sg=ms.sigmaS.v[i], S=expf(-sg*span);
            survive+=p*S;
            if(inside) collide+=p*sg*S;
        }
    }
    if(medium || !fogActive()) return fog?0.f:collide;
    const float Tf=expf(-fogDepth(o,d,0.f,t));
    if(!fog) return collide*Tf;
    float fa,fb;
    if(!fogSpan(o,d,hit?tHit:1e30f,fa,fb) || t<fa || t>=fb) return 0.f;
    return fogAt(o+d*t)*Tf*survive;
}
// A path segment's equiangular lamp strategy (offline.cuh equiNee): the hull [a, b] of its scattering spans, the
// probability q it runs with, and the light cell its lamp choice uses (that of the hull's midpoint).
struct EquiSeg { V o, d; float a, b, q; int cell; };

// Equiangular lamp sampling along the CAMERA segment (Kulla & Fajardo 2012), before the path loop. In a scattering
// medium a lamp's single scattering is concentrated near the lamp, while free flight puts its vertices anywhere along
// the ray (in a 12-block fogged room only a quarter of the camera rays scatter at all, uniformly in depth): a lamp
// point y is chosen as light sampling does, then a point x on the camera ray with density ~ 1 / |x - y|^2, and the
// in-scattering at x is estimated with one shadow ray. Three strategies produce such (x, y): free flight + light
// sampling (P1), this one (P2), free flight + phase sampling hitting the lamp (P3); power heuristic over the three,
// per scattering component (medium / fog: their free-flight densities differ). Only the camera segment: per segment
// everywhere it doubled the path tracer's cost per sample (a third ray per segment, and the loop's register pressure
// slowed every scene by 21%) for a 13% lower error in a fogged cellar. Used where lamps can dominate the medium's
// light: height fog, water, the haze when the sun is down. Returns the estimate; seg: the hull, q, lamp-choice cell.
template<class T>
SG V equiCamera(const T& tracer,V o,V d,const Media& media,const Wavelengths& w,const LightPick& lights,int nl,
                const KeyLight& key,unsigned& seed,EquiSeg& seg) {
    V out=gray(0.f);
    seg=EquiSeg{o,d,0.f,0.f,0.f,-1};
    if(!OFF.equiangular || !lights.emitters) return out;
    const bool water=kind(media.current)==3;
    if(!(water || (!media.current && (fogActive() || !key.sun)))) return out;
    const Hit h0=tracer.closest(o,d,offlineFar(),true);
    const bool hit=h0.t>=0.f;
    const MediumSpec ms=mediumSpectral(media.current,w);
    {
        float a=1e30f, b=-1e30f, t0, t1;
        if(spMax(ms.sigmaS)>0.f) { mediumSpan(media.current,o,d,hit?h0.t:1e30f,!hit,t0,t1); if(t1>t0) { a=t0; b=t1; } }
        if(!media.current && fogSpan(o,d,hit?h0.t:1e30f,t0,t1)) { a=fminf(a,t0); b=fmaxf(b,t1); }
        if(!(b>a)) return out;
        seg.a=a; seg.b=b; seg.q=1.f; seg.cell=lightCellOf(o+d*(.5f*(a+b)));
    }
    const SP beta0=sp(1.f);
    const int eqIndex=seg.q>0.f?pickEmitter(seg.cell,seed):-1;
    if(eqIndex>=0) {
        const int index=eqIndex;
        const Emitter& e=params.emitters[index];
        V y,ny; float tu,tv;
        emitterPoint(e,random01(seed),random01(seed),random01(seed),y,tu,tv,ny);
        const Equi eq=equiSetup(o,d,y,seg.a,seg.b);
        const float t=fminf(fmaxf(equiSample(eq,random01(seed)),seg.a),seg.b), pe=equiPdf(eq,t);
        const V x=o+d*t;
        V wi=y-x; const float d2=dot3(wi,wi), dist=sqrtf(d2);
        wi=wi*(1.f/fmaxf(dist,1e-12f));
        const float cosL=-dot3(ny,wi), area=fmaxf(e.corner.w,1e-12f);
        const float pa2=seg.q*emitterChoice(seg.cell,index)/area;
        if(pe>0.f && cosL>0.f && dist>1e-5f && pa2>0.f) {
            // scattering components at x: the medium's (haze / water) and the fog's
            float ma,mb; mediumSpan(media.current,o,d,hit?h0.t:1e30f,!hit,ma,mb);
            const bool inMed=spMax(ms.sigmaS)>0.f && t>=ma && t<mb;
            float fa,fb;
            const bool inFog=!media.current && fogSpan(o,d,hit?h0.t:1e30f,fa,fb) && t>=fa && t<fb;
            const float rho=inFog?fogAt(x):0.f;
            if(inMed || rho>0.f) {
                const float toArea=cosL/d2;                         // solid angle at x -> lamp area
                const float P2=pe*pa2/toArea;                       // (t, solid angle) measure
                const int cellX=lightCellOf(x);
                const float P1l=nl*lights.pEmitters*emitterChoice(cellX,index)/area/toArea;
                const float splitX=(0<OFF.splitDepth)?float(max(1,OFF.bsdfSplits)):1.f;
                Scatter vx; vx.medium=true; vx.wo=-d; vx.cell=guideFind(x);
                const float mu=dot3(d,wi);
                SP sum=sp(0.f);
                if(inMed) {
                    vx.g=ms.g;
                    const float ph=henyeyGreenstein(mu,ms.g);
                    const float pd=flightPdf(ms,media.current,o,d,hit,h0.t,beta0,w,t,false);
                    const float w2=misWeight3(P2,pd*P1l,pd*splitX*guideMix(ph,vx,wi,true));
                    sum=sum+ms.sigmaS*(ph*w2);
                }
                if(rho>0.f) {
                    vx.g=OFF.fogAnisotropy;
                    const float ph=henyeyGreenstein(mu,OFF.fogAnisotropy);
                    const float pd=flightPdf(ms,media.current,o,d,hit,h0.t,beta0,w,t,true);
                    const float w2=misWeight3(P2,pd*P1l,pd*splitX*guideMix(ph,vx,wi,true));
                    sum=sum+sp(rho*ph*w2);
                }
                if(spMax(sum)>0.f) {
                    // transmittance along the segment up to x (exact: absorption + scattering of the medium in
                    // its span, the fog's optical depth), then to the lamp (shadow ray, as light sampling)
                    const float span=fmaxf(0.f,fminf(t,mb)-ma);
                    const SP Tx=spExp((ms.sigmaA+ms.sigmaS)*(-span))*(media.current?1.f:expf(-fogDepth(o,d,0.f,t)));
                    const V segment=offsetPoint(y,ny,-wi)-x;
                    const float limit=sqrtf(dot3(segment,segment));
                    if(limit>1e-6f) {
                        const SP Tr=shadowSpectral(tracer,x,segment*(1.f/limit),limit,media,w,seed);
                        if(!spZero(Tr)) {
                            const SP L=unboundedSpectrum(OFF.rgbTable,emitterRadiance(e,tu,tv),w);
                            out=out+spectrumToRgb(Tx*sum*L*Tr*(1.f/P2),w);
                        }
                    }
                }
            }
        }
    }
    return out;
}

#include "recon.cuh"

// One camera sample: RGB estimate of the radiance arriving along (o, d).
template<class T,class CM=NoPtMerge>
SG V offlineSample(const T& tracer,V o,V d,Media media,unsigned& seed,OfflineAov* aov,const CM* cm=nullptr) {
    const LightPick lights=lightStrategies();
    const bool causticOwned=cm && cm->active;        // merging owns surface -> specular chain -> small light
    const int nl=max(1,OFF.lightSamples);
    const bool bsdfOnly=OFF.clampRadiance==-1.f, lightOnly=OFF.clampRadiance==-2.f || OFF.clampRadiance==-8.f || OFF.clampRadiance==-9.f;   // MIS checks
    // manifold diagnostics (non-strict only): -3 keeps the BSDF paths mneeSun owns (double count), -4 drops mneeSun
    const bool keepOwned=OFF.clampRadiance==-3.f, dropMnee=OFF.clampRadiance==-4.f;
    const KeyLight key=keyLight();
    PathState stack[OFFLINE_STACK];
    int top=0, budget=OFF.splitBudget;
    {
        PathState first{};
        // the photons' wavelength packet when merging (one packet per iteration, offline.cu iterationWavelengths)
        first.o=o; first.d=d; first.beta=sp(1.f); first.w=cm && cm->fixedWavelengths()?cm->wavelengths():sampleWavelengths(random01(seed)); first.media=media;
        first.prevPos=o; first.prevPdf=0.f; first.prevCount=1.f; first.prevCell=-1; first.depth=0;
        first.flags=PATH_CAMERA|PATH_SPECULAR;
        stack[top++]=first;
    }
    V rgb=gray(0.f);
    // camera-chain wavelength reconnection (recon.cuh; Adaptive path-traced tiles): after it, every contribution of the
    // sample goes to the lanes' accumulators (cm->mem, splatted at each lane's film point by the caller), reconLum =
    // their luminance (guide training only)
    const bool reconOn=cm && cm->reconnect();
    bool reconLanes=false;
    float reconLum=0.f;
    auto addSpectrum=[&](const SP& x,const Wavelengths& w) {
        if(reconLanes) { laneAdd(cm->mem->acc,x,w); reconLum+=luminance(spectrumToRgb(x,w)); }
        else rgb=rgb+spectrumToRgb(x,w);
    };
    // equiangular lamp sampling of the camera segment (see equiCamera); the loop's first segment is that segment
    EquiSeg eqCam;
    if(!bsdfOnly) rgb=equiCamera(tracer,o,d,media,stack[0].w,lights,nl,key,seed,eqCam);
    else eqCam=EquiSeg{o,d,0.f,0.f,0.f,-1};
    bool camSegment=eqCam.q>0.f;
    float eqPd=0.f;                  // free-flight density of the camera segment's medium vertex (with PATH_EQUI)
    // Adaptive: this path trains the radiance guide with its own estimates of incident radiance (practical path
    // guiding): every later contribution C reaches vertex i along its sampled direction as L = C / throughput_i, and
    // the histogram gets L / pdf (an estimate of the bin's integral of L). Single paths only (no branching).
    // Variance-aware (Rath et al. 2020): the histogram gets the SECOND moment (w L)^2 / pdf, w = throughput before the
    // vertex x relMSE weight of the pixel; guideBuild takes the square root per bin, so the guide approaches
    // p ~ sqrt(E[(w L)^2]), the variance-optimal density for an integrand that is itself estimated (by the rest of the
    // path), aimed at the relative error of the image. Any such table is only a pdf: estimates stay unbiased.
    struct TrailEntry { V p, d; float beta, pdf, sum, w; };
    TrailEntry trail[8]; int trailN=0; float trailLum=0.f;
    const bool train=OFF.guideTrain && OFF.guide && OFF.bsdfSplits<=1 && OFF.splitDepth<=0;
    const float relWeight=cm?cm->rel:1.f;
    auto distribute=[&]() {
        const float now=luminance(rgb)+reconLum, dl=now-trailLum; trailLum=now;
        if(dl!=0.f) for(int i=0;i<trailN;++i) trail[i].sum+=dl/trail[i].beta;
    };
    auto recordTrail=[&](int from) {        // complete entries -> radiance guide (second moment: variance-aware)
        for(int i=from;i<trailN;++i) if(trail[i].sum>0.f && trail[i].pdf>0.f) {
            const float wl=trail[i].w*trail[i].sum;
            guideRecord(trail[i].p,trail[i].d,OFF.guideSecondMoment?wl*wl/trail[i].pdf:wl/trail[i].pdf,GUIDE_RADIANCE);
        }
        trailN=min(trailN,from);
    };
    while(top>0) {
        PathState s=stack[--top];
        if(OFF.waveCrn && s.crn) { seed=s.crn; s.crn=0; }   // a wavelength branch: the same numbers as its siblings
        // a wavelength branch shares the trail up to its split; what the previous branch added after it is complete
        if(train && s.trailMark<trailN) { distribute(); recordTrail(s.trailMark); }
        for(int events=0;;++events) {
            // no deterministic event cap: very long chains end by compensated roulette (unbiased)
            if(events>=4096) { if(random01(seed)>=.95f) break; s.beta=s.beta*(1.f/.95f); }
            // (not reordered: the path tracer's state across a trace is ~2 kB, and sorting it cost more than the coherence
            // gave: 1.4-2x per sample; the bidirectional walks, bdpt.cuh advance, gain 20-25%)
            Hit h=tracer.closest(s.o,s.d,offlineFar(),s.depth==0);   // the camera chain looks (VIS_LOOK)
            const bool hit=h.t>=0.f;
            const MediumSpec ms=mediumSpectral(s.media.current,s.w);
            // Long beam, before sampling a collision. Null boundaries can split the
            // straight camera path into segments. beta already accounts for earlier ones.
            const bool beam=causticOwned && s.depth==0 && !(s.flags&PATH_BENT) &&
                            kind(s.media.current)==3 && cameraWaterBeam();
            if (beam) {
                const V b=cm->beam(s.o,s.d,hit?h.t:openWaterEnd(s.o,s.d),s.beta,ms,seed);
                rgb=rgb+b;
                cm->note(b);
            }
            const SP beta0=s.beta;                   // throughput before this segment (free-flight pdf)
            // the camera segment sampled lamps equiangularly before the loop (equiCamera): its free-flight vertex and a
            // phase-sampled lamp hit from it weight against that strategy
            const EquiSeg seg=camSegment?eqCam:EquiSeg{s.o,s.d,0.f,0.f,0.f,-1};
            camSegment=false;
            SeedRng sr{seed};
            const FreeFlight ff=freeFlight(ms,s.media.current,s.o,s.d,hit,h.t,s.beta,s.w,sr);
            // free-flight density of a medium vertex (MIS against the equiangular strategy of this segment)
            const float pdFlight=ff.medium && seg.q>0.f?flightPdf(ms,s.media.current,s.o,s.d,hit,h.t,beta0,s.w,ff.t,ff.fog):0.f;
            Scatter vertex;
            V p;
            // the reconnection vertex (laneHere: every lane's arrival direction there, cm->mem->lw): a collision in the
            // water or an opaque surface; an escape or a transmissive surface keeps the hero alone (the old collapse).
            // It is resolved at ONE place below the branches (the validation rays inside are trace call sites); emission
            // of the vertex itself waits for it (reconEmit).
            bool laneHere=false, reconHere=false;
            int preOpaque=-1;
            V reconNs=gray(0.f), reconEmit=gray(0.f);
            auto collapse=[&]() { s.flags&=~PATH_RECON; s.beta=bandOnly(s.beta,0)*cm->mem->rs.heroIn; terminateSecondary(s.w); };
            if(s.depth==0) s.travel+=ff.medium?ff.t:fmaxf(h.t,0.f);
            if(ff.medium) {
                p=s.o+s.d*ff.t;
                if(reconOn && (s.flags&PATH_RECON)) reconHere=true;
                vertex.medium=true; vertex.wo=-s.d;
                vertex.g=ff.fog?OFF.fogAnisotropy:ms.g;
                vertex.cell=guideFind(p);
                s.flags&=~PATH_SPECULAR;
            } else {
                if(!hit) {
                    if(reconOn && (s.flags&PATH_RECON)) collapse();
                    // escape: sky and sun, each weighted against its light-sampling strategy. From inside a medium
                    // (water beyond the traced geometry) neither light can be sampled (NEE skips them there), so
                    // these paths keep weight 1.
                    const bool bent=s.flags&PATH_BENT, first=(s.flags&PATH_CAMERA) && s.depth==0;
                    const bool sampled=!first && !bent && !s.media.current;
                    V sky=skyRadiance(s.d);
                    float wSky=1.f, wSun=1.f;
                    if(sampled && lights.env) wSky=misWeight(s.prevCount*s.prevPdf,nl*lights.pEnv*envPdf(s.d));
                    if(sampled && lights.sun) wSun=misWeight(s.prevCount*s.prevPdf,nl*lights.pSun/key.solid);
                    if(bsdfOnly) wSky=wSun=1.f;
                    if(lightOnly && sampled) wSky=wSun=0.f;
                    if(causticOwned && bent && s.depth>0) {        // the photon estimators' paths (NoPtMerge)
                        if(((s.flags&PATH_SURF) && !(OFF.ptcOff&4)) || ((s.flags&PATH_MSTRAIGHT) && !(OFF.ptcOff&2)) || (s.flags&PATH_MVOL)) wSun=0.f;
                        else if((s.flags&PATH_MCAM) && !(OFF.ptcOff&1)) wSun=cm->sunWeight(s.o,s.d,s.vcDVC);
                    }
                    // owned by mneeSun() exactly when it leaves through the manifold plane inside its disc
                    if((s.flags&PATH_MNEE) && (s.flags&PATH_REFRACT1) && mneeOwns(s.mnee,s.exit) && !keepOwned) wSun=0.f;
                    // Each light is spectralised on its own before the MIS-weighted sum (the RGB->spectrum map is
                    // not linear, so S(a)+S(b) != S(a+b)); light sampling does the same per light.
                    SP Ls=unboundedSpectrum(OFF.rgbTable,(params.flags&SUN_ONLY)&&!first?gray(0.f):sky,s.w)*wSky;
                    if(!s.media.current) Ls=Ls+unboundedSpectrum(OFF.rgbTable,keyRadiance(key,s.d),s.w)*wSun;
                    addSpectrum(s.beta*Ls,s.w);
                    break;
                }
                Surface sf=unpack(h,s.o,s.d);
                const bool front=dot3(s.d,sf.ng)<0.f;
                if(reconOn && (s.flags&PATH_RECON)) {
                    // the opaque choice first: it decides whether this is the reconnection vertex
                    preOpaque=(!transmissive(sf.material) || (sf.coverage>0.f && random01(seed)<sf.coverage))?1:0;
                    if(preOpaque) { reconHere=true; reconNs=sf.ns*(dot3(s.d,sf.ng)<=0.f?1.f:-1.f); }
                    else collapse();
                }
                if(kind(sf.material)==5 && front) {
                    float wE=1.f;
                    if(s.depth>0 && !(s.flags&PATH_BENT) && lights.emitters) {
                        const int index=emitterIndexOf(sf.instance,sf.quad);
                        if(index>=0) {
                            const V span=sf.point-s.prevPos;
                            const float d2=dot3(span,span), cosL=fabsf(dot3(s.d,sf.ng));
                            const Emitter& e=params.emitters[index];
                            const float pa=emitterChoice(s.prevCell,index)/fmaxf(e.corner.w,1e-12f);
                            // from a free-flight vertex of a segment with equiangular lamp sampling: its density too
                            float eqRel=0.f;
                            if((s.flags&PATH_EQUI) && eqPd>0.f) {
                                const float t=dot3(s.prevPos-eqCam.o,eqCam.d);
                                const float pe=equiPdf(equiSetup(eqCam.o,eqCam.d,sf.point,eqCam.a,eqCam.b),t);
                                eqRel=pe*eqCam.q*emitterChoice(eqCam.cell,index)/fmaxf(e.corner.w,1e-12f)*d2/fmaxf(cosL,1e-6f)/eqPd;
                            }
                            wE=misWeight3(s.prevCount*s.prevPdf,nl*lights.pEmitters*pa*d2/fmaxf(cosL,1e-6f),eqRel);
                        }
                        if(bsdfOnly) wE=1.f;
                        if(lightOnly) wE=0.f;
                    }
                    if(causticOwned && (s.flags&PATH_BENT) && s.depth>0) {   // the photon estimators' paths (NoPtMerge)
                        if(((s.flags&PATH_SURF) && !(OFF.ptcOff&4)) || ((s.flags&PATH_MSTRAIGHT) && !(OFF.ptcOff&2)) || (s.flags&PATH_MVOL)) wE=0.f;
                        else if((s.flags&PATH_MCAM) && !(OFF.ptcOff&1)) wE=cm->emitterWeight(emitterIndexOf(sf.instance,sf.quad),fabsf(dot3(s.d,sf.ng)),s.vcDVC);
                    }
                    if(reconHere) reconEmit=sf.emission*wE;   // with the lanes' weights after the reconnection below
                    else addSpectrum(s.beta*unboundedSpectrum(OFF.rgbTable,sf.emission*wE,s.w),s.w);
                }
                if(s.flags&PATH_LAST) break;
                const bool opaque=preOpaque>=0?preOpaque==1:(!transmissive(sf.material) || (sf.coverage>0.f && random01(seed)<sf.coverage));
                if(!opaque) {
                    if(thinFilm(sf.material)) {
                        if(random01(seed)<filmInterface(s.d,sf.ng).fresnel) { s.d=s.d-sf.ng*(2.f*dot3(s.d,sf.ng)); s.flags|=PATH_BENT; s.flags&=~(PATH_MNEE|PATH_REFRACT1); }
                        else {
                            s.beta=s.beta*albedoSpectrum(OFF.rgbTable,sf.albedo,s.w);
                            if(!(s.flags&PATH_REFRACT1)) s.flags&=~PATH_MNEE;   // a film under water: not a manifold path
                        }
                    } else {
                        Boundary b=boundary(s.media,sf.material,front,sf.contact);
                        // Fresnel per wavelength for the reflection weights; the hero (or the branch's own wavelength)
                        // decides; the normal is chosen reciprocally (interfaceSpectralN).
                        InterfaceSide side;
                        Interface f=interfaceSpectralN(s.d,sf.ng,sf.point,sf.material,b,laneWavelength(s.w,s.band),params.camera[C_TIME],side);
                        const bool disp=dispersive(b.from,b.to) && !(OFF.dispDiag&1) &&
                                        !((OFF.dispDiag&4) && !(s.depth==0 && !(s.flags&PATH_BENT) && b.next.current && !s.media.current)) &&
                                        !((OFF.dispDiag&8) && s.depth==0);
                        const bool packet=s.band==0 && !singleWavelength(s.w);     // four wavelengths still together
                        // VCM dVC through a specular vertex (caustic MIS of PT tiles): x |cos out| / |cos in| (geometric
                        // normal), for reflection AND refraction - with wave normals a reflection changes the angle too
                        auto dvc=[&](PathState& t,V out) {
                            if(!(t.flags&PATH_MCAM)) return;
                            const float cin=fabsf(dot3(sf.ng,s.d)), cout=fabsf(dot3(sf.ng,out));
                            t.vcDVC*=cin>1e-6f?cout/cin:0.f;
                        };
                        if(random01(seed)<f.fresnel) {
                            if(!side.rOk) break;                  // absorbed: the reverse would not make this choice
                            if(disp && packet)
                                #pragma unroll
                                for(int i=1;i<NW;++i) {
                                    bool ok;
                                    const Interface fi=interfaceOnNormal(s.d,sf.ng,b,s.w.l[i],side,ok);
                                    s.beta.v[i]*=fi.fresnel/fmaxf(f.fresnel,1e-6f);
                                }
                            dvc(s,f.reflected);
                            s.d=f.reflected;
                            s.flags&=~(PATH_MNEE|PATH_REFRACT1);   // a reflection: not a manifold path
                        } else {
                            if(!side.tOk) break;
                            // manifold ownership of a refraction out through the water surface (same for every branch)
                            const bool refract1=(s.flags&PATH_MNEE) && !(s.flags&PATH_REFRACT1) && kind(sf.material)==3 && kind(b.from)==3 && !b.to && fabsf(sf.ng.y)>.92f;
                            V outDir=f.refracted; float outEta=f.eta;
                            if(disp && packet) {
                                if(OFF.waveSplit==1 && s.depth==0 && b.next.current) {
                                    // The camera's first chain ENTERING a medium (a pool seen from above, a window): the hero
                                    // wavelength alone, x NW. Splitting here made every pixel behind the surface four full
                                    // paths - each merging against the photon map - and cost more than its colour noise (equal
                                    // time, pool from above: relMSE x1.6); a random wavelength instead of the hero lost the
                                    // iterations' golden-ratio stratification of the hero (x1.3). The hero's photons are the
                                    // lane-1 chain of the split light paths. Light paths, the way out of a medium (sky and sun
                                    // glints seen from under water) and deeper vertices keep splitting. (The collapse is the
                                    // pdf form, terminateSecondary, as for light paths, so a merge or connection of two
                                    // collapsed ends compensates once - bidir::combined.)
                                    // With the reconnection (recon.cuh) the camera's first hit, water seen from air, keeps
                                    // all four wavelengths up to its next scattering vertex, where the other wavelengths are
                                    // reconnected to the hero's vertex (or the path collapses there after all). The segment
                                    // in between runs with a grey throughput: its free flight samples the uniform four-lane
                                    // mixture, the same for every hero choice.
                                    if(reconOn && events==0 && !s.media.current && kind(sf.material)==3 && !(s.flags&PATH_BENT)) {
                                        ReconStart& rs=cm->mem->rs; rs.s0=sf.point; rs.face=sideFace(s.d,sf.ng); rs.material=sf.material; rs.b=b;
                                        rs.heroIn=s.beta.v[0]*outEta*outEta;
                                        s.beta=sp(1.f/(outEta*outEta));     // x eta^2 below: grey 1
                                        s.flags|=PATH_RECON;
                                    } else terminateSecondary(s.w);
                                } else if(OFF.waveSplit && top+NW-1<=OFFLINE_STACK) {
                                    const int go=min(NW-1,int(random01(seed)*NW));   // the branch that goes on after its next vertex
                                    // wavelength splitting: the other wavelengths continue as branches of their own
                                    #pragma unroll
                                    for(int i=1;i<NW;++i) {
                                        bool ok;
                                        const Interface fi=interfaceOnNormal(s.d,sf.ng,b,s.w.l[i],side,ok);
                                        if(!ok) continue;                  // total reflection (or absorbed) for this wavelength
                                        PathState t=s;
                                        t.band=i+1; t.trailMark=trailN; t.fresh=i==go?2:1; t.crn=seed;
                                        t.beta=bandOnly(s.beta,i)*((1.f-fi.fresnel)/fmaxf(1.f-f.fresnel,1e-6f)*fi.eta*fi.eta);
                                        dvc(t,fi.refracted);
                                        t.d=fi.refracted; t.media=b.next;
                                        if(refract1) { t.flags|=PATH_REFRACT1; t.exit=sf.point; } else t.flags&=~(PATH_MNEE|PATH_REFRACT1);
                                        t.flags|=PATH_BENT;
                                        t.o=offsetPoint(sf.point,sf.ng,t.d);
                                        if(!spZero(t.beta)) stack[top++]=t;
                                    }
                                    s.band=1; s.beta=bandOnly(s.beta,0); s.fresh=go==0?2:1;
                                } else terminateSecondary(s.w);
                            }
                            dvc(s,outDir);
                            s.d=outDir; s.media=b.next;
                            s.beta=s.beta*(outEta*outEta);       // radiance across the interface
                            if(refract1) { s.flags|=PATH_REFRACT1; s.exit=sf.point; }
                            else s.flags&=~(PATH_MNEE|PATH_REFRACT1);
                        }
                        s.flags|=PATH_BENT;
                    }
                    s.o=offsetPoint(sf.point,sf.ng,s.d);
                    if(events>256) { if(random01(seed)>.9f) break; s.beta=s.beta*(1.f/.9f); }
                    continue;
                }
                p=sf.point;
                vertex.medium=false; vertex.wo=-s.d; vertex.bsdf=makeBsdf(sf,vertex.wo); vertex.cell=guideFind(p);
                if(aov && (s.flags&PATH_SPECULAR) && !aov->valid) {
                    const Bsdf& m=vertex.bsdf;
                    const float rough=sqrtf(m.alpha);
                    aov->specular=specularAlbedo(m.f0,rough,fabsf(dot3(m.ns,vertex.wo)));
                    aov->albedo=m.diffuse+aov->specular; aov->roughness=rough;
                    aov->normal=m.ns; aov->position=sf.point; aov->valid=true;
                }
                if(vertex.bsdf.alpha>.0025f) s.flags&=~PATH_SPECULAR;
            }
            if(reconHere) {
                s.flags&=~PATH_RECON;
                reconStat(0);
                ReconMem& m=*cm->mem;
                SP lb;
                if(!(OFF.reconnect&64) &&               // diagnostics: 64 never reconnect, 128 resolve and drop the lanes
                   reconResolve(tracer,*cm,m,o,p,vertex.medium,vertex.medium?gray(0.f):vertex.bsdf.ng,s.media.current,s.w,lb) && !(OFF.reconnect&128)) {
                    s.beta=lb; reconLanes=true; laneHere=true; m.lw.nsRaw=reconNs; reconStat(1);
                    if(!vertex.medium) { m.lw.d=albedoSpectrum(OFF.rgbTable,vertex.bsdf.diffuse,s.w); m.lw.f=albedoSpectrum(OFF.rgbTable,vertex.bsdf.f0,s.w); }
                } else collapse();
                if(maximum(reconEmit)>0.f) addSpectrum(s.beta*unboundedSpectrum(OFF.rgbTable,reconEmit,s.w),s.w);
            }
            if(OFF.guideTrain && OFF.ptTrainLight) guideRecord(p,vertex.wo,guideWeight(s.beta),s.depth>0 || (s.flags&PATH_BENT)?GUIDE_IMPORTON:GUIDE_IMPORTANCE);   // importons (see bdpt.cuh)
            // merging vertices of path-traced tiles: their importance (cell totals only, no directions) steers the sun
            // disc's photons to where these tiles merge them, as the bidirectional tiles' camera vertices do
            // (relMSE weight 1 / tile brightness: photons go where the relative error is high)
            else if(OFF.guideTrain && causticOwned) guideRecord(p,vertex.wo,guideWeight(s.beta)*relWeight,GUIDE_IMPORTANCE);
            // ---- manifold support of this vertex (deterministic: shared by its light samples and continuations)
            const V ng=vertex.medium?gray(0.f):vertex.bsdf.ng;
            MneePlane plane{0.f,0.f,0.f,0.f};
            // water vertices no photon connection reaches (behind a specular event, or straight after a medium vertex)
            // (water seen straight by the camera stays with light tracing + MIS: merging there too was tried - all tiles
            // went path-traced and the estimated relMSE of an under-water view rose .22 -> .31, the speckles stayed)
            const bool volOwned=causticOwned && vertex.medium && OFF.mediumHead && kind(s.media.current)==3 && !(OFF.ptcOff&8) &&
                                ((s.flags&PATH_BENT) || (s.depth>0 && !(s.flags&PATH_SURF)));
            if(causticOwned) {                  // pure caustic photons: merged at surfaces and in water, connected to
                V photons=gray(0.f);
                // pixel footprint at the camera's first scattering vertex (two pixels wide; 0 deeper: the set radius)
                const float foot=s.depth==0?s.travel*(4.f*params.camera[12]/float(params.height)):0.f;
                // a wavelength branch that ends at this vertex (fresh 1): merging alone (weight 1) estimates the light of
                // photons that scattered once after their caustic chain - no medium-photon connections and their
                // visibility rays for it (they cost a branch ~40% of a whole path)
                const bool alone=OFF.laneCheap && s.fresh==1;
                // (reconnected samples: per-lane BSDF at the reconnection vertex, results into the lane accumulators)
                const LaneWo* lwp=laneHere?&cm->mem->lw:nullptr;
                SP* lanes=reconLanes?&cm->mem->acc:nullptr;
                if(!vertex.medium && !(OFF.ptcOff&4)) photons=photons+cm->merge(p,vertex,s.beta,s.w,s.depth,foot,alone,lwp,lanes);
                if(!(OFF.ptcOff&2) && !alone) photons=photons+cm->connect(tracer,p,vertex,s.beta,s.w,s.media,seed,foot,lwp,lanes);
                if(volOwned) photons=photons+cm->mergeVolume(p,vertex,s.beta,s.w,s.media,lwp,lanes);
                if(reconLanes) reconLum+=luminance(photons); else rgb=rgb+photons;
                cm->note(photons);
            }
            // (with the caustic estimators the sun through the water belongs to them: no manifold sampling then)
            const bool manifold=OFF.manifold && !bsdfOnly && !causticOwned && kind(s.media.current)==3 &&
                                mneePlane(tracer,p,vertex.medium,ng,key,spectralIndex(3u,s.w.l[0]),plane);
            // ---- light sampling (nl samples, one strategy each)
            const int cell=lightCellOf(p);
            const float splitHere=(s.depth<OFF.splitDepth)?float(max(1,OFF.bsdfSplits)):1.f;
            for(int k=0;k<(bsdfOnly?0:nl);++k) {
                const float u=random01(seed);
                if(!OFF.strict && OFF.clampRadiance==-8.f && !(lights.sun && u<lights.pSun)) continue;   // diagnostics: sun only
                if(!OFF.strict && OFF.clampRadiance==-9.f && (lights.sun && u<lights.pSun)) continue;    // diagnostics: no sun
                V wi, Le; float pdfLight=0.f, limit=RAY_INFINITE, eqRel=0.f;
                V origin=p, shadowDir=gray(0.f);
                if(lights.sun && u<lights.pSun) {
                    if(s.media.current) {
                        // Straight from a medium the sun is unreachable; under water, manifold sampling finds the
                        // refracted connection (these paths are then not counted by BSDF sampling, see PATH_MNEE).
                        if(manifold && !dropMnee) {
                            const SP c=mneeSun(tracer,p,vertex,ng,s.w,key,seed,s.media.current,plane);
                            if(!spZero(c)) addSpectrum(s.beta*c*(1.f/(nl*lights.pSun)),s.w);
                        }
                        continue;
                    }
                    wi=sampleKeyCone(key,seed); Le=keyRadianceSampled(key,wi); pdfLight=lights.pSun/key.solid;
                } else if(lights.env && u<lights.pSun+lights.pEnv) {
                    float pdf;
                    if(!sampleEnv(seed,wi,Le,pdf)) continue;
                    pdfLight=lights.pEnv*pdf;
                    if(s.media.current) continue;
                } else if(lights.emitters) {
                    // local grid or global CDF, then a uniform point on the face's two triangles
                    int index=-1;
                    const bool local=cellHasLights(cell);
                    if(local && random01(seed)<.5f) {
                        const LightSlot* slots=params.lightCells+cell*LIGHT_SLOTS;
                        const float r=random01(seed);
                        int j=0;
                        while(j<LIGHT_SLOTS-1 && slots[j+1].index!=0xffffffffu && slots[j].cdf<=r) ++j;
                        index=int(slots[j].index);
                    } else {
                        index=min(params.emitterCount-1,upperBound(OFF.emitterCdf,params.emitterCount,random01(seed)));
                    }
                    if(index<0) continue;
                    const Emitter& e=params.emitters[index];
                    V target,targetN; float tu,tv;
                    emitterPoint(e,random01(seed),random01(seed),random01(seed),target,tu,tv,targetN);
                    V delta=target-p; const float d2=dot3(delta,delta);
                    if(d2<1e-8f) continue;
                    const float dist=sqrtf(d2);
                    wi=delta*(1.f/dist);
                    const float cosL=-dot3(targetN,wi);
                    if(cosL<=0.f) continue;
                    Le=emitterRadiance(e,tu,tv);
                    pdfLight=lights.pEmitters*emitterChoice(cell,index)/fmaxf(e.corner.w,1e-12f)*d2/cosL;
                    // The shadow segment runs between the offset end points themselves: along wi with this
                    // length it would overshoot onto the lamp at grazing angles (lost light).
                    origin=vertex.medium?p:offsetPoint(p,ng,wi);
                    const V segment=offsetPoint(target,targetN,-wi)-origin;
                    limit=sqrtf(dot3(segment,segment));
                    if(!(limit>1e-6f)) continue;
                    shadowDir=segment*(1.f/limit);
                    // a free-flight vertex on a segment that also sampled lamps equiangularly: that strategy's density
                    // of this (vertex, lamp point), relative to the free-flight density of the vertex
                    if(vertex.medium && seg.q>0.f && pdFlight>0.f) {
                        const float pe=equiPdf(equiSetup(seg.o,seg.d,target,seg.a,seg.b),ff.t);
                        eqRel=pe*seg.q*emitterChoice(seg.cell,index)/fmaxf(e.corner.w,1e-12f)*d2/cosL/pdFlight;
                    }
                } else continue;
                if(!(pdfLight>0.f) || maximum(Le)<=0.f) continue;
                if(!vertex.medium && limit>=RAY_INFINITE) origin=offsetPoint(p,ng,wi);
                const SpecEval e=laneHere?evalLanes(vertex,cm->mem->lw,wi,s.w):evalScatterSpectral(vertex,wi,s.w);
                if(spMax(e.value)<=0.f) continue;
                const float w=lightOnly?1.f:misWeight3(nl*pdfLight,splitHere*guideMix(e.pdf,vertex,wi,true),eqRel);
                const SP Tr=shadowSpectral(tracer,origin,limit<RAY_INFINITE?shadowDir:wi,limit,s.media,s.w,seed);
                if(spZero(Tr)) continue;
                const SP L=unboundedSpectrum(OFF.rgbTable,Le,s.w);
                addSpectrum(s.beta*e.value*L*Tr*(w/(nl*pdfLight)),s.w);
            }
            // ---- continuation: splitting x roulette, realised by stochastic rounding (unbiased)
            ++s.depth;
            if(OFF.maxDepth>0 && s.depth>=OFF.maxDepth) s.flags|=PATH_LAST;
            // wavelength branches: evaluated at this vertex (light sampling, merging above), then only the chosen one
            // goes on, x NW (unbiased: each one with probability 1/NW)
            if(s.fresh) { const bool goOn=s.fresh==2; s.fresh=0; if(!goOn) break; s.beta=s.beta*float(NW); }
            float q=splitHere;
            if(s.depth>=OFF.rrDepth) q*=fminf(1.f,spMax(s.beta));
            q=fminf(q,float(1+min(budget,OFFLINE_STACK-top)));
            int n=int(q); if(random01(seed)<q-n) ++n;
            if(n<=0 || !(q>0.f)) break;
            if(train) distribute();             // light found at this vertex belongs to the earlier vertices' directions
            const PathState base=s;
            bool continued=false;
            for(int b=0;b<n;++b) {
                PathState next=base;
                V wi; float pdf;
                SP fspec;
                // Adaptive: defensive mixture with the radiance guide (guide.cuh); a = 1 without guiding
                const float a=guideMixture(vertex,true);
                const bool guided=a<1.f && random01(seed)>=a;
                if(vertex.medium) {
                    if(guided) { SeedRng gr{seed}; guideSample(vertex,true,gr,wi); }
                    else wi=sampleHenyeyGreenstein(base.d,vertex.g,seed);
                    const float ph=henyeyGreenstein(dot3(base.d,wi),vertex.g);
                    pdf=guideMix(ph,vertex,wi,true);
                    if(!(pdf>0.f)) continue;
                    fspec=laneHere?evalLanes(vertex,cm->mem->lw,wi,base.w).value*(1.f/pdf):sp(ph/pdf);
                } else {
                    if(guided) { SeedRng gr{seed}; guideSample(vertex,true,gr,wi); }
                    else if(!sampleBsdf(vertex.bsdf,vertex.wo,seed,wi)) continue;
                    const SpecEval e=laneHere?evalLanes(vertex,cm->mem->lw,wi,base.w):evalScatterSpectral(vertex,wi,base.w);
                    pdf=guideMix(e.pdf,vertex,wi,true);
                    if(!(pdf>0.f) || spMax(e.value)<=0.f) continue;
                    fspec=e.value*(1.f/pdf);
                }
                next.beta=base.beta*fspec*(1.f/q);
                next.d=wi; next.o=vertex.medium?p:offsetPoint(p,ng,wi);
                next.prevPos=p; next.prevPdf=pdf; next.prevCount=splitHere; next.prevCell=cell;
                next.flags&=~(PATH_BENT|PATH_MNEE|PATH_REFRACT1|PATH_SURF|PATH_MSTRAIGHT|PATH_MCAM|PATH_MVOL|PATH_EQUI);
                if(vertex.medium && seg.q>0.f && pdFlight>0.f) { next.flags|=PATH_EQUI; eqPd=pdFlight; }
                if(!vertex.medium) next.flags|=PATH_SURF;
                else if(volOwned || beam) next.flags|=PATH_MVOL; // already integrated, even when the beam found no photons
                else if(!(base.flags&PATH_BENT)) {             // a medium vertex reached without a specular event ...
                    if(base.depth==1) {                        // ... straight from the camera: MIS with light tracing
                        // VCM camera quantities: dVCM = N d^2 / pixelPdfW at the vertex, dVC = dVCM / pdf after it
                        const V rel=p-o; const float d2c=dot3(rel,rel);
                        const float cf=dot3(read3(params.camera+3),d), plane=params.height/(2.f*params.camera[12]);
                        const float pixelPdfW=cf>0.f?(plane/cf)*(plane/cf)/cf:0.f;
                        next.vcDVC=pixelPdfW>0.f?float(OFF.lightPaths)*d2c/(pixelPdfW*pdf):0.f;
                        next.flags|=PATH_MCAM;
                    } else if(base.flags&PATH_SURF) next.flags|=PATH_MSTRAIGHT;   // ... straight from a SURFACE vertex
                    // (from another medium vertex the path tracer keeps it: a weight-1 point-to-point connection between two
                    // medium points has infinite variance, 1/d^2 as they meet, and no merging partner exists in a volume;
                    // in a user scene it made the noise rise with time: single samples 3x a pixel's whole sum, all over the water)
                }
                // ownership only where mneeSun can produce the path (see mneePlane / mneeOwns)
                if(manifold) { next.flags|=PATH_MNEE; next.mnee=plane; }
                if(!continued && train && trailN<8) {
                    const float bw=guideWeight(next.beta);
                    if(bw>1e-8f) trail[trailN++]={p,wi,bw,pdf,0.f,(OFF.guideSecondMoment==2?1.f:guideWeight(base.beta))*relWeight};
                }
                if(!continued) { s=next; continued=true; }
                else if(top<OFFLINE_STACK && budget>0) { stack[top++]=next; --budget; }
            }
            if(!continued) break;
        }
    }
    if(train) { distribute(); recordTrail(0); }
    if(reconLanes) cm->recOn=1;
    return rgb;
}
