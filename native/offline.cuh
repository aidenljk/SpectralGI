#pragma once
// Offline integrators shared by the GPU (OptiX raygen in offline.cu) and the CPU workers (offline.cpp,
// Embree). Tracing goes through a Tracer: `Hit closest(V o,V d,float tmax,bool look,bool sort) const` (alpha cutouts already
// resolved like the real-time any-hit program).
//
// Spectral path tracing with multiple importance sampling, unbiased with respect to the scene model when
// OfflineParams.strict is set:
//  - 4 wavelengths per path (balanced packets); the daylight model supplies spectra directly. RGB assets are upsampled
//    (sigmoid spectra, illuminant E white); dispersion of glass (BK7) and optionally water terminates the
//    secondary wavelengths at a refraction;
//  - lights: sun/moon cone, sky (tabulated pdf, exact radiance), every emitter face (local grid mixed with a
//    global power CDF, so every face has p > 0), combined with BSDF sampling by the power heuristic with
//    sample counts; light reached through a dielectric is owned by BSDF paths (weight 1), shadow rays stop
//    at dielectrics and pass thin films;
//  - participating media: water (measured pure-water absorption, biome tint, scattering), glass/ice
//    absorption, air haze (spectral), height fog (grey, analytic optical depth) and local spray;
//  - termination by Russian roulette only (maxDepth 0); with maxDepth > 0 the estimate is of the truncated
//    path space and a terminal BSDF segment still collects emission at the last vertex;
//  - branched path tracing: at every vertex up to splitDepth the BSDF is sampled bsdfSplits times; the
//    expected branch count q (splits x roulette survival) is realised by stochastic rounding, each branch
//    weighted 1/q (unbiased), and limited by a per-sample branch budget and the explicit stack size.
#include "scene.cuh"
#include "cloud_path.cuh"
#include "spectrum.cuh"

#ifndef OFF
#define OFF (*params.offline)
#endif
SG Wavelengths pathWavelengths(float u) {
    const auto& g=params.shaders;
    if(graphics::active(g,graphics::Wavelength) && g.offset[graphics::Wavelength])
        return weightedPacket(u,g.words+g.offset[graphics::Wavelength]);
    return OFF.stratified?sampleWavelengths(u):balancedPacket(u);
}
#include "guide.cuh"

#include "transport/radiance.cuh"
#include "transport/material.cuh"
#include "transport/media.cuh"
#include "transport/direct_sampling.cuh"
#include "transport/film.cuh"
#include "transport/detector.h"

// first surface behind the camera's specular chain: albedo = diffuse + specular albedo (OIDN / OptiX guides), the
// specular part and roughness separately for Ray Reconstruction
struct OfflineAov { V albedo, normal, position; bool valid; V specular; float roughness; };
#include "sun_manifold.cuh"
struct PathState {
#ifdef SG_AUDIT_PATH
    struct History {
        unsigned long long chain;
        V direction;
        float mixture, proposal, factor, spread, distance;
        unsigned image, beam;
    } audit;
#endif
    V o,d; SP beta; Wavelengths w; Media media;
    V prevPos; float prevPdf, prevCount; int prevCell, depth;
    unsigned flags;       // 1 bent since the last vertex (light sampling cannot produce it), 2 camera path,
                          // 4 last segment (collect only), 8 delta since the camera (AOV not yet taken)
    waterSun::Path mnee;  // reverse density of the deterministic underwater connection
    float vcDVC;          // with PATH_MCAM: the VCM camera-path quantity dVC carried from that medium vertex (caustic MIS)
    int band;             // 0: all wavelengths of the packet; 1..NW: a single-wavelength branch (wavelength splitting)
    int fresh;            // after a split, at the next scattering vertex: 1 stop there, 2 the one branch going on (x NW)
    int trailMark;        // guide training: trail entries this branch shares with the path it split from
    float travel;         // camera path, before its first scattering vertex: distance travelled (pixel footprint)
    unsigned crn;         // a wavelength branch: the random state its split left (common random numbers, bdpt.cuh rngSave)
};
constexpr unsigned PATH_BENT=1u, PATH_CAMERA=2u, PATH_LAST=4u, PATH_SPECULAR=8u;
// One manifold strategy was available (16) and the path left the selected
// plane with exactly one refraction (32). Re-evaluate the same root at the sun.
constexpr unsigned PATH_MNEE=16u, PATH_REFRACT1=32u;
// The last non-delta vertex (where this segment chain was sampled) was a surface, not a medium (caustic ownership);
// MSTRAIGHT: it was a medium vertex reached by a straight segment from a SURFACE vertex; MCAM: a medium vertex seen
// straight by the camera.
constexpr unsigned PATH_SURF=64u, PATH_MSTRAIGHT=128u, PATH_MCAM=256u;
// MVOL: the last non-delta vertex was in water. A beam or point gather already estimated its caustic light.
constexpr unsigned PATH_MVOL=512u;
// EQUI: the last vertex was the free-flight vertex of the camera segment, which also sampled a lamp equiangularly.
constexpr unsigned PATH_EQUI=1024u;
// RECON: the camera ray refracted dispersively into water; its next scattering vertex reconnects the other wavelengths
// (recon.cuh) or, failing that, the path collapses to the hero there.
constexpr unsigned PATH_RECON=2048u;
// Deferred reflection at the very first interface. It retains the
// original film point even if the transmitted path was reconnected.
constexpr unsigned PATH_GLINT=4096u;
// The previous hit was the first water surface and this pixel has
// extra reflection probes. A second hit cancels it, even a thin film.
constexpr unsigned PATH_WATER_IMAGE=8192u;
// Two bits remain in a compact deferred branch. Only an unscattered
// internal glass return may set these. Even a closed mirror box forks
// at most twice before going back to ordinary Fresnel roulette.
constexpr unsigned PATH_WINDOW_RETURN=16384u, PATH_WINDOW_END=32768u;

