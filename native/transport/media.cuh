#pragma once
// ---- spectral media
#include "../absorption.cuh"
#include "atmosphere_span.cuh"
// The dye in stained glass specifies transmission through one block.
// Clear glass, ice and biome water instead specify extinction per metre.
SG SP dyeExtinction(V extinctionRgb,const Wavelengths& w) {
    const V T=vec(expf(-extinctionRgb.x),expf(-extinctionRgb.y),expf(-extinctionRgb.z));
    const SP t=albedoSpectrum(OFF.rgbTable,T,w);
    SP s; for(int i=0;i<NW;++i) s.v[i]=-logf(fmaxf(t.v[i],1e-7f));
    return s;
}
// Non-negative loading selects the two-component angular law. Water
// shaders rescale the total scattering but preserve the component ratio.
// A phase program explicitly selects HG and owns its anisotropy.
struct MediumSpec { SP sigmaA, sigmaS; float g; float particles=-1.f; };
SG_OPTICAL void measuredWater(MediumSpec& r,unsigned m,const Wavelengths& w,float turbidity,bool scattering) {
    const auto p=aquatic::profile(m,turbidity);
    if(scattering) r.particles=p.particles;
#pragma unroll
    for(int i=0;i<NW;++i) {
        const auto c=aquatic::coefficients(p,w.l[i]);
        r.sigmaA.v[i]=c.absorption;
        r.sigmaS.v[i]=scattering?c.scattering:0.f;
    }
}
SG MediumSpec mediumSpectral(unsigned m,const Wavelengths& w) {
    MediumSpec r; r.sigmaA=sp(0.f); r.sigmaS=sp(0.f); r.g=0.f;
    const unsigned k=kind(m);
    if(k==3) {
        if(naturalWater()) measuredWater(r,m,w,OFF.waterTurbidity,OFF.volumes);
        else {
            const SP biome=absorption::spectrum(waterAbsorption(m),w);
            for(int i=0;i<NW;++i) {
                const float l=w.l[i];
                r.sigmaA.v[i]=fmaxf(pureWaterAbsorption(l),biome.v[i]);
                r.sigmaS.v[i]=OFF.volumes?OFF.waterTurbidity*(550.f/l)+.0017f*powf(500.f/l,4.32f):0.f;
            }
        }
        if(graphics::active(params.shaders,graphics::Water)) {
            graphics::Inputs in{};
            for(int i=0;i<NW;i++) {
                in.wavelength=w.l[i];
                in.value=vec(r.sigmaA.v[i],r.sigmaS.v[i],0.f);
                const V v=graphics::evaluate(params.shaders,graphics::Water,in);
                r.sigmaA.v[i]=clampf(v.x,0.f,100.f);
                r.sigmaS.v[i]=OFF.volumes?clampf(v.y,0.f,10.f):0.f;
            }
        }
        r.g=.8f;
        if(graphics::active(params.shaders,graphics::Phase)) {
            graphics::Inputs in{};
            r.particles=-1.f;
            in.value=gray(r.g);
            r.g=clampf(graphics::evaluate(params.shaders,graphics::Phase,in).x,-.98f,.98f);
        }
    } else if(k==LIQUID_DROP) {
        for(int i=0;i<NW;++i) r.sigmaA.v[i]=naturalWater()?aquatic::clear(w.l[i]).absorption:pureWaterAbsorption(w.l[i]);
    } else if(k==1 || k==2 || k==6) {
        r.sigmaA=k==2?dyeExtinction(extinction(m),w):absorption::spectrum(extinction(m),w);
    } else if(!k && OFF.volumes) {
        for(int i=0;i<NW;++i) r.sigmaS.v[i]=params.camera[C_HAZE]*powf(465.f/w.l[i],1.5f);
        r.g=.7f;
    }
    return r;
}
// ---- The atmosphere as a region of space (the same for camera paths, light paths and shadow rays):
//  - air haze: a sphere of HAZE_RANGE blocks around the camera (camera rays see it over that distance, as before);
//  - fine spray: bounded to the impact kernels, including light paths and unbounded rays;
//  - height fog: below its top (base density down to 1e-4) inside a sphere of FOG_RANGE blocks around the camera;
//  - water / glass escaping the traced geometry: openDepth() blocks along the ray (as before; only camera-side
//    strategies reach those vertices, see the escape weights).
// Light paths of the sun and sky start on a disc that covers the scene AND these spheres (bidir::makeLights), so
// every medium vertex a camera path can produce is also reachable from the lights.
// Medium the camera starts in: the snapshot's material word (biome-tinted water, glass, ice), else the flag.
SG unsigned cameraMediumOf() { return OFF.cameraMedium?OFF.cameraMedium:(params.camera[C_UNDERWATER]>.5f?3u:0u); }
SG bool hazeActive() { return OFF.volumes && params.camera[C_HAZE]>0.f && !(params.flags&SUN_ONLY); }
SG bool mistActive() { return OFF.volumes && params.waves.mist.count; }
SG bool bubblesActive() { return OFF.volumes && params.waves.bubbles.count; }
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
SG heightFog::Column fogColumn(V p,V d) {
    return {p.y-OFF.fogHeight,d.y,fmaxf(OFF.fogFalloff,.01f),OFF.fogDensity};
}
// Interval of the ray inside the fog region (in air): below the fog top and inside the fog sphere.
SG bool fogSpan(V p,V d,float tEnd,float& a,float& b) {
    return fogActive() && layerInterval(fogColumn(p,d),p,d,tEnd,a,b);
}
// Random numbers for the shared media code: a plain seed (path tracer) or the bidirectional samplers (Rng, primary
// sample space), all with next().
struct SeedRng { unsigned& s; float next() { return random01(s); } };
// One optical-depth draw per nonempty column, irrespective of its
// majorant or elevation. The segment may still end before the collision.
template<class R> SG float fogCollision(V p,V d,float tEnd,R& rng) {
    float a,b;
    if(!fogSpan(p,d,tEnd,a,b)) return heightFog::miss;
    return heightFog::sample(fogColumn(p,d),a,b,-log1pf(-rng.next()));
}
SG float heightDepth(V p,V d,float t0,float t1) {
    float a,b;
    if(t1<=t0 || !fogSpan(p,d,t1,a,b)) return 0.f;
    a=fmaxf(a,t0);
    return a<b?heightFog::depth(fogColumn(p,d),a,b):0.f;
}
// Fine spray is achromatic and conservative. All strategies must
// include its survival, even if they cannot themselves place a vertex
// there (equiangular lamps, shadow rays and manifold reconnections).
SG float fogDepth(V p,V d,float t0,float t1) {
    float tau=heightDepth(p,d,t0,t1);
    if(mistActive() && t1>t0) tau+=mist::depth(params.waves.mist,p+d*t0,d,t1-t0);
    return tau;
}

