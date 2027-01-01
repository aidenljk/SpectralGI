#define SPECTRALGI_OPTIX
#define SPECTRALGI_REALTIME
#define SPECTRALGI_RGB_WALK
#include <optix.h>
#include <optix_device.h>
#include "optics.cuh"
#include "nrc.cuh"

extern "C" { __constant__ Params params; }
#include "scene.cuh"
#include "water_height.cuh"
#include "atmosphere.cuh"
#include "precipitation.cuh"
#include "transport/water_path.cuh"

// An offline instance needs only environment and light tables, precipitation
// and water displacement. Keep the camera and photon passes out of its JIT.
#ifndef SG_PREPARE
#include "live/fog.cuh"
#include "live/camera_distance.h"
#include "live/walk_order.h"
#include "live/first_collision.cuh"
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

#ifndef SG_PRIMARY
#include "live/solar.cuh"
#include "live/solar_pool.cuh"
#include "live/lighting.cuh"
#include "live/lamps.cuh"
#include "live/lamp_budget.cuh"
#include "live/restir.cuh"
#endif
#include "live/reconstruction.cuh"
#include "live/primary.cuh"
#ifndef SG_PRIMARY
#include "live/lamp_image.cuh"
#include "live/path_audit.cuh"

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
          bool sunDisc=true,bool scatterOnly=false,bool froth=false,float cachedLength=0.f,
          float importance=1.f) {
    // The walk's outputs besides its radiance go to their buffers where they arise (guide albedo, reflectance, the
    // surface behind glass): carried to the end of the path they were saved and restored at every segment.
    bool surfaceSeen=false;
    // demod: what the first, camera-visible surface contributes through its diffuse lobe (albedo still included,
    // accumDiffuse), its albedo (reflectance), and whether the photon map lit it (demodMark 2, else 1; 0: no split)
    float demodMark=0.f;
    float travelled=surface?(traced?cachedLength:h.t):0.f;
    int recordSlot=-1;                 // NRC training record of this path (second vertex only)
    bool frozen=false;
    V imageRadiance=gray(0.f), imageDiffuse=gray(0.f);
    const bool strict=params.flags&REFERENCE;
    V radiance=gray(0.f),throughput=gray(1.f),share=gray(0.f),diffuseRadiance=gray(0.f),entry=gray(0.f);
    int scatterCount=0, chain=0;
    V waterDisc=gray(0.f);
    float waterShare=0.f,waterChoice=0.f;
    audit::Path record;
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
    // (+100 for ice), -2 first entry into water, -1 anything more.
    float slabPane=0.f;
    // Share of a sun hit the BSDF strategy still owns after a dielectric crossing that no straight
    // shadow ray could follow. Subtract both mapped lobes at the originating scatter.
    V sunShare=gray(1.f);
    // A submerged vertex samples the solar disc through the upper sheet,
    // an axis-aligned side, or a parallel cover. Only suppress a BSDF
    // hit when its sequence of interfaces is covered by this strategy.
    bool fromWater=false;
    int exitState=0;            // 0 no bend, 1 left water, 2 unmatched, 3 left an axis-aligned solid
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
        // Only the selected guide start writes this pixel. A view of
        // the sky through glass retains the glass depth and normal for
        // motion, but the meter must not divide the sky by glass F0.
        if(surface && h.t<0.f && !scatterCount && !surfaceSeen && !media.current)
            params.pixelInfo[pixel].displayKind=DISPLAY_OPTICAL_SKY;
        Surface s;
        bool hit=h.t>=0.f, front=true;
        if(hit) {
            s=unpack(h,o,dir);
            front=dot3(dir,s.ng)<0.f;
            recoverIncident(media,s,front);
            // Denoiser guide: the first opaque surface along the camera path, recorded before any
            // random decision of this segment (medium scattering, coverage) so it is the same every frame.
            if(surface && !scatterCount && !surfaceSeen && (!transmissive(s.material) || s.coverage>=.5f)) {
                Bsdf gb=makeBsdf(s,-dir,media.current);
                surfaceSeen=true;
                guideBehind(pixel,gb.ns,gb.diffuse,immersion::normal(gb),s.alpha,travelled);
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
        const unsigned incident=media.current;
        bool inMedium=false, scatters=scatteringMedium(incident,sigmaS,sigmaT,g);
        V p;
        segKeep=1.f;
        const bool foggy=liveFog::active(incident);
        float fogPhase=0.f;
        float chance=1.f;
        if(eyeSegment && scatterOnly && foggy && !scatters && hit) {
            // The camera already queued the two unscattered dielectric paths.
            chance=-expm1f(-liveFog::depth(o,dir,h.t,incident));
            if(!(chance>0.f)) break;
            throughput=throughput*chance;
        }
        // Bubbles belong to the same finite liquid segment as molecular
        // and particle scattering. Airborne spray can extend past haze.
        const float extent=hit?h.t:openDepth(incident);
        const float limit=hit || incident?extent:heightFog::miss;
        const bool condition=eyeSegment && scatterOnly && hit && scatters;
        float tFog=foggy && !condition?liveFog::event(o,dir,limit,seed,fogPhase,chance,incident):heightFog::miss;
        if(scatters) {
            V pick=vec(fmaxf(throughput.x,0.f),fmaxf(throughput.y,0.f),fmaxf(throughput.z,0.f));
            float mass=pick.x+pick.y+pick.z;
            pick=mass>0.f?pick*(1.f/mass):gray(1.f/3.f);
            const float u=random01(seed);
            const float r=random01(seed);
            float tau;
            const float tmax=fminf(tFog,extent);
            V rates=sigmaS;
            if(!condition && waterDisc.y>0.f && !chain && kind(incident)==3) {
                const V key=solarExit::water(waterDisc,incident,band,waterChoice,waterShare).inside;
                rates=forwardWater::rates(sigmaS,key,dir,tmax);
            }
            if(condition) {
                const float optical=foggy?liveFog::depth(o,dir,extent,incident):0.f;
                const auto f=firstCollision::conditional(pick,sigmaS,extent,optical,u,r);
                if(!(f.probability>0.f)) break;
                throughput=throughput*f.probability;
                tau=f.distance;
                if(foggy) tFog=liveFog::event(o,dir,tau,seed,fogPhase,f.fogChance,incident);
            } else {
                const int c=u<pick.x?0:u<pick.x+pick.y?1:2;
                const float rate=component(rates,c);
                tau=rate>0.f?-logf(1.f-r)/rate:heightFog::miss;
            }
            if(tau<tmax) {
                V T=vec(expf(-sigmaT.x*tau),expf(-sigmaT.y*tau),expf(-sigmaT.z*tau));
                V S=vec(expf(-rates.x*tau),expf(-rates.y*tau),expf(-rates.z*tau));
                throughput=throughput*sigmaS*T*(1.f/fmaxf(dot3(pick,rates*S),1e-30f));
                p=onSegment(o,dir,tau);
                vertex.medium=true; vertex.wo=-dir;
                vertex.aquatic=kind(incident)==3 && naturalWater();
                if(vertex.aquatic) vertex.particles=g;
                else vertex.g=g;
                inMedium=true;
            } else {
                V T=vec(expf(-sigmaT.x*tmax),expf(-sigmaT.y*tmax),expf(-sigmaT.z*tmax));
                V S=vec(expf(-rates.x*tmax),expf(-rates.y*tmax),expf(-rates.z*tmax));
                segKeep=fmaxf(dot3(pick,S),1e-30f);
                throughput=throughput*T*(1.f/segKeep);
            }
        } else if(hit) throughput=throughput*segmentBeer(incident,h.t);
        if(!inMedium && tFog<heightFog::miss) {
            p=onSegment(o,dir,tFog);
            vertex.medium=true; vertex.wo=-dir;
            vertex.aquatic=false;
            vertex.bubbles=kind(incident)==3;
            vertex.g=fogPhase;
            inMedium=true;
        }
        // In-scattering companion of a split first interface: only paths that scatter in the
        // camera's medium before the first surface belong to this start.
        if(scatterOnly && !scatterCount && !inMedium) break;
        record.visit(inMedium?(media.current?14u:13u):hit?kind(s.material):15u);
        if(!inMedium) {
            if(!hit) {
                V L;
                if(!scatterCount) L=skyRadiance(dir)+(sunDisc?keyRadiance(keyLight(),dir,o):gray(0.f));
                else {
                    bool unmatched=bent||entered;
                    L=(params.flags&SUN_ONLY)?gray(0.f):envRadiance(dir)*(envSampled && !unmatched?powerHeuristic(prevPdf,envPdf(dir)):1.f);
                    if(!media.current && (strict || keyVisible)) {
                        KeyLight k=keyLight();
                        L=L+keyRadiance(k,dir,o)*(unmatched?1.f:powerHeuristic(prevPdf,1.f/k.solid));
                    } else if(!media.current && unmatched && exitState!=1 && exitState!=3)
                        L=L+keyRadiance(keyLight(),dir,o)*sunShare;
                }
                V c=throughput*L*(scatters?gray(1.f):segmentBeer(media.current,extent));
                record.hit(inKeyCone(keyLight(),dir)?audit::Disc:audit::Sky,c,throughput,scatterCount,prevPdf,0.f);
                deposit(c,c*share);
                break;
            }

            bool opaque=(eyeSegment && froth) || !transmissive(s.material) || (s.coverage>0.f && random01(seed)<s.coverage);
            if(!opaque) {
                if(thinFilm(s.material)) {
                    if(random01(seed)<filmInterface(dir,s.ng).fresnel) { dir=dir-s.ng*(2.f*dot3(dir,s.ng)); bent=true; exitState=2; }
                    else throughput=throughput*s.albedo;
                } else {
                    // A rough interface or refraction needs a wavelength. A smooth
                    // reflection can still carry all three bands on the same ray.
                    const bool choose=band<0 && strict && (params.flags&DISPERSION);
                    if(band<0) band=choose?min(2,int(random01(seed)*3.f)):1;
                    Boundary b=boundary(media,s.material,front,s.contact);
                    if(sampledBoundary(s)) {
                        if(choose) throughput=throughput*solarPool::oneBand(band);
                        const auto step=sampleBand(dir,s,b,band,hash32(seed+=0x9e3779b9u),false);
                        if(!(step.weight>0.f)) break;
                        dir=step.dir;
                        throughput=throughput*(step.weight*step.eta2);
                        eta2*=step.eta2;
                        if(step.transmitted) media=b.next;
                        bent=true; exitState=2; slabPane=-1.f;
                    } else {
                        V normal;
                        Interface f=interfaceAt(dir,s.ng,s.point,s.material,b,band,params.camera[C_TIME],params.waves,s.displaced,&normal);
                        const bool pool=!(params.flags&NO_NEE) && scatterCount && (!strict || !chain)
                                        && !media.current && kind(s.material)==3;
                        const V face=front?s.ng:-s.ng;
                        const bool reflected=choose?
                            solarPool::splitBand(f,pool,seed,throughput,band,dir,face,normal,b):
                            solarPool::reflect(f,pool,seed,throughput);
                        if(reflected) {
                            dir=f.reflected; bent=true; exitState=2;
                        } else {
                            bool entering=!media.current && b.next.current, leaving=media.current && !b.next.current;
                            if(fromWater && exitState==0 && !entered && solarExit::cover(s.contact,b,face)) {
                                // Suppress the BSDF solar hit only if the
                                // next smooth exit is parallel. A reflection,
                                // rough interface or prism sets exitState=2.
                                bent=true; exitState=1;
                                entered=true; entry=face; slabPane=-1.f;
                            } else if(entering && !entered) {
                                entered=true; entry=face;
                                if(slabPane!=0.f) slabPane=-1.f;
                                else if(kind(b.to)==3) slabPane=-2.f;
                            } else if(leaving && entered && fabsf(dot3(face,entry))>.9999f) {
                                entered=false;
                                slabPane=slabPane==0.f?h.t*fabsf(dot3(dir,entry))+(kind(b.from)==6?100.f:0.f):-1.f;
                            } else {
                                bent=true;
                                if(exitState==0 && !entered && leaving && !strict) {
                                    if(fromWater && kind(b.from)==3 && solarExit::waterFace(face)) exitState=1;
                                    else exitState=solarExit::solid(b.from) && solarExit::aligned(face)?3:2;
                                } else exitState=2;
                            }
                            dir=f.refracted; media=b.next;
                            throughput=throughput*(f.eta*f.eta);  // camera paths transport radiance
                            eta2*=f.eta*f.eta;
                        }
                    }
                    if(strict) bent=true;    // reference shadow rays stop at every dielectric
                }
                direct=false;
                if(scatterCount) keyVisible=false;
                // Long specular chains (light trapped by total internal reflection).
                if(++chain>(strict?32:6)) { if(random01(seed)>.8f) break; throughput=throughput*1.25f; }
                o=interfaceOrigin(s,dir);
                continue;
            }
            if(kind(s.material)==5 && front) {
                float w=1.f;
                const bool across=fromWater?(exitState==1 && !entered && slabPane==0.f):
                                         (!bent && entered && slabPane==-2.f && kind(media.current)==3);
                if(!strict && scatterCount && across) {
                    w=waterHitWeight(s,prevPos,fromWater,prevCell,restirPrev,prevPdf);
                } else if(scatterCount && !(bent||entered) && slabPane>=0.f && restirPrev && emitterAreaPdf(prevCell,s)>0.f) {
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
                if(events==0 && demod && (params.flags&lampImage::enabled))
                    w*=lampImage::remaining(s.instance,s.quad);
                V c=throughput*s.emission*w;
                record.hit(audit::Emitter,c,throughput,scatterCount,prevPdf,w);
                deposit(c,c*share);
            }
            p=s.point;
            vertex.medium=false;
            vertex.wo=-dir;
            vertex.bsdf=makeBsdf(s,vertex.wo,incident);
            diffusion::prepare(vertex,s);
            if(vertex.diffusionFace) diffusion::scatterRgb(vertex,p,throughput,seed,s.ns);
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
                // Water films, pile and immersed surfaces use different directional
                // factors. Keep these with the path walk. The GI reservoir only
                // stores what is needed to reconnect a dry diffuse lobe.
                // A local chart sample also carries a branch probability in
                // throughput, which giScratchArrive would divide out.
                if(scatterCount==1 && chain==0 && !bent && !entered && !transmissive(s.material) &&
                   kind(s.material)!=diffusion::MATERIAL && !s.coat && s.layer.share>=0.f &&
                   !vertex.bsdf.exterior && !vertex.bsdf.lambertOnly && x2ok) {
                    ReservoirGI& r=params.giCandidate[pixel];
                    const V span=p-prevPos;
                    const float d2=dot3(span,span);
                    if(foggy) segKeep*=liveFog::transmission(o,dir,h.t,incident);
                    const float pdf=giScratchPdf(r)*fabsf(dot3(s.ng,dir))/fmaxf(d2,1e-12f)*segKeep;
                    if(pdf>0.f && isfinite(pdf)) {
                        const float k=1.f/fmaxf(coupling(dot3(vertex.bsdf.ns,vertex.wo)),1e-6f);
                        r.x=p.x; r.y=p.y; r.z=p.z; r.ng=octPack(vertex.bsdf.ng); r.ns=giPackNs(vertex.bsdf.ns,s.leaf);
                        giScratchArrive(r,pdf,vec(throughput.x>0.f?k/throughput.x:0.f,throughput.y>0.f?k/throughput.y:0.f,
                                                  throughput.z>0.f?k/throughput.z:0.f));
                        // Preserve the complete value/PDF pair and only
                        // route the separable term through the GI sample.
                        vertex.bsdf.reuseBase=vertex.bsdf.granular;
                        giState=2; giVertex=true;
                    }
                }
            }
            if(guideAlbedo && !scatterCount) {
                F4& a=params.albedo[pixel];
                const V aov=s.albedo+immersion::normal(vertex.bsdf);
                a.x=sat(aov.x); a.y=sat(aov.y); a.z=sat(aov.z);
            }
        }
        // The terminal segment ends at the next scattering event (its emission is already counted).
        if(last) break;
        // ---- next-event estimation at the scattering vertex
        bool split=demod && !scatterCount && direct && !inMedium;
        // continues: further scattering vertices follow. Either way one BSDF sample leaves this
        // vertex (at the cap it only collects emission), so light samples always use MIS weights.
        bool continues=(params.flags&GI) && scatterCount+1<maxScatter;
        // At the real-time cap a light-only estimate must take the whole MIS weight.
        // Keep the emission-only phase sample in a volume with local lights. A free
        // flight can end arbitrarily close to a lamp. Sampling its area alone then
        // has unbounded variance (the solid-angle Jacobian grows as 1/r^2). The
        // phase proposal competes in that same measure, even behind a glass slab.
        // 'last' still prevents a further scattering vertex.
        const bool soleNee=!continues && !strict && (params.flags&GI) && !(params.flags&NO_NEE)
                          && !(inMedium && !(params.flags&SUN_ONLY) && lightCellOf(p)>=0);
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
        float mapped=0.f,glossMapped=0.f;
        KeyLight k=keyLight();
        const bool conditioned=dot3(waterDisc,waterDisc)>.5f && inMedium && vertex.aquatic && chain==0;
        const V pending=waterDisc;
        waterDisc=gray(0.f);
        V waterKey=gray(0.f);
        if(!inMedium) {
            const Bsdf& m=vertex.bsdf;
            if(split) { demodMark=1.f; if(params.accumDiffuse) params.reflectance[pixel]=four(m.diffuse,0.f); }
            float nv=dot3(scatterNormal(m),vertex.wo);
            V c=gray(0.f);
            mapped=k.sun && !strict && !m.leaf && !m.layer.transmission()?photonCoverage(p):0.f;
            if(mapped>0.f) {
                glossMapped=mapped*photonGloss(m);
                const Caustic estimate=gatherPhotons(p,m,vertex.wo);
                c=estimate.diffuse*mapped;
                const V highlight=throughput*estimate.glossy*glossMapped;
                record.hit(audit::Caustic,highlight,throughput,scatterCount,0.f,1.f);
                deposit(highlight,highlight*(split?gray(0.f):share));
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
            V wi=conditioned?pending:sampleKeyCone(k,seed);
            k.E=k.E*keyProfile(wi);
            if(!strict && kind(media.current)==3) {
                if(!conditioned) {
                    waterShare=(params.flags&FLAT_WATER_ONLY)?0.f:solarExit::wallShare(params.waves.surface,p,wi,ng);
                    waterChoice=waterShare>0.f?random01(seed):1.f;
                }
                const auto link=solarExit::water(wi,media.current,band,waterChoice,waterShare);
                k.bend=wi;
                k.E=k.E*link.mass;
                wi=link.inside;
                // Share the air-side sample and exit orientation along
                // a run of suspended particles. Reuse the original axis
                // probability even when the next point is nearer a bank.
                // The straight x1 -> x2 in giScratchStart also uses the
                // conditional mixture density.
                // Never let the sampled direction decide whether the next
                // collision reuses the disc. Only the local proposal may
                // depend on it, with its matching density in both branches.
                if((params.flags&FORWARD_WATER) && !(params.flags&(NO_NEE|SUN_ONLY)) &&
                   continues && k.sun && (!inMedium || vertex.aquatic) &&
                   ((params.flags&FORWARD_WATER_GI) || !(GI_WALK && split && (params.flags&RESTIR_GI)))) {
                    waterDisc=k.bend;
                    if(inMedium || dot3(scatterNormal(vertex.bsdf),wi)>.05f) waterKey=wi;
                }
            } else if(!strict && solarExit::solid(media.current)) {
                const auto link=solarExit::draw(wi,media.current,band,random01(seed));
                k.bend=wi;
                k.E=k.E*link.mass;
                wi=link.inside;
            }
            BsdfEval e=evalScatter(vertex,wi);
            if(maximum(e.value)>0.f) {
                // L/pdf = (E/solid)/(1/solid). Through a dielectric inside the photon footprint
                // the photon map owns the diffuse lobe and a share of broad highlights.
                float w=soleNee || dot3(k.bend,k.bend)>.5f?1.f:powerHeuristic(1.f/k.solid,e.pdf);
                k.E=k.E*cloudT(p,dot3(k.bend,k.bend)>.5f?k.bend:wi);
                V full=throughput*e.value*k.E*w, fullD=throughput*e.diffuse*k.E*w;
                V glassy=strict?full:throughput*(e.diffuse*(1.f-mapped)+(e.value-e.diffuse)*(1.f-glossMapped))*k.E;
                V glassyD=strict?fullD:throughput*e.diffuse*k.E*(1.f-mapped);
                if(!split && !giVertex) { fullD=full*share; glassyD=glassy*share; }   // (at x2: x2's diffuse part)
                offer({inMedium?origin:offsetPoint(origin,ng,wi),wi,full,glassy,fullD,glassyD,k.bend,FAR_RAY,0.f});
            }
        }
        // ReSTIR DI owns the lamps at the camera-visible surface (reservoir from the camera and spatial passes)
        const bool restirHere=(params.flags&RESTIR) && !strict && demod && !scatterCount && direct && !inMedium && !vertex.bsdf.lambertOnly && params.restirFinal;
        // ReSTIR GI at the camera-visible surface (it needs a continuation: the GI pass adds its sample in its place)
        if(GI_WALK && giState<0 && split && continues && (params.flags&RESTIR_GI) && !strict && params.giCandidate && !transmissive(s.material) && kind(s.material)!=diffusion::MATERIAL && s.layer.share>=0.f) {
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
                    const float inv=r.W*lp.projection;          // contribution weight in solid angle (1 / effective pdf)
                    const V c=throughput*e.value*lp.L*inv, d=split?throughput*e.diffuse*lp.L*inv:c*share;
                    const V start=offsetPoint(origin,ng,lp.wi);
                    const V segment=offsetPoint(lp.point,lp.normal,lp.normal)-start;
                    const float length=sqrtf(dot3(segment,segment)), distance=sqrtf(lp.d2);
                    if(length>1e-5f)
                        offer({start,segment*(1.f/length),c,c,d,d,lp.turns?lp.wi:lp.normal,length,
                               fmaxf(0.f,distance-length),lp.turns?-1.f:1.f/r.W,throughput*lp.L*inv,true});
                }
            }
        } else if(!(params.flags&(SUN_ONLY|NO_NEE))) {
            // Resampled importance sampling over light candidates: one is chosen in proportion
            // to its unshadowed contribution (BSDF x radiance x geometry) and gets the single shadow
            // ray. Unbiased: W = mean(candidate weights) / target(chosen). The MIS weight against BSDF
            // sampling uses the candidate pdf on both sides, so the strategies still sum to one.
            LampPoint lp{};
            float pdf=0.f,wsum=0.f,chosen=0.f;
            BsdfEval e{};
            const unsigned control=(params.flags>>22)&3u;
            const int cell=lightCellOf(p);
            const bool one=scatterCount || ((params.flags&START_LIGHT_BUDGET) && importance<.20f);
            const float incident=control && params.lightPower && cell>=0?params.lightPower[cell].potential:-1.f;
            const auto plan=lampBudget::plan(control,one,incident,skyDaylight());
            const int candidates=cell>=0 && lampBudget::run(plan,seed)?plan.count:0;
            #pragma unroll 1
            for(int r=0;r<candidates;++r) {
                LampPoint candidate; float cp;
                if(!sampleEmitter(cell,p,kind(media.current)==3,seed,candidate,cp)) continue;
                BsdfEval ce=evalScatter(vertex,candidate.wi);
                float goal=luminance(ce.value*candidate.L);
                if(!(goal>0.f)) continue;
                float weight=goal/cp;
                wsum+=weight;
                if(random01(seed)*wsum<weight) { lp=candidate; pdf=cp; e=ce; chosen=goal; }
            }
            if(chosen>0.f) {
                const float inv=wsum/(float(candidates)*chosen*plan.chance);
                const float w=(soleNee?1.f:powerHeuristic(pdf,forwardWater::density(waterKey,lp.wi,e.pdf)))*inv;
                const V c=throughput*e.value*lp.L*w, d=(split||giVertex)?throughput*e.diffuse*lp.L*w:c*share;
                // The endpoint stays on the emitting side even when the two
                // legs reach opposite hemispheres of an inclined light.
                const V start=inMedium?origin:offsetPoint(origin,ng,lp.wi);
                const V segment=offsetPoint(lp.point,lp.normal,lp.normal)-start;
                const float length=sqrtf(dot3(segment,segment)),distance=sqrtf(lp.d2);
                if(length>1e-5f)
                    offer({start,segment*(1.f/length),c,c,d,d,lp.turns?lp.wi:lp.normal,length,
                           fmaxf(0.f,distance-length),lp.turns?-1.f:pdf*lp.projection,
                           throughput*lp.L*inv,false});
            }
        }
        nee=skyNee && !scatterCount && !(params.flags&(SUN_ONLY|NO_NEE));
        // The diffuse-sky proposal is a straight ray. A first exit from a body of water bends
        // it and rejects the proposal. Leave sky to the continuing BSDF/phase path underwater.
        // This also sets envSampled=false, giving unclosed water edges their full escape weight.
        // The separate refracted solar proposal and its MIS have not changed.
        if((params.flags&(1<<21)) && continues && kind(media.current)==3) nee=false;
        if(nee) {
            V wi,L; float pdf;
            if(sampleEnv(seed,wi,L,pdf)) {
                BsdfEval e=evalScatter(vertex,wi);
                if(maximum(e.value)>0.f) {
                    float w=(soleNee?1.f:powerHeuristic(pdf,forwardWater::density(waterKey,wi,e.pdf)))/pdf;
                    V c=throughput*e.value*L*w, d=split?throughput*e.diffuse*L*w:c*share;
                    offer({inMedium?origin:offsetPoint(origin,ng,wi),wi,c,c,d,d,gray(0.f),FAR_RAY,0.f});
                }
            }
        }
        // Every traced estimate survives Russian roulette with probability min(1, unshadowed contribution
        // on screen / 0.04); selection and roulette both divide by their probability (unbiased).
        if(jobWeight>0.f) {
            const float jobScale=jobSum/jobWeight;
            float screen=(params.flags&START_SHADOW_BUDGET)?fmaxf(.08f,importance):1.f;
            float keep=fminf(1.f,fmaxf(luminance(job.clear),luminance(job.glassy))*jobScale*currentExposure()*25.f*screen);
            if(keep>0.f && random01(seed)<keep) {
                bool crossed;
                V slabNormal; float pane; unsigned glass;
                V T=shadowRay(job.origin,job.dir,job.limit,job.extra,media,
                              job.lamp>0.f?gray(0.f):job.bend,crossed,seed,slabNormal,pane,glass,band)*(jobScale/keep);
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
                    V through=segmentBeer(glass,pane/fmaxf(-dot3(in.refracted,slabNormal),1e-3f))*((1.f-in.fresnel)*(1.f-in.fresnel));
                    BsdfEval e=evalScatter(vertex,way);
                    // Density of `way` (solid angle), and of the line the sample was drawn along.
                    float light=job.lamp/fmaxf(slabSpread(tangent,height-pane,pane,n)*fmaxf(0.f,-dot3(lampNormal,way)),1e-20f);
                    float drawn=job.lamp*far*far/fmaxf(-dot3(lampNormal,line),1e-6f);
                    float w=light<1e19f?(soleNee || job.owned?1.f:
                        powerHeuristic(light,forwardWater::density(waterKey,way,e.pdf)))*drawn/light:0.f;
                    c=job.base*e.value*through*w;
                    d=(split||giVertex)?job.base*e.diffuse*through*w:c*share;
                }
                record.hit(job.lamp!=0.f?audit::LampSample:inKeyCone(k,job.dir)?audit::KeySample:audit::SkySample,
                           c*T,throughput,scatterCount,job.lamp,jobScale/keep);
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
            const V n=scatterNormal(vertex.bsdf), w=vertex.wo;
            // Reflectance factorization: the cache stores outgoing radiance / reflectance, and the
            // texture detail comes back from the actual material here.
            V reflect=vertex.bsdf.diffuse+specularAlbedo(immersion::normal(vertex.bsdf),sqrtf(vertex.bsdf.alpha),fabsf(dot3(n,w)));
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
        // Only skip the terminal segment if NEE already took the full weight.
        if(soleNee) break;
        last=!continues;
        fromWater=!strict && kind(media.current)==3; exitState=0;
        V wi;
        bool poolSample=false;
        float giProposal=0.f;
        if(strict && !(params.flags&NO_NEE) && kind(media.current)==3 && k.sun && k.dir.y>.02f) {
            if(!solarPool::below(k,p,indexOf(3u,band<0?1:band),vertex,wi,seed,poolSample,prevPdf,throughput)) break;
            sunShare=gray(1.f);
        } else if(inMedium) {
            // A second particle can also see the narrow forward peak.
            // Condition the ordinary and sun-facing proposals on the
            // same disc point for the whole uninterrupted water run.
            poolSample=waterKey.y>0.f && random01(seed)<forwardWater::share;
            wi=poolSample?forwardWater::sample(waterKey,seed):samplePhase(vertex,seed);
            if(strict && !(params.flags&NO_NEE) && !media.current && k.sun && scatterCount<=2)
                throughput=throughput*solarPool::sample(k,p,vertex,wi,seed,poolSample);
            const BsdfEval e=evalScatter(vertex,wi);
            prevPdf=forwardWater::density(waterKey,wi,e.pdf);
            if(vertex.aquatic || vertex.bubbles) throughput=throughput*e.value*(1.f/prevPdf);
            sunShare=gray(1.f);
        } else {
            solarPool::SurfaceGuide pool{};
            if(!strict && !media.current && !(params.flags&NO_NEE)) {
                const bool both=vertex.bsdf.leaf || vertex.bsdf.layer.transmission()>0.f;
                pool=solarPool::surface(k,p,both?gray(0.f):ng,importance);
            }
            if(solarPool::draw(pool,seed,wi)) {
                poolSample=true;
            } else if(waterKey.y>0.f && random01(seed)<forwardWater::share) {
                wi=forwardWater::sample(waterKey,seed);
                poolSample=true;
            } else if(!sampleBsdf(vertex.bsdf,vertex.wo,seed,wi)) break;
            BsdfEval e=evalBsdf(vertex.bsdf,vertex.wo,wi);
            prevPdf=forwardWater::density(waterKey,wi,e.pdf);
            if(!(prevPdf>0.f) || maximum(e.value)<=0.f) break;
            // Use the new density for the actual path and for GI reuse.
            // The complementary MIS weights keep the original pair of
            // densities on both sides. No additional shadow ray.
            const float proposal=solarPool::surfacePdf(pool,wi,prevPdf);
            if(proposal>3.f*prevPdf) poolSample=true;
            if(GI_WALK) giProposal=proposal;
            throughput=throughput*e.value*(1.f/proposal);
            if(split) share=ratio3(e.diffuse,e.value);
            if(giVertex) giShare=ratio3(e.diffuse,e.value);   // later light: x2's diffuse-lobe share goes to the GI sample
            sunShare=gray(1.f-glossMapped)-ratio3(e.diffuse,e.value)*(mapped-glossMapped);
        }
        giVertex=false;
        float survive=1.f;
        if(scatterCount>=(strict?2:1)) {
            // Roulette on the radiometric throughput, without the eta^2 radiance scaling.
            survive=clampf(maximum(throughput)/eta2,strict?.20f:.10f,strict?.86f:.90f);
            if(scatterCount==1 && (params.flags&START_TAIL_BUDGET))
                survive=fmaxf(.08f,survive*sqrtf(fminf(1.f,5.f*importance)));
            if(poolSample) survive=fmaxf(.85f,survive);
            survive=graphics::survival(params.shaders,survive,maximum(throughput)/eta2,scatterCount);
            if(random01(seed)>survive) break;
            throughput=throughput/survive;
        }
        if(giState==0) {
            const float proposal=giProposal>0.f?giProposal:prevPdf;
            giScratchStart(params.giCandidate[pixel],proposal*survive);
            giState=1;
        }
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

// Walk pass: one thread per queued start. Light-only starts (water glitter) trace their shadow ray here,
// so the whole frame has two trace call sites per loop (walk, shadowRay) and no primary-pass state.
template<bool GI_WALK>
SG void walkPass() {
    const unsigned index=optixGetLaunchIndex().x;
    if(!walkOrder::occupied(index,params.startCapacity,params.startCount[0],params.startCount[2])) return;
    const PathStart q=params.starts[index];
    const unsigned flags=(q.bits>>2)&1023u;
    const int band=int(q.bits&3u)-1, mode=int(q.bits>>12&3u);
    // The atomic queue position is a scheduling accident. Keep different
    // starts independent, but let a replay use the same random numbers.
    const unsigned branch=cameraDistance::branch(q.bits);
    unsigned seed=hash32(branch^hash32(q.pixel*0x9e3779b9u^unsigned(params.frame)*0x85ebca6bu));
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
        // Include the Fresnel weight of the camera split in the work
        // estimate. Both the guide and the weak branch still trace their
        // first segment. Never change reference paths or NRC training.
        const float importance=guide || reference || mode==1 || mode==3 ? 1.f :
                fminf(1.f,maximum(vec(q.weight[0],q.weight[1],q.weight[2])));
        result=walk<GI_WALK>(origin,dir,h,flags&START_TRACED,media,band,seed,maxScatter,
                    guide && params.albedo,skyNee,flags&START_DEMOD,mode,
                    guide && skyNee && params.dlssOn,q.pixel,!(flags&START_NOSUN),flags&START_SCATTERONLY,flags&START_FROTH,
                    cameraDistance::glass(q.bits),importance);
    }
    // (read again: kept from before the walk, the pixel and the weight would be part of every segment's saved state)
    const PathStart& done=params.starts[index];
    const V c=finite3(vec(done.weight[0],done.weight[1],done.weight[2])*result);
    audit::Path{}.hit(flags&START_LIGHT?audit::Glitter:audit::Total,result,gray(1.f),0,0.f,0.f);
    if(maximum(c)>0.f) {
        F4* a=params.accum+done.pixel;
        atomicAdd(&a->x,c.x); atomicAdd(&a->y,c.y); atomicAdd(&a->z,c.z);
        // Exactly the shadowed smooth-water glint, including the
        // transmission through a possible pane. Daylight never tags it.
        if((flags&START_LIGHT) && params.camera[C_SUN+1]<0.f)
            atomicAdd(&a->w,luminance(c));
    }
}
extern "C" __global__ void __raygen__walk() { walkPass<false>(); }
extern "C" __global__ void __raygen__walkGi() { walkPass<true>(); }

#endif
#include "live/resolve.cuh"
#endif