// The caller knows the incident medium is air. Water meshes can carry
// both windings on the same plane. Either intersection denotes the same
// boundary, including at an oblique view where the winning triangle can
// change on every sample. Use the face seen by the ray, as in the BSDF.
SG bool waterImage(const Surface& sf,V d) {
    return kind(sf.material)==3 && !sf.contact && sideFace(d,sf.ng).y>.5f &&
           sf.coverage<=0.f && !sampledBoundary(sf);
}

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
//  - y a water vertex behind a specular event or straight after another medium vertex: the beam owns the
//    whole segment. During wavelength reconnection only the resolved vertex has valid throughput. Keep
//    the 3D kernel there (PtCaustics::mergeVolume, radius shrinking ~ i^((alpha-1)/3)), weight 1.
//  - other medium vertices in those positions (haze, fog): the path tracer keeps them.
// All other paths keep the path tracer's BSDF / light-sampling MIS. Every path has exactly one last non-delta vertex,
// so the techniques partition the paths: no double counting, nothing left out. rel: 1 / reference brightness of the
// pixel's tile (relMSE weight of the guide training).
// Camera-chain wavelength reconnection (recon.cuh): where it starts, what one sample hands to the splatting raygen,
// and the per-lane arrival directions at the reconnection vertex.
#include "transport/recon_domain.h"
struct ReconStart {
    V s0,face;
    unsigned material;
    Boundary b;
    float heroIn,clearArea;
    bool split;
    reconDomain::Facet entrance;
};
// Arrival direction of every lane at the reconnection vertex (BSDF / phase evaluated per lane there) and the surface's
// shading normal before the ns -> ng fallback (applied per lane, as makeBsdf does for one direction).
struct LaneWo { V wo[NW]; V nsRaw; SP d, f; };      // d, f: the surface's diffuse / f0 reflectance spectra
// One sample's reconnection state: start, lanes' directions, lane accumulators (radiance / wavelength pdf per lane:
// spectrumToRgb without the CIE weights), the lanes' film points and wavelengths. It lives in MEMORY (a local array the
// caller indexes at run time), not in registers: values live across optixTrace are saved and restored at every trace,
// and ~45 of them made every path-traced sample 1.8x slower even when no sample reconnected.
struct ReconMem {
    ReconStart rs; LaneWo lw; SP acc; float px[NW], py[NW], l[NW];
    reconDomain::Facet endpoint;
    V sk[NW], x1; float dens[NW], Zp; int medium;     // roots, vertex, MIS densities for reconValidate (recon.cuh)
    float qHero;                    // film density at the hero's film point: the path carries beta x qHero (recon.cuh)
};
struct NoPtMerge {
    bool active=false; float rel=1.f;
    void firstSurface(Hit,unsigned) const {}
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
    V beam(V,V,float,const SP&,const MediumSpec&,const Wavelengths&,unsigned) const { return gray(0.f); }
};
#include "transport/branches.cuh"

#include "transport/camera_air.cuh"
#include "resampling.cuh"
#include "transport/lighting.cuh"
#include "water_segment.cuh"

// The same rule determines the camera proposal at each reverse
// wavelength root in reconResolve. At the first interface the branch
// stack is empty. No later split can change that proposal.
SG bool cameraGlint(const Interface& f,const Boundary& b,const KeyLight& key) {
    return !b.from && !(OFF.ptcOff&64) && f.fresnel>0.f && f.fresnel<1.f && inKeyCone(key,f.reflected);
}
#include "recon.cuh"
#include "water_guide.cuh"
#include "transport/water_candidates.cuh"
#include "transport/manifold.cuh"
#include "transport/dielectric.cuh"

#include "transport/path_audit.cuh"