// Free flight through the current medium of one segment (shared by the path tracer and, through the same rules, the
// bidirectional core): scattering in the medium's span (water, glass, haze sphere) by spectral tracking (absorption
// analytic), the grey height fog by inverse sampling in its region. Invalid candidates (beyond their own region) are
// discarded before the earliest valid event is chosen: an expired haze candidate must not hide a fog collision.
// A local collision means droplets in air or entrained air in liquid.
// Both fields use an achromatic extinction and unit single-scatter albedo.
struct FreeFlight { float t; bool medium,fog,local; };
SG void applyPhase(Scatter& v,const MediumSpec& ms,bool fog=false,bool local=false,unsigned medium=0u) {
    v.aquatic=ms.particles>=0.f && !fog && !local;
    v.bubbles=local && kind(medium)==3;
    if(v.aquatic) v.particles=ms.particles;
    else v.g=v.bubbles?.845f:local?mist::anisotropy:fog?OFF.fogAnisotropy:ms.g; // g is a lamp proposal for bubbles
}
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
    const float limit=fminf(hit?tHit:1e30f,fminf(tScatter,tFog));
    float tLocal=1.e30f;
    if(!medium && mistActive()) tLocal=mist::collision(params.waves.mist,o,d,limit,rng);
    else if(kind(medium)==3 && bubblesActive())
        tLocal=mist::collision(params.waves.bubbles,o,d,fminf(b,limit),rng);
    const bool local=tLocal<1.e30f;
    const bool inMedium=local || fminf(tScatter,tFog)<1.e30f;
    const bool fog=!local && inMedium && tFog<tScatter;
    const float travel=local?tLocal:limit;
    const float span=fmaxf(0.f,fminf(travel,b)-a);
    if constexpr(NW==1) {
        // The only channel samples itself. Both scattering survival and
        // collision densities cancel, including when another medium wins.
        beta=beta*spExp(ms.sigmaA*(-span));
        return {travel,inMedium,fog,local};
    }
    // weight: analytic absorption, and the scattering survival / collision density over its pdf
    const SP Ta=spExp(ms.sigmaA*(-span)), S=spExp(ms.sigmaS*(-span));
    float pdf=0.f;
    if(inMedium && !fog && !local) {
        for(int i=0;i<NW;++i) pdf+=pick.v[i]*ms.sigmaS.v[i]*S.v[i];
        beta=beta*ms.sigmaS*Ta*S*(1.f/fmaxf(pdf,1e-30f));
    } else if(mass>0.f && spMax(ms.sigmaS)>0.f) {
        for(int i=0;i<NW;++i) pdf+=pick.v[i]*S.v[i];
        beta=beta*Ta*S*(1.f/fmaxf(pdf,1e-30f));
    } else beta=beta*Ta;
    return {travel,inMedium,fog,local};
}
// Joint first-event densities, one per competing scattering law.
// The spectral channel mixture determines survival in haze or water.
// The two grey fields are independent, so all include both survivals.
struct FlightPdf {
    float medium, layer, local;
    float rhoLayer, rhoLocal, greyT;
};
SG FlightPdf flightPdf(const MediumSpec& ms,unsigned medium,V o,V d,bool hit,float tHit,
                       const SP& beta,const Wavelengths& w,float t) {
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
    float rho=0.f,local=0.f,tau=0.f;
    if(!medium) {
        float fa,fb;
        if(fogSpan(o,d,hit?tHit:1.e30f,fa,fb) && t>=fa && t<fb) rho=fogAt(o+d*t);
        tau=heightDepth(o,d,0.f,t);
        if(mistActive()) tau+=mist::depth<mist::Extra::Density>(params.waves.mist,o,d,t,&local);
    } else if(kind(medium)==3 && bubblesActive()) {
        tau=mist::depth<mist::Extra::Density>(params.waves.bubbles,o,d,fminf(t,b),&local);
        if(t>=b) local=0.f;
    }
    const float T=expf(-tau);
    return {collide*T,rho*T*survive,local*T*survive,rho,local,T};
}
