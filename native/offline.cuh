#pragma once
// Offline integrators shared by the GPU (OptiX raygen in pathtrace.cu) and the CPU workers (offline.cpp,
// Embree). Tracing goes through a Tracer: `Hit closest(V o,V d,float tmax) const` (alpha cutouts already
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
SG Interface interfaceSpectral(V dir,V ng,V point,unsigned material,Boundary b,float lambda,float time) {
    V face=dot3(dir,ng)<0.f?ng:-ng;
    V optical=kind(material)==3?waterNormal(face,point,time):face;
    const float ni=b.from?spectralIndex(b.from,lambda):1.f, nt=b.to?spectralIndex(b.to,lambda):1.f;
    Interface f=solveInterface(dir,optical,ni,nt);
    if(dot3(dir,optical)>-.001f || dot3(f.reflected,face)<=0.f || (f.fresnel<1.f && dot3(f.refracted,face)>=0.f))
        f=solveInterface(dir,face,ni,nt);
    return f;
}

// ---- spectral media
SG SP spectralTransmissionPerBlock(V extinctionRgb,const Wavelengths& w) {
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
SG float fogAt(V p) {
    if(!OFF.volumes || OFF.fogDensity<=0.f) return 0.f;
    return OFF.fogDensity*expf(-fmaxf(0.f,p.y-OFF.fogHeight)/fmaxf(OFF.fogFalloff,.01f));
}
// Distance along a ray (from p, direction d) beyond which the height fog is negligible (1e-4 of the base).
SG float fogReach(V p,V d,float tmax) {
    if(!OFF.volumes || OFF.fogDensity<=0.f) return 0.f;
    const float top=OFF.fogHeight+9.2f*fmaxf(OFF.fogFalloff,.01f);
    if(p.y>=top && d.y>=0.f) return 0.f;
    if(d.y>1e-4f) return fminf(tmax,(top-p.y)/d.y);
    return tmax;
}
// Ratio tracking of the grey fog between p and p + d*t (majorant = fogDensity, an upper bound).
SG float fogTransmittance(V p,V d,float t,unsigned& seed) {
    const float reach=fogReach(p,d,t);
    if(reach<=0.f) return 1.f;
    const float maj=OFF.fogDensity;
    float T=1.f, s=0.f;
    for(int i=0;i<4096;++i) {
        s-=logf(1.f-random01(seed))/maj;
        if(s>=reach) break;
        T*=1.f-fogAt(p+d*s)/maj;
        if(T<1e-3f) { if(random01(seed)>.5f) return 0.f; T*=2.f; }   // roulette, compensated
    }
    return T;
}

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

struct OfflineAov { V albedo, normal, position; bool valid; };
struct PathState {
    V o,d; SP beta; Wavelengths w; Media media;
    V prevPos; float prevPdf, prevCount; int prevCell, depth;
    unsigned flags;       // 1 bent since the last vertex (light sampling cannot produce it), 2 camera path,
                          // 4 last segment (collect only), 8 delta since the camera (AOV not yet taken)
};
constexpr unsigned PATH_BENT=1u, PATH_CAMERA=2u, PATH_LAST=4u, PATH_SPECULAR=8u;
// Manifold sampling ownership: the last vertex was under water with manifold NEE on (16), and since then exactly
// one refraction out through the water surface happened (32). Such a path reaching the sun belongs to mneeSun().
constexpr unsigned PATH_MNEE=16u, PATH_REFRACT1=32u;
constexpr int OFFLINE_STACK=6;

SG float misWeight(float a,float b) { a*=a; b*=b; return a+b>0.f?a/(a+b):0.f; }
// Offline rays reach across the whole snapshot (the real-time FAR_RAY = 320 would cut off light paths from the
// infinite-light disc and distant geometry); RAY_INFINITE marks connections to the sun / sky.
constexpr float RAY_INFINITE=1e20f;
SG float offlineFar() { return fmaxf(FAR_RAY,2.f*OFF.sceneRadius+32.f); }
// Medium the camera starts in: the snapshot's material word (biome-tinted water, glass, ice), else the flag.
SG unsigned cameraMediumOf() { return OFF.cameraMedium?OFF.cameraMedium:(params.camera[C_UNDERWATER]>.5f?3u:0u); }

// Transmittance of a shadow segment (light sampling): media along the way, thin films pass, dielectrics
// stop it (their light belongs to BSDF paths).
template<class T>
SG SP shadowSpectral(const T& tracer,V o,V d,float limit,Media media,const Wavelengths& w,unsigned& seed) {
    SP Tr=sp(1.f);
    const bool finite=limit<RAY_INFINITE;
    const V end=o+d*limit;                 // fixed end point: film offsets must not push it onto the light
    for(int i=0;i<64;++i) {
        Hit h=tracer.closest(o,d,limit);
        const float seg=h.t>=0.f?h.t:(finite?limit:openDepth(media.current));
        const MediumSpec m=mediumSpectral(media.current,w);
        Tr=Tr*spExp((m.sigmaA+m.sigmaS)*(-seg));
        if(!media.current) Tr=Tr*fogTransmittance(o,d,h.t>=0.f?h.t:(finite?limit:1e4f),seed);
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
    return sp(0.f);
}


// ---- Specular manifold sampling of sunlight through the (wavy) water surface into a vertex under water.
// Unbiased SMS (Zeltner, Georgiev, Jakob 2020): Newton's method on the surface point X where the refracted sun ray
// passes through p, started from random points around the flat-water solution; 1/p(X) is estimated by Bernoulli
// trials (independent restarts until X is found again; capped at 64 trials). The irradiance of the refracted beam
// at p follows from the area ratio between the water plane and the receiver plane (finite differences of the
// mapping X -> landing point), so focusing by the waves (caustics, god rays in the volume) is exact per solution.
// Returns the radiance factor value(wo,wi) * E / |N.wi| * (trials); the caller divides by the strategy pdf.
constexpr float MNEE_MIN_SUN=.05f;      // sun elevation (sin) below which BSDF sampling keeps these paths
SG bool mneeResidual(V p,V toSun,float yw,float x,float z,float n,float time,V& t,float& F) {
    const V X=vec(x,yw,z);
    const V nrm=waterNormal(vec(0.f,1.f,0.f),X,time);
    const Interface f=solveInterface(-toSun,nrm,1.f,n);
    if(f.fresnel>=1.f) return false;
    t=f.refracted; F=f.fresnel;
    return true;
}
SG bool mneeSolve(V p,V toSun,float yw,float n,float time,float& x,float& z) {
    for(int it=0;it<24;++it) {
        V t; float F;
        if(!mneeResidual(p,toSun,yw,x,z,n,time,t,F)) return false;
        const V d=unit(p-vec(x,yw,z)), r=t-d;
        if(r.x*r.x+r.y*r.y+r.z*r.z<1e-11f) return true;
        const float h=1e-3f;
        V tx,tz; float Fx,Fz;
        if(!mneeResidual(p,toSun,yw,x+h,z,n,time,tx,Fx) || !mneeResidual(p,toSun,yw,x,z+h,n,time,tz,Fz)) return false;
        const V rx=tx-unit(p-vec(x+h,yw,z)), rz=tz-unit(p-vec(x,yw,z+h));
        const float a=(rx.x-r.x)/h, b=(rz.x-r.x)/h, c=(rx.z-r.z)/h, e=(rz.z-r.z)/h, det=a*e-b*c;
        if(fabsf(det)<1e-14f) return false;
        float dx=(e*r.x-b*r.z)/det, dz=(-c*r.x+a*r.z)/det;
        const float len=sqrtf(dx*dx+dz*dz);
        if(len>.5f) { dx*=.5f/len; dz*=.5f/len; }
        x-=dx; z-=dz;
    }
    return false;
}
// Landing point on the plane (p, N) of the refracted sun ray through the surface point (x, yw, z).
SG bool mneeLanding(V p,V N,V toSun,float yw,float x,float z,float n,float time,V& q) {
    V t; float F;
    if(!mneeResidual(p,toSun,yw,x,z,n,time,t,F)) return false;
    const V X=vec(x,yw,z);
    const float den=dot3(N,t);
    if(fabsf(den)<1e-6f) return false;
    q=X+t*(dot3(N,p-X)/den);
    return true;
}
template<class T>
SG SP mneeSun(const T& tracer,V p,const Scatter& vertex,V ng,const Wavelengths& w,const KeyLight& key,unsigned& seed,unsigned waterMedium) {
    if(!key.sun || key.dir.y<MNEE_MIN_SUN) return sp(0.f);
    const V toSun=sampleCone(key.dir,key.cosMax,seed);
    const float n=spectralIndex(3u,w.l[0]), time=params.camera[C_TIME];
    const Interface flat=solveInterface(-toSun,vec(0.f,1.f,0.f),1.f,n);
    if(flat.fresnel>=1.f) return sp(0.f);
    const V t0=flat.refracted;
    // The water surface above p along the flat refraction (back toward the sun).
    const V up0=vertex.medium?p:offsetPoint(p,ng,-t0);
    Hit hs=tracer.closest(up0,-t0,offlineFar());
    float yw=up0.y-t0.y*hs.t;
    if(hs.t<0.f || kind(materialOf(hs))!=3) {
        // the flat-water guess is blocked: find the surface straight above (waves may still connect)
        const V upV=vertex.medium?p:offsetPoint(p,ng,vec(0.f,1.f,0.f));
        hs=tracer.closest(upV,vec(0.f,1.f,0.f),offlineFar());
        if(hs.t<0.f || kind(materialOf(hs))!=3) return sp(0.f);
        yw=upV.y+hs.t;
    }
    if(yw<=p.y) return sp(0.f);
    const float s0=(p.y-yw)/t0.y;
    const V X0=p-t0*s0;
    const float R0=.3f+.1f*(yw-p.y);
    float x=X0.x, z=X0.z;
    {
        const float r=R0*sqrtf(random01(seed)), phi=2.f*PI*random01(seed);
        x+=r*cosf(phi); z+=r*sinf(phi);
    }
    if(!mneeSolve(p,toSun,yw,n,time,x,z)) return sp(0.f);
    // Bernoulli trials: restarts until the same solution is found again (E[k] = 1/p).
    float k=1.f;
    // Untruncated geometric trials (a cap K would keep only 1-(1-p)^K of the root's contribution); the bound below
    // is a runaway guard far beyond any practical root probability.
    for(int trial=0;trial<65535;++trial) {
        const float r=R0*sqrtf(random01(seed)), phi=2.f*PI*random01(seed);
        float x2=X0.x+r*cosf(phi), z2=X0.z+r*sinf(phi);
        if(mneeSolve(p,toSun,yw,n,time,x2,z2) && (x2-x)*(x2-x)+(z2-z)*(z2-z)<1e-6f) break;
        k+=1.f;
    }
    const V X=vec(x,yw,z);
    V wi=X-p; const float dist=sqrtf(dot3(wi,wi));
    if(!(dist>1e-5f)) return sp(0.f);
    wi=wi*(1.f/dist);
    const BsdfEval e=evalScatter(vertex,wi);
    if(maximum(e.value)<=0.f) return sp(0.f);
    // p sees the water surface at X (nothing in between)
    const V from=vertex.medium?p:offsetPoint(p,ng,wi);
    const Hit hx=tracer.closest(from,wi,dist*1.01f+1e-3f);
    if(hx.t<0.f || fabsf(hx.t-dist)>2e-3f*fmaxf(1.f,dist) || kind(materialOf(hx))!=3) return sp(0.f);
    // X sees the sun
    const SP Tair=shadowSpectral(tracer,X+vec(0.f,2e-3f,0.f),toSun,RAY_INFINITE,Media{0u,0u},w,seed);
    if(spZero(Tair)) return sp(0.f);
    V tX; float F;
    if(!mneeResidual(p,toSun,yw,x,z,n,time,tX,F)) return sp(0.f);
    // beam compression: receiver plane through p (surface: geometric normal; medium: across the beam)
    const V N=vertex.medium?wi:ng;
    const float h=1e-3f;
    V q0,qx,qz;
    if(!mneeLanding(p,N,toSun,yw,x,z,n,time,q0) || !mneeLanding(p,N,toSun,yw,x+h,z,n,time,qx) ||
       !mneeLanding(p,N,toSun,yw,x,z+h,n,time,qz)) return sp(0.f);
    const float area=fabsf(dot3(cross3((qx-q0)*(1.f/h),(qz-q0)*(1.f/h)),N));
    if(!(area>1e-8f)) return sp(0.f);
    const MediumSpec water=mediumSpectral(waterMedium,w);      // the actual (biome-tinted) water of this vertex
    const SP Tw=spExp((water.sigmaA+water.sigmaS)*(-dist));
    const float cosN=fmaxf(fabsf(dot3(N,wi)),1e-4f);
    SP c=unboundedSpectrum(OFF.rgbTable,e.value,w)*unboundedSpectrum(OFF.rgbTable,key.E,w)*Tw*Tair*
         (toSun.y*(1.f-F)/area/cosN*k);
    // The root depends on the wavelength with water dispersion: only the hero is valid. Applied once: a packet
    // that already collapsed (secondary pdf 0) carries the hero weight through its pdf.
    if(OFF.waterDispersion && !singleWavelength(w)) { for(int i=1;i<NW;++i) c.v[i]=0.f; c.v[0]*=float(NW); }
    return c;
}

// One camera sample: RGB estimate of the radiance arriving along (o, d).
template<class T>
SG V offlineSample(const T& tracer,V o,V d,Media media,unsigned& seed,OfflineAov* aov) {
    const LightPick lights=lightStrategies();
    const int nl=max(1,OFF.lightSamples);
    const bool bsdfOnly=OFF.clampRadiance==-1.f, lightOnly=OFF.clampRadiance==-2.f;   // MIS checks
    const KeyLight key=keyLight();
    PathState stack[OFFLINE_STACK];
    int top=0, budget=OFF.splitBudget;
    stack[top++]={o,d,sp(1.f),sampleWavelengths(random01(seed)),media,o,0.f,1.f,-1,0,PATH_CAMERA|PATH_SPECULAR};
    V rgb=gray(0.f);
    while(top>0) {
        PathState s=stack[--top];
        for(int events=0;;++events) {
            // no deterministic event cap: very long chains end by compensated roulette (unbiased)
            if(events>=4096) { if(random01(seed)>=.95f) break; s.beta=s.beta*(1.f/.95f); }
            Hit h=tracer.closest(s.o,s.d,offlineFar());
            const bool hit=h.t>=0.f;
            // ---- free flight through the current medium: scattering only is sampled (spectral tracking,
            // the wavelength picked in proportion to the throughput); absorption is applied analytically.
            const MediumSpec ms=mediumSpectral(s.media.current,s.w);
            const float tmax=hit?h.t:openDepth(s.media.current);
            float tScatter=1e30f; int c=0;
            SP pick; float mass=0.f;
            for(int i=0;i<NW;++i) { pick.v[i]=s.w.pdf[i]>0.f?fmaxf(s.beta.v[i],0.f):0.f; mass+=pick.v[i]; }
            if(mass>0.f) {
                for(int i=0;i<NW;++i) pick.v[i]/=mass;
                const float u=random01(seed);
                float acc=0.f; c=NW-1;
                for(int i=0;i<NW;++i) { acc+=pick.v[i]; if(u<acc) { c=i; break; } }
                if(ms.sigmaS.v[c]>0.f) tScatter=-logf(1.f-random01(seed))/ms.sigmaS.v[c];
            }
            // grey height fog in air: delta tracking with the base density as majorant
            float tFog=1e30f;
            if(!s.media.current) {
                const float reach=fogReach(s.o,s.d,hit?h.t:1e4f);
                float t=0.f;
                for(int i=0;i<4096 && reach>0.f;++i) {
                    t-=logf(1.f-random01(seed))/OFF.fogDensity;
                    if(t>=reach) break;
                    if(random01(seed)*OFF.fogDensity<fogAt(s.o+s.d*t)) { tFog=t; break; }
                }
            }
            // Escaping rays: haze/water exist over openDepth, the height fog up to its top (as in shadow rays).
            const float tmaxFog=hit?h.t:1e4f;
            const float tc=fminf(tScatter,tFog);
            const bool inMedium=tFog<tScatter?tFog<tmaxFog:tScatter<tmax;
            const float travel=inMedium?tc:tmax, hz=fminf(travel,tmax);
            {
                // weight: analytic absorption, and the scattering survival / collision density over its pdf
                SP Ta=spExp(ms.sigmaA*(-hz)), S=spExp(ms.sigmaS*(-hz));
                float pdf=0.f;
                if(tScatter<tFog && inMedium) {
                    for(int i=0;i<NW;++i) pdf+=pick.v[i]*ms.sigmaS.v[i]*S.v[i];
                    s.beta=s.beta*ms.sigmaS*Ta*S*(1.f/fmaxf(pdf,1e-30f));
                } else if(mass>0.f && spMax(ms.sigmaS)>0.f) {
                    for(int i=0;i<NW;++i) pdf+=pick.v[i]*S.v[i];
                    s.beta=s.beta*Ta*S*(1.f/fmaxf(pdf,1e-30f));
                } else s.beta=s.beta*Ta;
            }
            Scatter vertex;
            V p;
            if(inMedium) {
                p=s.o+s.d*travel;
                vertex.medium=true; vertex.wo=-s.d;
                vertex.g=tScatter<tFog?ms.g:OFF.fogAnisotropy;
                s.flags&=~PATH_SPECULAR;
            } else {
                if(!hit) {
                    // escape: sky and sun, each weighted against its light-sampling strategy
                    const bool bent=s.flags&PATH_BENT, first=(s.flags&PATH_CAMERA) && s.depth==0;
                    V sky=skyRadiance(s.d);
                    float wSky=1.f, wSun=1.f;
                    if(!first && !bent && lights.env) wSky=misWeight(s.prevCount*s.prevPdf,nl*lights.pEnv*envPdf(s.d));
                    if(!first && !bent && lights.sun) wSun=misWeight(s.prevCount*s.prevPdf,nl*lights.pSun/key.solid);
                    if(bsdfOnly) wSky=wSun=1.f;
                    if(lightOnly && !first && !bent) wSky=wSun=0.f;
                    if((s.flags&PATH_MNEE) && (s.flags&PATH_REFRACT1)) wSun=0.f;          // owned by mneeSun()
                    // Each light is spectralised on its own before the MIS-weighted sum (the RGB->spectrum map is
                    // not linear, so S(a)+S(b) != S(a+b)); light sampling does the same per light.
                    SP Ls=unboundedSpectrum(OFF.rgbTable,(params.flags&SUN_ONLY)&&!first?gray(0.f):sky,s.w)*wSky;
                    if(!s.media.current) Ls=Ls+unboundedSpectrum(OFF.rgbTable,keyRadiance(key,s.d),s.w)*wSun;
                    rgb=rgb+spectrumToRgb(s.beta*Ls,s.w);
                    break;
                }
                Surface sf=unpack(h,s.o,s.d);
                const bool front=dot3(s.d,sf.ng)<0.f;
                if(kind(sf.material)==5 && front) {
                    float wE=1.f;
                    if(s.depth>0 && !(s.flags&PATH_BENT) && lights.emitters) {
                        const int index=emitterIndexOf(sf.instance,sf.quad);
                        if(index>=0) {
                            const V span=sf.point-s.prevPos;
                            const float d2=dot3(span,span), cosL=fabsf(dot3(s.d,sf.ng));
                            const Emitter& e=params.emitters[index];
                            const float pa=emitterChoice(s.prevCell,index)/fmaxf(e.corner.w,1e-12f);
                            wE=misWeight(s.prevCount*s.prevPdf,nl*lights.pEmitters*pa*d2/fmaxf(cosL,1e-6f));
                        }
                        if(bsdfOnly) wE=1.f;
                        if(lightOnly) wE=0.f;
                    }
                    rgb=rgb+spectrumToRgb(s.beta*unboundedSpectrum(OFF.rgbTable,sf.emission*wE,s.w),s.w);
                }
                if(s.flags&PATH_LAST) break;
                const bool opaque=!transmissive(sf.material) || (sf.coverage>0.f && random01(seed)<sf.coverage);
                if(!opaque) {
                    if(thinFilm(sf.material)) {
                        if(random01(seed)<filmInterface(s.d,sf.ng).fresnel) { s.d=s.d-sf.ng*(2.f*dot3(s.d,sf.ng)); s.flags|=PATH_BENT; s.flags&=~(PATH_MNEE|PATH_REFRACT1); }
                        else {
                            s.beta=s.beta*albedoSpectrum(OFF.rgbTable,sf.albedo,s.w);
                            if(!(s.flags&PATH_REFRACT1)) s.flags&=~PATH_MNEE;   // a film under water: not a manifold path
                        }
                    } else {
                        Boundary b=boundary(s.media,sf.material,front,sf.contact);
                        // Fresnel per wavelength for the reflection weights; the hero decides.
                        Interface f=interfaceSpectral(s.d,sf.ng,sf.point,sf.material,b,s.w.l[0],params.camera[C_TIME]);
                        const bool disp=dispersive(b.from,b.to);
                        if(random01(seed)<f.fresnel) {
                            if(disp && !singleWavelength(s.w))
                                for(int i=1;i<NW;++i) {
                                    const Interface fi=interfaceSpectral(s.d,sf.ng,sf.point,sf.material,b,s.w.l[i],params.camera[C_TIME]);
                                    s.beta.v[i]*=fi.fresnel/fmaxf(f.fresnel,1e-6f);
                                }
                            s.d=f.reflected;
                        } else {
                            if(disp) terminateSecondary(s.w);
                            s.d=f.refracted; s.media=b.next;
                            s.beta=s.beta*(f.eta*f.eta);         // radiance across the interface
                            if((s.flags&PATH_MNEE) && !(s.flags&PATH_REFRACT1) && kind(sf.material)==3 && kind(b.from)==3 && !b.to && fabsf(sf.ng.y)>.92f) s.flags|=PATH_REFRACT1;
                            else s.flags&=~(PATH_MNEE|PATH_REFRACT1);
                        }
                        if(dot3(s.d,f.reflected)>.9999f) s.flags&=~(PATH_MNEE|PATH_REFRACT1);   // reflection
                        s.flags|=PATH_BENT;
                    }
                    s.o=offsetPoint(sf.point,sf.ng,s.d);
                    if(events>256) { if(random01(seed)>.9f) break; s.beta=s.beta*(1.f/.9f); }
                    continue;
                }
                p=sf.point;
                vertex.medium=false; vertex.wo=-s.d; vertex.bsdf=makeBsdf(sf,vertex.wo);
                if(aov && (s.flags&PATH_SPECULAR) && !aov->valid) {
                    const Bsdf& m=vertex.bsdf;
                    aov->albedo=m.diffuse+specularAlbedo(m.f0,sqrtf(m.alpha),fabsf(dot3(m.ns,vertex.wo)));
                    aov->normal=m.ns; aov->position=sf.point; aov->valid=true;
                }
                if(vertex.bsdf.alpha>.0025f) s.flags&=~PATH_SPECULAR;
            }
            // ---- light sampling (nl samples, one strategy each)
            const V ng=vertex.medium?gray(0.f):vertex.bsdf.ng;
            const int cell=lightCellOf(p);
            const float splitHere=(s.depth<OFF.splitDepth)?float(max(1,OFF.bsdfSplits)):1.f;
            for(int k=0;k<(bsdfOnly?0:nl);++k) {
                const float u=random01(seed);
                V wi, Le; float pdfLight=0.f, limit=RAY_INFINITE;
                V origin=p, shadowDir=gray(0.f);
                if(lights.sun && u<lights.pSun) {
                    if(s.media.current) {
                        // Straight from a medium the sun is unreachable; under water, manifold sampling finds the
                        // refracted connection (these paths are then not counted by BSDF sampling, see PATH_MNEE).
                        if(OFF.manifold && kind(s.media.current)==3) {
                            const SP c=mneeSun(tracer,p,vertex,ng,s.w,key,seed,s.media.current);
                            if(!spZero(c)) rgb=rgb+spectrumToRgb(s.beta*c*(1.f/(nl*lights.pSun)),s.w);
                        }
                        continue;
                    }
                    wi=sampleCone(key.dir,key.cosMax,seed); Le=key.E*(1.f/key.solid); pdfLight=lights.pSun/key.solid;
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
                } else continue;
                if(!(pdfLight>0.f) || maximum(Le)<=0.f) continue;
                if(!vertex.medium && limit>=RAY_INFINITE) origin=offsetPoint(p,ng,wi);
                const BsdfEval e=evalScatter(vertex,wi);
                if(maximum(e.value)<=0.f) continue;
                const float w=lightOnly?1.f:misWeight(nl*pdfLight,splitHere*e.pdf);
                const SP Tr=shadowSpectral(tracer,origin,limit<RAY_INFINITE?shadowDir:wi,limit,s.media,s.w,seed);
                if(spZero(Tr)) continue;
                const SP f=vertex.medium?sp(e.value.x):unboundedSpectrum(OFF.rgbTable,e.value,s.w);
                const SP L=unboundedSpectrum(OFF.rgbTable,Le,s.w);
                rgb=rgb+spectrumToRgb(s.beta*f*L*Tr*(w/(nl*pdfLight)),s.w);
            }
            // ---- continuation: splitting x roulette, realised by stochastic rounding (unbiased)
            ++s.depth;
            if(OFF.maxDepth>0 && s.depth>=OFF.maxDepth) s.flags|=PATH_LAST;
            float q=splitHere;
            if(s.depth>=OFF.rrDepth) q*=fminf(1.f,spMax(s.beta));
            q=fminf(q,float(1+min(budget,OFFLINE_STACK-top)));
            int n=int(q); if(random01(seed)<q-n) ++n;
            if(n<=0 || !(q>0.f)) break;
            const PathState base=s;
            bool continued=false;
            for(int b=0;b<n;++b) {
                PathState next=base;
                V wi; float pdf;
                SP fspec;
                if(vertex.medium) {
                    wi=sampleHenyeyGreenstein(base.d,vertex.g,seed);
                    pdf=henyeyGreenstein(dot3(base.d,wi),vertex.g);
                    fspec=sp(1.f);
                } else {
                    if(!sampleBsdf(vertex.bsdf,vertex.wo,seed,wi)) continue;
                    const BsdfEval e=evalBsdf(vertex.bsdf,vertex.wo,wi);
                    if(!(e.pdf>0.f) || maximum(e.value)<=0.f) continue;
                    pdf=e.pdf;
                    fspec=unboundedSpectrum(OFF.rgbTable,e.value,base.w)*(1.f/e.pdf);
                }
                next.beta=base.beta*fspec*(1.f/q);
                next.d=wi; next.o=vertex.medium?p:offsetPoint(p,ng,wi);
                next.prevPos=p; next.prevPdf=pdf; next.prevCount=splitHere; next.prevCell=cell;
                next.flags&=~(PATH_BENT|PATH_MNEE|PATH_REFRACT1);
                // ownership only where mneeSun can produce the path: the sun (not the moon), above its low limit
                if(OFF.manifold && kind(base.media.current)==3 && key.sun && key.dir.y>=MNEE_MIN_SUN) next.flags|=PATH_MNEE;
                if(!continued) { s=next; continued=true; }
                else if(top<OFFLINE_STACK && budget>0) { stack[top++]=next; --budget; }
            }
            if(!continued) break;
        }
    }
    return rgb;
}