// One camera sample: RGB estimate of the radiance arriving along (o, d).
// Only the independent CPU walk and the optional GPU manifold program
// carry the reverse connection. A guide-only launch shares the initial
// camera, volume and dielectric choices but never estimates radiance.
template<bool AllowManifold=false,bool Guides=false,class T,class CM=NoPtMerge>
SG V offlineSample(const T& tracer,V o,V d,Media media,unsigned& seed,OfflineAov* aov,
                   const detector::Sampler* net=nullptr,const CM* cm=nullptr,bool externalDisk=false,bool externalWater=false) {
    const LightPick sceneLights=lightStrategies();
    const bool causticOwned=cm && cm->active;        // merging owns surface -> specular chain -> small light
    const int nl=max(1,OFF.lightSamples);
    const bool bsdfOnly=OFF.clampRadiance==-1.f, lightOnly=OFF.clampRadiance==-2.f || OFF.clampRadiance==-8.f || OFF.clampRadiance==-9.f;   // MIS checks
    // manifold diagnostics (non-strict only): -3 keeps full BSDF weights, -4 drops mneeSun
    const bool keepOwned=OFF.clampRadiance==-3.f, dropMnee=OFF.clampRadiance==-4.f;
    const KeyLight key=keyLight();
    PendingPaths pending;
    int budget=OFF.splitBudget;
#ifdef SPECTRALGI_PACKET
    const Wavelengths cameraPacket=tracer.packet(seed);
#else
    const Wavelengths cameraPacket=cm && cm->fixedWavelengths()?cm->wavelengths():pathWavelengths(net?net->get<detector::Wavelength>():random01(seed));
#endif
    {
        PathState first{};
        // the photons' wavelength packet when merging (one packet per iteration, offline.cu iterationWavelengths)
        first.o=o; first.d=d; first.beta=sp(1.f); first.w=cameraPacket; first.media=media;
        first.prevPos=o; first.prevPdf=0.f; first.prevCount=1.f; first.prevCell=-1; first.depth=0;
        first.flags=PATH_CAMERA|PATH_SPECULAR;
#ifdef SG_AUDIT_PATH
        first.audit.chain=1; // sentinel preserves leading diffuse bounces
#endif
        pending.begin(first);
    }
    V rgb=gray(0.f);
    // camera-chain wavelength reconnection (recon.cuh; Adaptive path-traced tiles): after it, every contribution of the
    // sample goes to the lanes' accumulators (cm->mem, splatted at each lane's film point by the caller), reconLum =
    // their luminance (guide training only)
    const bool reconOn=!params.waterMesh.instance && cm && cm->reconnect();
    bool reconLanes=false;
    float reconLum=0.f;
    auto addSpectrum=[&](const SP& x,const Wavelengths& w,const PathState& path,int source,float pdf=0.f,float mis=1.f) {
#ifdef SG_AUDIT_PATH
        pathAudit::report(filmRgb(x,w),source,net?net->i:OFF.pass,&path,laneWavelength(w,path.band),pdf,mis);
#else
        (void)path; (void)source; (void)pdf; (void)mis;
#endif
        if(reconLanes) { laneAdd(cm->mem->acc,x,w); reconLum+=luminance(filmRgb(x,w)); }
        else rgb=rgb+filmRgb(x,w);
    };
    EquiSeg eqCam{};
    bool camSegment=true;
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
    // Only the adaptive tile entry point owns a guide. Make this explicit
    // so the standalone walk does not spill the eight-entry training trail.
    const bool train=cm && OFF.guideTrain && OFF.guide && OFF.bsdfSplits<=1 && OFF.splitDepth<=0;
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
#if defined(SPECTRALGI_PACKET) && !defined(SG_TRANSMIT)
    pending.pool.tag=0;
    while(pending.pool.tag>0 || pending.top>0) {
        // Complete the pair before resuming a different lane. This also
        // keeps the random stream of the scalar launch identical to LIFO.
        const bool pool=pending.pool.tag>0;
        if(!pool) pending.pool.tag=0;
        PathState s=pool?pending.pool.resume(cameraPacket):pending.pop();
#else
    while(pending.top>0) {
        PathState s=pending.pop();
#endif
        if(s.flags&PATH_GLINT) {
            s.flags&=~PATH_GLINT;
            if(reconLanes) { cm->recOn=1; reconLanes=false; }
        }
        // Reflected and wavelength-split branches restart their event counter.
        // Only the root can spend these two interface coordinates.
        const bool original=s.depth==0 && !(s.flags&PATH_BENT);
        float windowCoin=-1.f;
        if(OFF.waveCrn && s.crn) { seed=s.crn; s.crn=0; }   // a wavelength branch: the same numbers as its siblings
        // a wavelength branch shares the trail up to its split; what the previous branch added after it is complete
        if(train && s.trailMark<trailN) { distribute(); recordTrail(s.trailMark); }
        for(int events=0;;++events) {
            // no deterministic event cap: very long chains end by compensated roulette (unbiased)
            if(events>=4096) { if(random01(seed)>=.95f) break; s.beta=s.beta*(1.f/.95f); }
            // Reorder just the interactive packet walk. Carrying the photo
            // branch stack through a reorder costs more than it saves.
            // The live camera already traced the first segment, with the correct entity
            // mask and primary radius. Reuse that hit, including its cutout decision.
            // The live sibling stack deliberately discards travel. A
            // wavelength or reflection popped at depth zero is still a
            // continuation, even though its local event counter restarted.
            const bool primary=events==0 && s.depth==0 && !(s.flags&PATH_BENT);
            Hit h=
#if defined(SPECTRALGI_PACKET) && !defined(SG_TRANSMIT)
                primary ? tracer.primary() :
#endif
                tracer.closest(s.o,s.d,offlineFar(),s.depth==0,SORT_SPECTRAL_HITS);   // camera chain looks (VIS_LOOK)
            const bool hit=h.t>=0.f;
            recoverIncident(s.media,h,s.o,s.d);
            // Only this geometric decision precedes even the first
            // wavelength-dependent free-flight or boundary event.
            if(primary && cm) cm->firstSurface(h,s.media.current);
            const MediumSpec ms=mediumSpectral(s.media.current,s.w);
            // Reuse the walk's primary hit, including its cutout decision
            // and incident medium. A light-only diagnostic gives NEE full weight.
            if(camSegment && !bsdfOnly && !lightOnly) {
                rgb=equiCamera(tracer,s.o,s.d,s.media,ms,s.w,sceneLights,nl,key,h,seed,eqCam);
#ifdef SG_AUDIT_PATH
                pathAudit::report(rgb,pathAudit::EquiAngular,OFF.pass,&s);
#endif
            }
            // Long beam, before sampling a collision. Null boundaries can split the
            // straight camera path into segments. beta already accounts for earlier ones.
            const bool waterPhotons=causticOwned && OFF.mediumHead && OFF.volumes &&
                                    kind(s.media.current)==3 && !(OFF.ptcOff&8);
            const auto waterEstimate=waterPhotons?waterBeam::estimate(s.depth==0,s.flags&PATH_BENT,
                s.flags&PATH_SURF,reconLanes || (s.flags&PATH_RECON),cameraWaterBeam(),!(OFF.ptcOff&32)):
                waterBeam::Other;
            const bool beam=waterEstimate==waterBeam::Segment;
            if (beam) {
                const V b=cm->beam(s.o,s.d,hit?h.t:openWaterEnd(s.o,s.d),s.beta,ms,s.w,seed);
#ifdef SG_AUDIT_PATH
                pathAudit::report(b,pathAudit::Beam,OFF.pass,&s,laneWavelength(s.w,s.band));
#endif
                rgb=rgb+b;
                cm->note(b);
            }
            const SP beta0=s.beta;                   // throughput before this segment (free-flight pdf)
            // The free-flight vertex and phase-sampled lamp hit also
            // need the camera segment's competing proposal density.
            const EquiSeg seg=camSegment?eqCam:EquiSeg{s.o,s.d,0.f,0.f,0.f,-1};
            camSegment=false;
            SeedRng sr{seed};
            const FreeFlight ff=freeFlight(ms,s.media.current,s.o,s.d,hit,h.t,s.beta,s.w,sr);
            // Front transfer precedes splitting or reconnection. In
            // live spectral mode the finish pass still owns the RGB cloud layer.
            if (primary && (hit || ff.medium))
                atmosphere::measure(s.d,ff.medium?ff.t:h.t,s.w,rgb,s.beta);
            // free-flight density of a medium vertex (MIS against the equiangular strategy of this segment)
            float pdFlight=0.f;
            if(ff.medium && seg.q>0.f) {
                const auto pdf=flightPdf(ms,s.media.current,s.o,s.d,hit,h.t,beta0,s.w,ff.t);
                pdFlight=ff.local?pdf.local:ff.fog?pdf.layer:pdf.medium;
            }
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
#ifdef SG_AUDIT_PATH
                s.audit.chain=(s.audit.chain<<4)|(s.media.current?14u:13u);
#endif
                if constexpr (Guides) break; // a scattering event ends this specular chain
                if(s.flags&PATH_LAST) break; // this collision would require another phase vertex
                p=onSegment(s.o,s.d,ff.t);
                if(reconOn && (s.flags&PATH_RECON)) reconHere=true;
                vertex.medium=true; vertex.wo=-s.d;
                applyPhase(vertex,ms,ff.fog,ff.local,s.media.current);
                vertex.cell=guideFind(p);
                s.flags&=~PATH_SPECULAR;
            } else {
                if(!hit) {
                    if constexpr (Guides) break;
                    if(reconOn && (s.flags&PATH_RECON)) collapse();
                    // escape: sky and sun, each weighted against its light-sampling strategy. From inside a medium
                    // (water beyond the traced geometry) neither light can be sampled (NEE skips them there), so
                    // these paths keep weight 1.
                    const bool bent=s.flags&PATH_BENT, first=(s.flags&PATH_CAMERA) && s.depth==0;
                    const bool sampled=!first && !bent && !s.media.current;
                    V sky=skyRadiance(s.d);
                    const LightPick lights=vertexLights(sceneLights,s.prevCell);
                    float wSky=1.f, wSun=1.f;
                    if(sampled && lights.env) wSky=misWeight(s.prevCount*s.prevPdf,nl*lights.pEnv*envPdf(s.d));
                    if(sampled && lights.sun) wSun=misWeight(s.prevCount*s.prevPdf,nl*lights.pSun/key.solid);
                    if(bsdfOnly) wSky=wSun=1.f;
                    if(lightOnly && sampled) wSky=wSun=0.f;
                    if(causticOwned && bent && s.depth>0) {        // the photon estimators' paths (NoPtMerge)
                        if(((s.flags&PATH_SURF) && !(OFF.ptcOff&4)) || ((s.flags&PATH_MSTRAIGHT) && !(OFF.ptcOff&2)) || (s.flags&PATH_MVOL)) wSun=0.f;
                        else if((s.flags&PATH_MCAM) && !(OFF.ptcOff&1)) wSun=cm->sunWeight(s.o,s.d,s.vcDVC);
                    }
                    if(AllowManifold && (s.flags&PATH_MNEE) && (s.flags&PATH_REFRACT1) && !keepOwned && inKeyCone(key,s.d))
                        wSun=mneeContinuation(s.mnee,s.d,laneWavelength(s.w,s.band));
                    // Each light is spectralised on its own before the MIS-weighted sum (the RGB->spectrum map is
                    // not linear, so S(a)+S(b) != S(a+b)); light sampling does the same per light.
                    SP Ls=sourceSpectrum((params.flags&SUN_ONLY)&&!first?gray(0.f):sky,s.w,s.d,EnvironmentSource)*wSky;
                    // The camera probes replace only the direct image and a
                    // single reflection that returns immediately to the sky.
                    // Refraction enters water. Any subsequent hit clears the
                    // marker and every phase event increments the depth.
                    const bool measured=(externalDisk && primary) ||
                                        (externalWater && !s.depth && (s.flags&PATH_WATER_IMAGE));
                    if(!s.media.current && !measured)
                        Ls=Ls+sourceSpectrum(keyRadiance(key,s.d,s.o),s.w,s.d,KeySource)*wSun;
                    addSpectrum(s.beta*Ls,s.w,s,inKeyCone(key,s.d)?pathAudit::Disc:pathAudit::Escape,s.prevPdf,wSun);
                    break;
                }
                Surface sf=unpack(h,s.o,s.d);
#ifdef SG_AUDIT_PATH
                s.audit.chain=(s.audit.chain<<4)|(kind(sf.material)&15u);
#endif
                if(externalWater) {
                    s.flags&=~PATH_WATER_IMAGE;
                    if(primary && !s.media.current && waterImage(sf,s.d)) s.flags|=PATH_WATER_IMAGE;
                }
                const bool front=dot3(s.d,sf.ng)<0.f;
                if(reconOn && (s.flags&PATH_RECON)) {
                    // the opaque choice first: it decides whether this is the reconnection vertex
                    preOpaque=(!transmissive(sf.material) || (sf.coverage>0.f && random01(seed)<sf.coverage))?1:0;
                    if(preOpaque) { reconHere=true; reconNs=sf.ns*(dot3(s.d,sf.ng)<=0.f?1.f:-1.f); }
                    else collapse();
                }
                if(kind(sf.material)==5 && front) {
                    float wE=1.f;
                    if(s.depth>0 && !(s.flags&PATH_BENT) && sceneLights.emitters) {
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
                            const float lamp=vertexLights(sceneLights,s.prevCell).pEmitters;
                            wE=misWeight3(s.prevCount*s.prevPdf,nl*lamp*pa*d2/fmaxf(cosL,1e-6f),eqRel);
                        }
                        if(bsdfOnly) wE=1.f;
                        if(lightOnly) wE=0.f;
                    }
                    if(causticOwned && (s.flags&PATH_BENT) && s.depth>0) {   // the photon estimators' paths (NoPtMerge)
                        if(((s.flags&PATH_SURF) && !(OFF.ptcOff&4)) || ((s.flags&PATH_MSTRAIGHT) && !(OFF.ptcOff&2)) || (s.flags&PATH_MVOL)) wE=0.f;
                        else if((s.flags&PATH_MCAM) && !(OFF.ptcOff&1)) wE=cm->emitterWeight(emitterIndexOf(sf.instance,sf.quad),fabsf(dot3(s.d,sf.ng)),s.vcDVC);
                    }
                    if(reconHere) reconEmit=sf.emission*wE;   // with the lanes' weights after the reconnection below
                    else addSpectrum(s.beta*emitterSpectrum(sf,s.w,s.d)*wE,s.w,s,pathAudit::Emission,s.prevPdf,wE);
                }
                if(s.flags&PATH_LAST) {
                    // Only collect direct light. Straight filter transmission
                    // is part of the same connection as shadowSpectral.
                    // A reflection, refraction or opaque hit would extend it.
                    if(!thinFilm(sf.material)) break;
                    s.beta=s.beta*filterSpectrum(sf,s.d,s.w);
                    if(spZero(s.beta)) break;
                    s.o=stepAlong(sf.point,sf.ng,s.d);
                    continue;
                }
                const bool opaque=preOpaque>=0?preOpaque==1:(!transmissive(sf.material) || (sf.coverage>0.f && random01(seed)<sf.coverage));
                if(!opaque) {
                    if(thinFilm(sf.material)) {
                        if(random01(seed)<filmInterface(s.d,sf.ng).fresnel) { s.d=s.d-sf.ng*(2.f*dot3(s.d,sf.ng)); s.flags|=PATH_BENT; s.flags&=~(PATH_MNEE|PATH_REFRACT1); }
                        else {
                            s.beta=s.beta*albedoSpectrum(OFF.rgbTable,sf.albedo,s.w);
                            if(!(s.flags&PATH_REFRACT1)) s.flags&=~PATH_MNEE;   // a film under water: not a manifold path
                        }
                    } else {
                        float u=-1.f;
                        if(net && original && s.depth==0) {
                            if(events==0) u=net->get<detector::InterfaceA>();
#ifndef SPECTRALGI_PACKET
                            // A queued transmission restarts the event counter.
                            // Only the unsliced photo walk has a stable second event.
                            else if(events==1) u=net->get<detector::InterfaceB>();
#endif
                        }
                        if(!cameraDielectric<AllowManifold>(s,sf,front,key,events,reconOn,cm,trailN,pending,seed,windowCoin,u)) break;
                    }
                    s.o=interfaceOrigin(sf,s.d);
#if defined(SPECTRALGI_PACKET) && !defined(SG_TRANSMIT)
                    // Drop offsets depend on direction and cannot share one origin.
                    if(primary && kind(sf.material)!=LIQUID_DROP && pending.submit(s,seed)) break;
#endif
                    if(events>256) { if(random01(seed)>.9f) break; s.beta=s.beta*(1.f/.9f); }
                    continue;
                }
                p=sf.point;
                vertex.medium=false; vertex.wo=-s.d; vertex.bsdf=makeBsdf(sf,vertex.wo,s.media.current); vertex.cell=guideFind(p);
                if(aov && (s.flags&PATH_SPECULAR) && !aov->valid) {
                    const Bsdf& m=vertex.bsdf;
                    const float rough=sqrtf(m.alpha);
                    aov->specular=specularAlbedo(immersion::normal(m),rough,fabsf(dot3(m.ns,vertex.wo)));
                    aov->albedo=m.diffuse+aov->specular; aov->roughness=rough;
                    aov->normal=m.ns; aov->position=sf.point; aov->valid=true;
                }
                if constexpr (Guides) return gray(0.f);
                diffusion::prepare(vertex,sf);
                if(vertex.diffusionFace) {
                    // Store AOVs at the camera hit. The displaced surface is a new
                    // endpoint, incompatible with a point reconnection constraint.
                    if(reconHere) { collapse(); reconHere=false; }
                    scatterSpatial(vertex,p,s.beta,s.w,hash32(seed+=0x9e3779b9u),sf.ns);
                }
                if(vertex.bsdf.alpha>.0025f) s.flags&=~PATH_SPECULAR;
            }
            if(reconHere) {
                s.flags&=~PATH_RECON;
                reconStat(0);
                ReconMem& m=*cm->mem;
                if(!vertex.medium) m.endpoint={h.instance,h.primitive};
                SP lb;
                if(!(OFF.reconnect&64) &&               // diagnostics: 64 never reconnect, 128 resolve and drop the lanes
                   reconResolve(tracer,*cm,m,o,p,vertex.medium,vertex.medium?gray(0.f):vertex.bsdf.ng,
                                s.media.current,s.w,lb,vertex.medium && vertex.bubbles) && !(OFF.reconnect&128)) {
                    s.beta=lb; reconLanes=true; laneHere=true; m.lw.nsRaw=reconNs; reconStat(1);
                    if(!vertex.medium) { m.lw.d=diffuseSpectrum(vertex.bsdf,s.w); m.lw.f=fresnelSpectrum(vertex.bsdf,s.w); }
                } else collapse();
                if(maximum(reconEmit)>0.f) {
                    // Emission is front facing. The reconnected wavelengths
                    // share the point and geometric normal, but not directions.
                    const SP Le=sourceSpectrum(reconEmit,s.w,s.d,LampSource,{p,vertex.bsdf.ng},
                                               laneHere?m.lw.wo:nullptr);
                    addSpectrum(s.beta*Le,s.w,s,pathAudit::Emission);
                }
            }
#ifndef SPECTRALGI_PACKET
            // Keep all specular images, including emission at this vertex.
            // Spend less on the usually dim indirect tail of a window return.
            if(!s.depth && (s.flags&PATH_WINDOW_RETURN) && OFF.windowGuide==4) {
                const float keep=clampf(sqrtf(spMax(s.beta)),.0625f,1.f);
                if(random01(seed)>=keep) break;
                s.beta=s.beta*(1.f/keep);
            }
#endif
            if(OFF.guideTrain && OFF.ptTrainLight) guideRecord(p,vertex.wo,guideWeight(s.beta),s.depth>0 || (s.flags&PATH_BENT)?GUIDE_IMPORTON:GUIDE_IMPORTANCE);   // importons (see bdpt.cuh)
            // merging vertices of path-traced tiles: their importance (cell totals only, no directions) steers the sun
            // disc's photons to where these tiles merge them, as the bidirectional tiles' camera vertices do
            // (relMSE weight 1 / tile brightness: photons go where the relative error is high)
            else if(OFF.guideTrain && causticOwned) guideRecord(p,vertex.wo,guideWeight(s.beta)*relWeight,GUIDE_IMPORTANCE);
            // ---- manifold support of this vertex (deterministic: shared by its light samples and continuations)
            const V ng=vertex.medium?gray(0.f):vertex.bsdf.ng;
            // Decide ownership before the free flight, then use the point estimator
            // only if it actually produced a water vertex. Never count both.
            const bool volOwned=vertex.medium && waterEstimate==waterBeam::Point;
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
                auto addPhoton=[&](V term,int source) {
#ifdef SG_AUDIT_PATH
                    pathAudit::report(term,source,OFF.pass,&s,laneWavelength(s.w,s.band));
#else
                    (void)source;
#endif
                    photons=photons+term;
                };
                if(!vertex.medium && !(OFF.ptcOff&4)) addPhoton(cm->merge(p,vertex,s.beta,s.w,s.depth,foot,alone,lwp,lanes),pathAudit::SurfaceMerge);
                if(!(OFF.ptcOff&2) && !alone) addPhoton(cm->connect(tracer,p,vertex,s.beta,s.w,s.media,seed,foot,lwp,lanes),pathAudit::PhotonConnection);
                if(volOwned) addPhoton(cm->mergeVolume(p,vertex,s.beta,s.w,s.media,lwp,lanes),pathAudit::VolumeMerge);
                if(reconLanes) reconLum+=luminance(photons); else rgb=rgb+photons;
                cm->note(photons);
            }
            const int cell=lightCellOf(p);
            const LightPick lights=vertexLights(sceneLights,cell);
            const float splitHere=(s.depth<OFF.splitDepth)?float(max(1,OFF.bsdfSplits)):1.f;
            const V from=vertex.medium?p:offsetPoint(p,ng,ng);
            float level=0.f;
            const bool manifold=AllowManifold && OFF.manifold && !params.waterMesh.instance && !bsdfOnly && !causticOwned &&
                lights.pSun>0.f && kind(s.media.current)==3 && !s.media.outer && (!OFF.maxDepth || s.depth+1<OFF.maxDepth) &&
                mneePlane(tracer,from,key,spectralIndex(3u,laneWavelength(s.w,s.band)),level);
            const bool chooseLane=OFF.waterDispersion && !s.band && !singleWavelength(s.w);
            const float scoreScale=manifold?splitHere*key.solid*(chooseLane?float(NW):1.f)/(nl*lights.pSun):0.f;
            // ---- light sampling (nl samples, one strategy each)
            for(int k=0;k<(bsdfOnly?0:nl);++k) {
                const float iid=random01(seed);
                const float u=net && s.depth==0 && k==0?net->get<detector::Light>():iid;
                if(!OFF.strict && OFF.clampRadiance==-8.f && !(lights.sun && u<lights.pSun)) continue;   // diagnostics: sun only
                if(!OFF.strict && OFF.clampRadiance==-9.f && (lights.sun && u<lights.pSun)) continue;    // diagnostics: no sun
                SpectralSource source=LampSource;
                EmitterSite lamp{};
                V wi, Le; float pdfLight=0.f, limit=RAY_INFINITE, eqRel=0.f;
                V origin=p, shadowDir=gray(0.f);
                float selection=1.f;
                if(lights.sun && u<lights.pSun) {
                    if(s.media.current) {
                        if(manifold && !dropMnee) {
                            const SP c=mneeSun(tracer,from,vertex,s.w,s.band,key,seed,s.media.current,level,
                                               scoreScale,chooseLane,!lightOnly);
                            if(!spZero(c)) addSpectrum(s.beta*c*(1.f/(nl*lights.pSun)),s.w,s,pathAudit::Manifold);
                        }
                        continue;
                    }
                    source=KeySource;
                    wi=sampleKeyCone(key,seed); Le=keyRadianceSampled(key,wi,p); pdfLight=lights.pSun/key.solid;
                } else if(lights.env && u<lights.pSun+lights.pEnv) {
                    float pdf;
                    source=EnvironmentSource;
                    if(s.media.current) {
                        // The environment strategy has zero contribution here.
                        // Preserve sampleEnv's cell and two jitter draws.
                        for(int i=0;i<3;i++) random01(seed);
                        continue;
                    }
                    if(!sampleEnv(seed,wi,Le,pdf)) continue;
                    pdfLight=lights.pEnv*pdf;
                } else if(lights.emitters) {
                    // local grid or global CDF, then a uniform point on the face's two triangles
                    const auto picked=lamps::atVertex(p,ng,vertex,cell,
                                                     s.depth==0 && lights.pEmitters>.30f,seed);
                    const int index=picked.index;
                    if(index<0) continue;
                    const Emitter& e=params.emitters[index];
                    const V target=picked.target,targetN=picked.normal;
                    lamp={target,targetN};
                    selection=picked.correction;
                    V delta=target-p; const float d2=dot3(delta,delta);
                    if(d2<1e-8f) continue;
                    const float dist=sqrtf(d2);
                    wi=delta*(1.f/dist);
                    const float cosL=-dot3(targetN,wi);
                    if(cosL<=0.f) continue;
                    Le=emitterRadiance(e,picked.coord);
                    pdfLight=lights.pEmitters*picked.probability/fmaxf(e.corner.w,1e-12f)*d2/cosL;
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
                const SP L=sourceSpectrum(Le,s.w,wi,source,lamp);
                addSpectrum(s.beta*e.value*L*Tr*(selection*w/(nl*pdfLight)),s.w,s,pathAudit::KeySample+int(source),pdfLight,w);
            }
            // ---- continuation: splitting x roulette, realised by stochastic rounding (unbiased)
            ++s.depth;
            if(OFF.maxDepth>0 && s.depth>=OFF.maxDepth) s.flags|=PATH_LAST;
            // wavelength branches: evaluated at this vertex (light sampling, merging above), then only the chosen one
            // goes on, x NW (unbiased: each one with probability 1/NW)
            if(s.fresh) { const bool goOn=s.fresh==2; s.fresh=0; if(!goOn) break; s.beta=s.beta*float(NW); }
            float q=splitHere;
            if(s.depth>=OFF.rrDepth) {
                const float beta=spMax(s.beta);
                const bool pool=kind(s.media.current)==3 && OFF.waterGuide &&
                                lights.sun && !bsdfOnly && !lightOnly && !causticOwned && key.dir.y>.02f;
                float keep=solarSurvival(beta,vertex.medium && pool);
#ifdef SPECTRALGI_PACKET
                // Retain all four wavelengths at the primary event. Dim
                // transmitted lanes get more chances to carry the second
                // bounce in balanced mode. next.beta divides by q below.
                if(s.depth<3 && (params.flags&SPECTRAL_BALANCED)) keep=sqrtf(keep);
                // Preserve the expected number of beam proposals on the
                // first submerged surface. Its beta can be small even in
                // a bright caustic. Ordinary directions use their own
                // roulette probability. The conditional mixture is below.
                if(s.depth==1 && pool && !vertex.medium && keep>0.f)
                    keep=WaterSurfaceSun+(1.f-WaterSurfaceSun)*keep;
#endif
                q*=graphics::survival(params.shaders,keep,beta,s.depth);
            }
            q=fminf(q,float(1+min(budget,OFFLINE_STACK-pending.top)));
            int n=int(q); if(random01(seed)<q-n) ++n;
            if(n<=0 || !(q>0.f)) break;
#if defined(SG_TRANSMIT) && defined(SG_FIXED_WALK)
            // The previous hit no longer predicts the work after roulette.
            // Some lanes scattered before that hit, and a shadow traversal
            // may have replaced it. Group surviving scalar continuations
            // by phase vs surface and by whether the ray is inside matter.
            if(!params.serOff) {
                optixMakeNopHitObject();
                const unsigned hint=unsigned(vertex.medium)*2u+unsigned(s.media.current!=0u);
                optixReorder(hint,2u);
            }
#endif
            if(train) distribute();             // light found at this vertex belongs to the earlier vertices' directions
            // Only the continuation density changes with solar guiding. The ordinary light/equiangular
            // partition still uses guideMix. Both manifold scores use the actual mixed proposal.
            SolarGuide solar{};
            if(lights.sun && !causticOwned && !bsdfOnly && !lightOnly) {
                if(!s.media.current) {
#ifdef SPECTRALGI_PACKET
                    constexpr bool distantMist=false;
#else
                    const bool distantMist=(!cm || OFF.waterGuide>=18) && OFF.waterGuide>=8;
#endif
                    solar=windowSun::inAir(p,key,vertex,distantMist);
                } else if(kind(s.media.current)!=3) solar=windowSun::inSolid(s.media.current,key,s.w,s.band,vertex);
                else if(OFF.waterGuide && key.dir.y>.02f)
                    // Look up the water column on the liquid side of a
                    // pool wall. Its exact surface point may belong to
                    // the next dry voxel. The traced origin is unchanged.
                    solar=solarAtVertex(from,key,s.w,s.band,vertex);
            }
#ifdef SPECTRALGI_PACKET
            // Unconditional beam mass r, total mass q=r+(1-r)*keep.
            // Given survival, draw from r/q. At least 16% of survivors
            // explore the ordinary distribution, including in shadow.
            // solarMix uses that exact density and next.beta divides by q.
            if(s.depth==1 && q<1.f && !vertex.medium && kind(s.media.current)==3)
                solar.fraction=fminf(.84f,solar.fraction/q);
#endif
            const PathState base=s;
            bool continued=false;
            for(int b=0;b<n;++b) {
                PathState next=base;
                V wi; float pdf, nominal;
                SP fspec;
                // Adaptive: defensive mixture with the radiance guide (guide.cuh); a = 1 without guiding
                const float a=guideMixture(vertex,true);
                const bool beamSample=solar.fraction>0.f && random01(seed)<solar.fraction;
                const bool guided=!beamSample && a<1.f && random01(seed)>=a;
                float factor=1.f;
                if(beamSample) {
#ifndef SPECTRALGI_PACKET
                    const bool resample=!cm || (OFF.waterGuide>=18 && !causticOwned);
                    if(resample && OFF.waterGuide>=4 && (solar.images&shore::Pool) && solar.narrow>solar.broad &&
                       (solar.images==shore::Pool || OFF.waterGuide>=10))
                        wi=windowSun::resample(solar,p,seed,factor);
                    else if(resample && !manifold && OFF.waterGuide>=6 && kind(base.media.current)==3)
                        wi=waterCandidates::draw(solar,from,key,base.w,base.band,seed,factor);
                    else
#endif
                        wi=sampleSolar(solar,seed);
                }
                else if(guided) { SeedRng gr{seed}; guideSample(vertex,true,gr,wi); }
                else if(vertex.medium) wi=samplePhase(vertex,seed);
                else if(net && !laneHere && s.depth==1 && b==0) {
                    randomWord(seed); randomWord(seed); randomWord(seed);
                    if(!sampleBsdfAt(vertex.bsdf,vertex.wo,wi,net->get<detector::Component>(),
                                     net->get<detector::BsdfU>(),net->get<detector::BsdfV>())) continue;
                } else if(!sampleWalkBsdf(vertex,laneHere?&cm->mem->lw:nullptr,seed,wi)) continue;
                const SpecEval e=laneHere?evalLanes(vertex,cm->mem->lw,wi,base.w):evalScatterSpectral(vertex,wi,base.w);
                nominal=guideMix(e.pdf,vertex,wi,true);
                pdf=solarMix(solar,nominal,wi);
                if(!(pdf>0.f) || spMax(e.value)<=0.f) continue;
                fspec=e.value*(factor/pdf);
                next.beta=base.beta*fspec*(1.f/q);
                next.d=wi; next.o=vertex.medium?p:offsetPoint(p,ng,wi);
                next.prevPos=p; next.prevPdf=nominal; next.prevCount=splitHere; next.prevCell=cell;
#ifdef SG_AUDIT_PATH
                next.audit={s.audit.chain,wi,solar.fraction,pdf,factor,solar.narrow,solar.blend,
                            unsigned(solar.images),unsigned(beamSample)};
#endif
                next.flags&=~(PATH_BENT|PATH_MNEE|PATH_REFRACT1|PATH_SURF|PATH_MSTRAIGHT|PATH_MCAM|PATH_MVOL|PATH_EQUI|PATH_WINDOW_RETURN|PATH_WINDOW_END);
                if(vertex.medium && seg.q>0.f && pdFlight>0.f) { next.flags|=PATH_EQUI; eqPd=pdFlight; }
                if(!vertex.medium) next.flags|=PATH_SURF;
                else if(volOwned || beam) next.flags|=PATH_MVOL; // already integrated, even when the beam found no photons
                else if(!(base.flags&PATH_BENT)) {             // a medium vertex reached without a specular event ...
                    if(base.depth==1) {                        // ... straight from the camera: MIS with light tracing
                        // VCM camera quantities: dVCM = N d^2 / pixelPdfW at the vertex, dVC = dVCM / pdf after it
                        const V rel=p-o; const float d2c=dot3(rel,rel);
                        const float cf=dot3(read3(params.camera+3),d);
                        const float pixelPdfW=bidir::pixelDensity(bidir::focalProduct(),cf);
                        next.vcDVC=pixelPdfW>0.f?float(OFF.lightPaths)*d2c/(pixelPdfW*pdf):0.f;
                        next.flags|=PATH_MCAM;
                    } else if(base.flags&PATH_SURF) next.flags|=PATH_MSTRAIGHT;   // ... straight from a SURFACE vertex
                    // (from another medium vertex the path tracer keeps it: a weight-1 point-to-point connection between two
                    // medium points has infinite variance, 1/d^2 as they meet, and no merging partner exists in a volume;
                    // in a user scene it made the noise rise with time: single samples 3x a pixel's whole sum, all over the water)
                }
                if(manifold && wi.y>0.f && (vertex.medium || dot3(ng,wi)>0.f)) {
                    next.flags|=PATH_MNEE;
                    next.mnee={next.o,level,wi.x,wi.z,scoreScale*pdf};
                }
                if(!continued && train && trailN<8) {
                    const float bw=guideWeight(next.beta);
                    if(bw>1e-8f) trail[trailN++]={p,wi,bw,pdf,0.f,(OFF.guideSecondMoment==2?1.f:guideWeight(base.beta))*relWeight};
                }
                if(!continued) { s=next; continued=true; }
                else if(pending.top<OFFLINE_STACK && budget>0) { pending.push(next); --budget; }
            }
            if(!continued) break;
        }
    }
    if(train) { distribute(); recordTrail(0); }
    if(reconLanes) cm->recOn=1;
    return rgb;
}
