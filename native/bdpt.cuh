#pragma once
// Bidirectional light transport core shared by the CPU workers (bidir.h, offline.cpp) and the GPU programs
// (offline.cu): subpath tracing, all connection strategies with the recursive VCM MIS quantities, light tracing,
// emission, and the PSSMLT evaluation. Storage goes through small sink / container templates, so the same code
// runs with std::vector on the CPU and with fixed local arrays or global buffers on the GPU.
// (See bidir.h for the estimators, their classes and the merging rules.)

namespace bidir {

constexpr int MAX_VERTICES = 1<<30;      // no length cap: deep subpaths end by compensated roulette (deepRoulette)
constexpr int DEEP_VERTICES = 64;
template<class St,class S> bool deepRoulette(St& st,S& rng) {
    if (st.len<DEEP_VERTICES) return true;
    if (rng.next()>=.95f) return false;
    st.beta=st.beta*(1.f/.95f);
    return true;
}

struct Rng {
    unsigned s;
    float next() { return random01(s); }
    unsigned seed() { return hash32(s += 0x9e3779b9u); }
};
// Primary sample space for PSSMLT: values are mutated lazily (Kelemen et al. 2002, as in pbrt-v3).
// ------------------------------------------------------------------ scene helpers
inline SP spec(V rgb,const Wavelengths& w) { return unboundedSpectrum(OFF.rgbTable,rgb,w); }
inline V toRgb(const SP& s,const Wavelengths& w) { return spectrumToRgb(spFinite(s),w); }

struct Camera {
    V pos,fwd,right,up; float tanY=1.f,aspect=1.f,plane=1.f; int W=1,H=1;
    void init() {
        pos=read3(params.camera); fwd=read3(params.camera+3); right=read3(params.camera+6); up=read3(params.camera+9);
        tanY=params.camera[12]; aspect=params.camera[13]; W=params.width; H=params.height; plane=H/(2.f*tanY);
    }
    bool raster(V p,float& px,float& py) const {
        const V rel=p-pos; const float z=dot3(rel,fwd);
        if (z<=1e-5f) return false;
        px=(dot3(rel,right)/(z*tanY*aspect)+1.f)*.5f*W;
        py=(dot3(rel,up)/(z*tanY)+1.f)*.5f*H;
        return px>=0.f && py>=0.f && px<W && py<H;
    }
    // Pixel-area pdf of a direction (image plane at `plane` pixels): (plane/cos)^2 / cos.
    float pixelPdfW(V dir) const { const float c=dot3(fwd,dir); return c>0.f?(plane/c)*(plane/c)/c:0.f; }
};

struct Lights {
    KeyLight key; bool sun=false, env=false, emit=false;
    float pSun=0.f, pEnv=0.f, pEmit=0.f;
    V center; float radius=1.f;
};
inline Lights makeLights(V center,float radius) {
    Lights L; const LightPick s=lightStrategies();
    L.key=keyLight(); L.sun=s.sun; L.env=s.env; L.emit=s.emitters;
    L.pSun=s.pSun; L.pEnv=s.pEnv; L.pEmit=s.pEmitters; L.center=center; L.radius=radius;
    return L;
}
inline float emitterPick(const Lights& L,int i) { return L.pEmit*globalEmitterProbability(i); }
inline void concentric(float u1,float u2,float& x,float& y) {
    const float a=2.f*u1-1.f, b=2.f*u2-1.f;
    if (a==0.f && b==0.f) { x=y=0.f; return; }
    float r,phi;
    if (fabsf(a)>fabsf(b)) { r=a; phi=(PI/4.f)*(b/a); } else { r=b; phi=PI/2.f-(PI/4.f)*(a/b); }
    x=r*cosf(phi); y=r*sinf(phi);
}
inline V cosineHemisphere(V n,float u1,float u2) {
    const float r=sqrtf(u1), phi=2.f*PI*u2;
    const Frame f=frameOf(n);
    return toWorld(f,vec(r*cosf(phi),r*sinf(phi),sqrtf(fmaxf(0.f,1.f-u1))));
}

struct Emission { V origin,dir; SP Le; float emissionPdfW,directPdfA,cosLight; bool finite; unsigned medium; };
// Medium a lamp emits into: under a water surface (first hit straight up is a water face seen from below) the
// light path starts in that (biome-tinted) water, else in air. Water faces next to a lamp are culled by the game,
// so the path would otherwise never enter the water.
template<class T> unsigned emitterMedium(const T& tracer,V point,V n) {
    const V o=point+n*2e-3f, up=vec(0.f,1.f,0.f);
    const Hit h=tracer.closest(o,up,offlineFar());
    if (h.t<0.f) return 0u;
    const Surface sf=unpack(h,o,up);
    return kind(sf.material)==3 && dot3(up,sf.ng)>0.f ? sf.material : 0u;
}
// Starts a light subpath: light chosen by the strategy probabilities (emitters by power).
template<class T,class S> bool emit(const T& tracer,const Lights& L,S& rng,const Wavelengths& w,Emission& e) {
    e.medium=0u;
    const float u=rng.next();
    if (L.sun && u<L.pSun) {
        unsigned sd=rng.seed();
        const V toSun=sampleCone(L.key.dir,L.key.cosMax,sd);
        const V Le=keyRadiance(L.key,toSun);
        if (maximum(Le)<=0.f) return false;
        float dx,dy; concentric(rng.next(),rng.next(),dx,dy);
        const Frame f=frameOf(toSun);
        e.origin=L.center+toSun*L.radius+(f.t*dx+f.b*dy)*L.radius;
        e.dir=-toSun; e.Le=spec(Le,w);
        const float pdfW=L.pSun/L.key.solid;
        e.directPdfA=pdfW; e.emissionPdfW=pdfW/(PI*L.radius*L.radius); e.cosLight=1.f; e.finite=false;
        return true;
    }
    if (L.env && u<L.pSun+L.pEnv) {
        unsigned sd=rng.seed(); V toSky, Le; float pdf;
        if (!sampleEnv(sd,toSky,Le,pdf) || !(pdf>0.f)) return false;
        float dx,dy; concentric(rng.next(),rng.next(),dx,dy);
        const Frame f=frameOf(toSky);
        e.origin=L.center+toSky*L.radius+(f.t*dx+f.b*dy)*L.radius;
        e.dir=-toSky; e.Le=spec(Le,w);
        const float pdfW=L.pEnv*pdf;
        e.directPdfA=pdfW; e.emissionPdfW=pdfW/(PI*L.radius*L.radius); e.cosLight=1.f; e.finite=false;
        return true;
    }
    if (!L.emit) return false;
    const int index=min(params.emitterCount-1,upperBound(OFF.emitterCdf,params.emitterCount,rng.next()));
    const Emitter& em=params.emitters[index];
    V point,n; float tu,tv;
    emitterPoint(em,rng.next(),rng.next(),rng.next(),point,tu,tv,n);
    const V Le=emitterRadiance(em,tu,tv);
    if (maximum(Le)<=0.f) return false;
    const V d=cosineHemisphere(n,rng.next(),rng.next());
    const float c=dot3(d,n);
    if (c<=1e-6f) return false;
    const float pick=emitterPick(L,index), area=fmaxf(em.corner.w,1e-12f);
    e.origin=offsetPoint(point,n,d); e.dir=d; e.Le=spec(Le,w);
    e.medium=emitterMedium(tracer,point,n);
    e.directPdfA=pick/area; e.emissionPdfW=pick/area*c*(1.f/PI); e.cosLight=c; e.finite=true;
    return true;
}

struct Illum { V dir, end; float dist,directPdfW,emissionPdfW,cosAtLight; SP Le; bool finite; };
// Light sampling from p (the s=1 strategy): same choice probabilities as emit().
template<class S> bool illuminate(const Lights& L,V p,S& rng,const Wavelengths& w,Illum& il) {
    const float u=rng.next();
    if (L.sun && u<L.pSun) {
        unsigned sd=rng.seed();
        il.dir=sampleCone(L.key.dir,L.key.cosMax,sd);
        const V Le=keyRadiance(L.key,il.dir);
        if (maximum(Le)<=0.f) return false;
        il.Le=spec(Le,w); il.directPdfW=L.pSun/L.key.solid; il.emissionPdfW=il.directPdfW/(PI*L.radius*L.radius);
        il.cosAtLight=1.f; il.dist=RAY_INFINITE; il.finite=false;
        return true;
    }
    if (L.env && u<L.pSun+L.pEnv) {
        unsigned sd=rng.seed(); V Le; float pdf;
        if (!sampleEnv(sd,il.dir,Le,pdf) || !(pdf>0.f)) return false;
        il.Le=spec(Le,w); il.directPdfW=L.pEnv*pdf; il.emissionPdfW=il.directPdfW/(PI*L.radius*L.radius);
        il.cosAtLight=1.f; il.dist=RAY_INFINITE; il.finite=false;
        return true;
    }
    if (!L.emit) return false;
    const int index=min(params.emitterCount-1,upperBound(OFF.emitterCdf,params.emitterCount,rng.next()));
    const Emitter& em=params.emitters[index];
    V point,n; float tu,tv;
    emitterPoint(em,rng.next(),rng.next(),rng.next(),point,tu,tv,n);
    const V delta=point-p; const float d2=dot3(delta,delta);
    if (d2<1e-10f) return false;
    il.dist=sqrtf(d2); il.dir=delta*(1.f/il.dist);
    il.cosAtLight=-dot3(n,il.dir);
    if (il.cosAtLight<=1e-6f) return false;
    const V Le=emitterRadiance(em,tu,tv);
    if (maximum(Le)<=0.f) return false;
    const float pick=emitterPick(L,index), area=fmaxf(em.corner.w,1e-12f);
    il.Le=spec(Le,w); il.directPdfW=pick/area*d2/il.cosAtLight; il.emissionPdfW=pick/area*il.cosAtLight*(1.f/PI);
    il.end=offsetPoint(point,n,-il.dir); il.finite=true;
    return true;
}

// ------------------------------------------------------------------ vertices and scattering
inline Bsdf orient(const Bsdf& b,V w) {
    Bsdf r=b;
    if (dot3(r.ng,w)<0.f) { r.ng=-r.ng; r.ns=-r.ns; }
    if (dot3(r.ns,w)<=1e-4f) r.ns=r.ng;
    r.pSpec=specularProbability(r.diffuse,r.f0,fabsf(dot3(r.ns,w)));
    return r;
}
// value: f(from,to) |ns.to| (medium: phase), pdf: density of sampling `to` given `from`.
inline BsdfEval evalDir(const Scatter& v,V from,V to) {
    if (v.medium) { const float ph=henyeyGreenstein(dot3(-from,to),v.g); return {gray(ph),ph,gray(0.f)}; }
    return evalBsdf(orient(v.bsdf,from),from,to);
}
inline float cosAt(const Scatter& v,V d) { return v.medium?1.f:fabsf(dot3(v.bsdf.ng,d)); }
// Light-subpath (importance) factor toward `to`: f(to,wo)|ns.wo| |ng.to|/|ng.wo| (shading-normal adjoint).
inline V importanceValue(const Scatter& v,V to) {
    if (v.medium) return gray(henyeyGreenstein(dot3(-v.wo,to),v.g));
    const BsdfEval e=evalBsdf(orient(v.bsdf,to),to,v.wo);
    const float go=fabsf(dot3(v.bsdf.ng,v.wo));
    return go>1e-6f?e.value*(fabsf(dot3(v.bsdf.ng,to))/go):gray(0.f);
}
template<class S> bool sampleScatter(const Scatter& v,S& rng,V& wi) {
    if (v.medium) { unsigned sd=rng.seed(); wi=sampleHenyeyGreenstein(-v.wo,v.g,sd); return true; }
    unsigned sd=rng.seed();
    return sampleBsdf(orient(v.bsdf,v.wo),v.wo,sd,wi);
}
inline float albedoOf(const Scatter& v) {
    if (v.medium) return 1.f;
    const Bsdf& b=v.bsdf;
    return fminf(1.f,maximum(b.diffuse)+maximum(specularAlbedo(b.f0,sqrtf(b.alpha),fabsf(dot3(b.ns,v.wo)))));
}

struct Vertex {                         // stored light-subpath vertex
    V p; SP beta; Scatter sc; float dVCM,dVC,dVM; int len; bool single, mergeable;
};
struct State {
    V o,d; SP beta; Wavelengths w; Media media; int len; bool finite, specular, light;
    float dVCM,dVC,dVM, carry;
};
enum Event { ESCAPE, VERTEX, SPECULAR, DEAD };
struct Hitinfo { V p; Surface sf; Scatter sc; float dist; bool front, medium, film; Boundary b; Interface f; };

// Follows the state's ray to its next event: media (spectral tracking, height fog by delta tracking),
// thin-film transmission (continues), dielectric or film reflection (SPECULAR), opaque surface or medium
// scattering (VERTEX), or escape. Infinite-light paths see the haze only over the last openDepth blocks of
// their first segment, as camera rays that escape see it over their first openDepth blocks.
template<class T,class S> Event advance(const T& tracer,State& st,S& rng,Hitinfo& hi) {
    for (int films=0;;) {
        const Hit h=tracer.closest(st.o,st.d,offlineFar());
        const bool hit=h.t>=0.f;
        const MediumSpec ms=mediumSpectral(st.media.current,st.w);
        const float tmax=hit?h.t:openDepth(st.media.current);
        const float skip=(st.light && !st.finite && st.len==1 && !st.media.current)?fmaxf(0.f,tmax-openDepth(0u)):0.f;
        float tScatter=1e30f, mass=0.f; SP pick;
        for (int i=0;i<NW;++i) { pick.v[i]=st.w.pdf[i]>0.f?fmaxf(st.beta.v[i],0.f):0.f; mass+=pick.v[i]; }
        if (mass>0.f) {
            for (int i=0;i<NW;++i) pick.v[i]/=mass;
            const float u=rng.next(); float acc=0.f; int c=NW-1;
            for (int i=0;i<NW;++i) { acc+=pick.v[i]; if (u<acc) { c=i; break; } }
            if (ms.sigmaS.v[c]>0.f) tScatter=skip-logf(fmaxf(1.f-rng.next(),1e-12f))/ms.sigmaS.v[c];
        }
        float tFog=1e30f;
        if (!st.media.current && OFF.volumes && OFF.fogDensity>0.f) {
            const float reach=fogReach(st.o,st.d,hit?h.t:1e4f);
            float t=0.f;
            for (int i=0;i<4096 && reach>0.f;++i) {
                t-=logf(fmaxf(1.f-rng.next(),1e-12f))/OFF.fogDensity;
                if (t>=reach) break;
                if (rng.next()*OFF.fogDensity<fogAt(st.o+st.d*t)) { tFog=t; break; }
            }
        }
        // Escaping rays: haze/water over openDepth, height fog up to its top (as in shadow rays).
        const float tmaxFog=hit?h.t:1e4f;
        const float tc=fminf(tScatter,tFog);
        const bool inMedium=tFog<tScatter?tFog<tmaxFog:tScatter<tmax;
        const float travel=inMedium?tc:tmax, span=fmaxf(0.f,fminf(travel,tmax)-skip);
        {
            const SP Ta=spExp(ms.sigmaA*(-span)), Sx=spExp(ms.sigmaS*(-span));
            float pdf=0.f;
            if (inMedium && tScatter<tFog) {
                for (int i=0;i<NW;++i) pdf+=pick.v[i]*ms.sigmaS.v[i]*Sx.v[i];
                st.beta=st.beta*ms.sigmaS*Ta*Sx*(1.f/fmaxf(pdf,1e-30f));
            } else if (mass>0.f && spMax(ms.sigmaS)>0.f) {
                for (int i=0;i<NW;++i) pdf+=pick.v[i]*Sx.v[i];
                st.beta=st.beta*Ta*Sx*(1.f/fmaxf(pdf,1e-30f));
            } else st.beta=st.beta*Ta;
        }
        if (inMedium) {
            hi.p=st.o+st.d*travel; hi.dist=st.carry+travel; hi.medium=true; hi.film=false;
            hi.sc.medium=true; hi.sc.wo=-st.d; hi.sc.g=tScatter<tFog?ms.g:OFF.fogAnisotropy;
            return VERTEX;
        }
        if (!hit) { hi.dist=st.carry+tmax; return ESCAPE; }
        Surface sf=unpack(h,st.o,st.d);
        hi.sf=sf; hi.p=sf.point; hi.dist=st.carry+h.t; hi.front=dot3(st.d,sf.ng)<0.f; hi.medium=false;
        if (thinFilm(sf.material)) {
            const Interface f=filmInterface(st.d,sf.ng);
            if (rng.next()<f.fresnel) { hi.film=true; hi.f=f; return SPECULAR; }
            st.beta=st.beta*albedoSpectrum(OFF.rgbTable,sf.albedo,st.w)*(1.f-sf.coverage);
            if (++films>256) { if (rng.next()>=.9f) return DEAD; st.beta=st.beta*(1.f/.9f); }   // compensated, no cap
            if (spMax(st.beta)<=0.f) return DEAD;
            st.carry+=h.t; st.o=stepAlong(sf.point,sf.ng,st.d);
            continue;
        }
        if (transmissive(sf.material) && !(sf.coverage>0.f && rng.next()<sf.coverage)) {
            hi.film=false;
            hi.b=boundary(st.media,sf.material,hi.front,sf.contact);
            hi.f=interfaceSpectral(st.d,sf.ng,sf.point,sf.material,hi.b,st.w.l[0],params.camera[C_TIME]);
            return SPECULAR;
        }
        hi.film=false;
        hi.sc.medium=false; hi.sc.wo=-st.d; hi.sc.bsdf=makeBsdf(sf,-st.d); hi.sc.g=0.f;
        return VERTEX;
    }
    return DEAD;
}

// MIS update when a vertex is reached (distance squared and the cosine at the new vertex).
inline void hitUpdate(State& st,const Hitinfo& hi) {
    if (st.len>1 || st.finite) st.dVCM*=hi.dist*hi.dist;
    const float c=hi.medium?1.f:fmaxf(fabsf(dot3(hi.sf.ng,st.d)),1e-6f);
    st.dVCM/=c; st.dVC/=c; st.dVM/=c;
    st.carry=0.f;
}
// Specular event: reflection or refraction (hero decides, secondaries weighted or terminated).
template<class S> bool specularEvent(State& st,const Hitinfo& hi,S& rng) {
    V newDir;
    if (hi.film) newDir=st.d-hi.sf.ng*(2.f*dot3(st.d,hi.sf.ng));
    else {
        const Interface& f=hi.f;
        const bool disp=dispersive(hi.b.from,hi.b.to);
        if (rng.next()<f.fresnel) {
            if (disp && !singleWavelength(st.w))
                for (int i=1;i<NW;++i) {
                    const Interface fi=interfaceSpectral(st.d,hi.sf.ng,hi.sf.point,hi.sf.material,hi.b,st.w.l[i],params.camera[C_TIME]);
                    st.beta.v[i]*=fi.fresnel/fmaxf(f.fresnel,1e-6f);
                }
            newDir=f.reflected;
        } else {
            if (disp) { terminateSecondary(st.w); }
            newDir=f.refracted; st.media=hi.b.next;
            if (!st.light) st.beta=st.beta*(f.eta*f.eta);    // radiance across the interface; importance unscaled
        }
    }
    const float c=fabsf(dot3(hi.sf.ng,newDir));
    st.dVCM=0.f; st.dVC*=c; st.dVM*=c;
    st.o=offsetPoint(hi.sf.point,hi.sf.ng,newDir); st.d=newDir;
    ++st.len;
    return deepRoulette(st,rng);
}

struct Config {
    bool useVC=true, useVM=false, ppm=false;
    float vmFactor=0.f, vcFactor=0.f, vmNorm=0.f, radius2=0.f;
    int lightPaths=1, maxLen=MAX_VERTICES;
};

// Scattering from a non-specular vertex (camera: radiance, light: importance), with the MIS update.
template<class S> bool scatter(State& st,const Hitinfo& hi,S& rng,const Config& cfg) {
    V wi;
    if (!sampleScatter(hi.sc,rng,wi)) return false;
    const BsdfEval fwd=evalDir(hi.sc,hi.sc.wo,wi);
    if (!(fwd.pdf>0.f)) return false;
    const float rev=evalDir(hi.sc,wi,hi.sc.wo).pdf;
    SP f;
    if (st.light) f=spec(importanceValue(hi.sc,wi),st.w)*(1.f/fwd.pdf);
    else f=spec(fwd.value,st.w)*(1.f/fwd.pdf);
    if (spMax(f)<=0.f) return false;
    st.beta=st.beta*f;
    // Russian roulette on the throughput (unbiased; not part of the MIS pdfs, consistently for all strategies)
    if (st.len>=OFF.rrDepth) {
        const float q=fminf(1.f,spMax(st.beta));
        if (rng.next()>=q) return false;
        st.beta=st.beta*(1.f/q);
    }
    const float c=cosAt(hi.sc,wi);
    const bool merge=!hi.medium && cfg.useVM;
    st.dVC=(c/fwd.pdf)*(st.dVC*rev+st.dVCM+(merge?cfg.vmFactor:0.f));
    st.dVM=(c/fwd.pdf)*(st.dVM*rev+st.dVCM*cfg.vcFactor+(merge?1.f:0.f));
    st.dVCM=1.f/fwd.pdf;
    if (!(cfg.ppm && hi.medium)) st.specular=false;
    st.o=hi.medium?hi.p:offsetPoint(hi.p,hi.sc.bsdf.ng,wi); st.d=wi;
    ++st.len;
    return (OFF.maxDepth<=0 || st.len<=OFF.maxDepth+1) && deepRoulette(st,rng);
}

// ------------------------------------------------------------------ strategies
struct Splat { float x,y; V rgb; };

// Transmittance of a connection segment (media, films; dielectrics block).
template<class T> SP visibility(const T& tracer,V from,V to,Media media,const Wavelengths& w,unsigned seed) {
    const V d=to-from; const float l=sqrtf(dot3(d,d));
    if (!(l>1e-6f)) return sp(0.f);
    return shadowSpectral(tracer,from,d*(1.f/l),l,media,w,seed);
}
inline V startOf(const Hitinfo& hi,V dir) { return hi.medium?hi.p:offsetPoint(hi.p,hi.sc.bsdf.ng,dir); }
inline V startOf(const Vertex& v,V dir) { return v.sc.medium?v.p:offsetPoint(v.p,v.sc.bsdf.ng,dir); }
inline Wavelengths combined(const Wavelengths& w,bool single) {
    Wavelengths r=w;
    if (single && !singleWavelength(r)) terminateSecondary(r);
    return r;
}
inline SP heroOnly(const SP& s) { SP r=s; for (int i=1;i<NW;++i) r.v[i]=0.f; return r; }

// Light tracing (t=1): a light vertex seen by the camera.
template<class T> bool connectCamera(const T& tracer,const Camera& cam,const State& st,const Hitinfo& hi,const Config& cfg,Splat& out) {
    float px,py;
    if (!cam.raster(hi.p,px,py)) return false;
    V toCam=cam.pos-hi.p; const float d2=dot3(toCam,toCam), d=sqrtf(d2);
    if (!(d>1e-5f)) return false;
    toCam=toCam*(1.f/d);
    const float cosCam=dot3(cam.fwd,-toCam);
    if (cosCam<=0.f) return false;
    const V value=importanceValue(hi.sc,toCam);
    if (maximum(value)<=0.f) return false;
    const float rev=evalDir(hi.sc,toCam,hi.sc.wo).pdf;
    const float c=cosAt(hi.sc,toCam);
    const float imageToSolid=(cam.plane/cosCam)*(cam.plane/cosCam)/cosCam;
    const float cameraPdfA=imageToSolid*c/d2;
    const bool merge=!hi.medium && cfg.useVM;
    const float wLight=(cameraPdfA/cfg.lightPaths)*((merge?cfg.vmFactor:0.f)+st.dVCM+st.dVC*rev);
    const float mis=cfg.useVC?1.f/(wLight+1.f):1.f;
    const SP Tr=visibility(tracer,startOf(hi,toCam),cam.pos,st.media,st.w,hash32(__float_as_uint(px)*31u^__float_as_uint(py)));
    if (spZero(Tr)) return false;
    const SP contrib=st.beta*spec(value,st.w)*Tr*(mis*imageToSolid/(d2*cfg.lightPaths));
    out={px,py,toRgb(contrib,st.w)};
    return true;
}

// Light sampling at a camera vertex (s=1).
template<class T,class S> V directLight(const T& tracer,const Lights& L,const State& st,const Hitinfo& hi,S& rng,const Config& cfg) {
    Illum il;
    if (!illuminate(L,hi.p,rng,st.w,il)) return gray(0.f);
    if (!il.finite && st.media.current) return gray(0.f);      // the sun and sky are not reached straight from a medium
    const BsdfEval e=evalDir(hi.sc,hi.sc.wo,il.dir);
    if (maximum(e.value)<=0.f) return gray(0.f);
    const float rev=evalDir(hi.sc,il.dir,hi.sc.wo).pdf;
    const float cosToLight=cosAt(hi.sc,il.dir);
    const float wLight=e.pdf/il.directPdfW;
    const bool merge=!hi.medium && cfg.useVM;
    const float wCamera=(il.emissionPdfW*cosToLight/(il.directPdfW*il.cosAtLight))*((merge?cfg.vmFactor:0.f)+st.dVCM+st.dVC*rev);
    const float mis=1.f/(wLight+1.f+wCamera);
    const V from=startOf(hi,il.dir);
    unsigned sd=rng.seed();
    const SP Tr=il.finite?visibility(tracer,from,il.end,st.media,st.w,sd):shadowSpectral(tracer,from,il.dir,RAY_INFINITE,st.media,st.w,sd);
    if (spZero(Tr)) return gray(0.f);
    return toRgb(st.beta*spec(e.value,st.w)*il.Le*Tr*(mis/il.directPdfW),st.w);
}

// Emission found by a camera path (s=0), MIS against light sampling and light subpaths.
inline float emitterWeight(const Lights& L,const State& st,const Hitinfo& hi) {
    if (st.len==1) return 1.f;
    const int index=emitterIndexOf(hi.sf.instance,hi.sf.quad);
    if (index<0) return 1.f;
    const Emitter& em=params.emitters[index];
    const float pick=emitterPick(L,index), area=fmaxf(em.corner.w,1e-12f);
    const float cosL=fabsf(dot3(hi.sf.ng,st.d));
    const float directPdfA=pick/area, emissionPdfW=pick/area*cosL*(1.f/PI);
    return 1.f/(1.f+directPdfA*st.dVCM+emissionPdfW*st.dVC);
}
// Sky and sun seen by an escaping camera path (s=0).
inline V escapeRadiance(const Lights& L,const State& st,const Config& cfg) {
    const V sky=skyRadiance(st.d), sun=st.media.current?gray(0.f):keyRadiance(L.key,st.d);
    if (st.len==1) return toRgb(st.beta*(spec(sky,st.w)+spec(sun,st.w)),st.w);     // each light spectralised on its own
    if (!cfg.useVC && !st.specular) return gray(0.f);                  // PPM: merging owns these paths
    const float disc=PI*L.radius*L.radius;
    float wSky=0.f, wSun=0.f;
    if (L.env) { const float p=L.pEnv*envPdf(st.d); wSky=1.f/(1.f+p*st.dVCM+p/disc*st.dVC); }
    if (L.sun && maximum(sun)>0.f) { const float p=L.pSun/L.key.solid; wSun=1.f/(1.f+p*st.dVCM+p/disc*st.dVC); }
    if (!cfg.useVC) wSky=wSun=1.f;
    return toRgb(st.beta*(spec(sky,st.w)*wSky+spec(sun,st.w)*wSun),st.w);
}

// Vertex connection between a camera vertex and a stored light vertex (s,t >= 2).
template<class T> V connect(const T& tracer,const State& st,const Hitinfo& hi,const Vertex& lv,const Config& cfg,unsigned seed) {
    V dir=lv.p-hi.p; const float d2=dot3(dir,dir);
    if (d2<1e-10f) return gray(0.f);
    const float dist=sqrtf(d2); dir=dir*(1.f/dist);
    const BsdfEval ce=evalDir(hi.sc,hi.sc.wo,dir);
    if (maximum(ce.value)<=0.f || !(ce.pdf>0.f)) return gray(0.f);
    const float cRev=evalDir(hi.sc,dir,hi.sc.wo).pdf;
    const V lval=importanceValue(lv.sc,-dir);
    if (maximum(lval)<=0.f) return gray(0.f);
    const float lFwd=evalDir(lv.sc,lv.sc.wo,-dir).pdf, lRev=evalDir(lv.sc,-dir,lv.sc.wo).pdf;
    const float cosCam=cosAt(hi.sc,dir), cosLight=cosAt(lv.sc,-dir);
    const float camPdfA=ce.pdf*cosLight/d2, lightPdfA=lFwd*cosCam/d2;
    const bool camMerge=!hi.medium && cfg.useVM, lightMerge=lv.mergeable && cfg.useVM;
    const float wLight=camPdfA*((lightMerge?cfg.vmFactor:0.f)+lv.dVCM+lv.dVC*lRev);
    const float wCamera=lightPdfA*((camMerge?cfg.vmFactor:0.f)+st.dVCM+st.dVC*cRev);
    const float mis=1.f/(wLight+1.f+wCamera);
    const Wavelengths w=combined(st.w,lv.single);
    const SP Tr=visibility(tracer,startOf(hi,dir),startOf(lv,-dir),st.media,w,seed);
    if (spZero(Tr)) return gray(0.f);
    SP c=st.beta*spec(ce.value,w)*spec(lval,w)*lv.beta*Tr*(mis/d2);
    if (singleWavelength(w)) c=heroOnly(c);
    return toRgb(c,w);
}



// ------------------------------------------------------------------ film: the same pixel filter as the path tracer
// Camera rays: filter importance sampling (truncated Gaussian, sigma = radius/2, as __raygen__offline); splats at a
// continuous image position: the same normalised kernel spread over the pixels it covers (radius <= .5: box).
struct PixelPos { float x, y; };
template<class S> PixelPos pixelSample(S& rng,int x,int y) {
    float fx=rng.next()-.5f, fy=rng.next()-.5f;
    const float R=OFF.filterRadius;
    if (R>.5f) {
        const float sigma=.5f*R;
        for (int r=0;r<16;++r) {
            const float a=sqrtf(-2.f*logf(fmaxf(1.f-rng.next(),1e-12f)))*sigma, phi=2.f*PI*rng.next();
            fx=a*cosf(phi); fy=a*sinf(phi);
            if (fx*fx+fy*fy<=R*R) break;
        }
    }
    return {x+.5f+fx,y+.5f+fy};
}
template<class F> void filteredSplat(float x,float y,int W,int H,F&& add) {
    const float R=OFF.filterRadius;
    if (!(R>.5f)) { add(min(W-1,max(0,int(x))),min(H-1,max(0,int(y))),1.f); return; }
    const float sigma=.5f*R, inv=1.f/(2.f*sigma*sigma), Z=2.f*PI*sigma*sigma*(1.f-expf(-R*R*inv));
    const int x0=max(0,int(floorf(x-R-.5f))), x1=min(W-1,int(floorf(x+R-.5f))+1);
    const int y0=max(0,int(floorf(y-R-.5f))), y1=min(H-1,int(floorf(y+R-.5f))+1);
    for (int j=y0;j<=y1;++j) for (int i=x0;i<=x1;++i) {
        const float dx=x-(i+.5f), dy=y-(j+.5f), d2=dx*dx+dy*dy;
        if (d2<=R*R) add(i,j,expf(-d2*inv)/Z);
    }
}

// ------------------------------------------------------------------ one sample (storage through sinks)
// Light subpath. sink.vertex(v) receives every connectable vertex, sink.splat(s) the light-tracing (t=1) splats.
template<class T,class S,class Sink> void lightSubpath(const T& tracer,const Lights& L,const Camera& cam,S& rng,const Wavelengths& w,
                                                        const Config& cfg,Sink& sink) {
    Emission e;
    if (!emit(tracer,L,rng,w,e)) return;
    State st{};
    st.o=e.origin; st.d=e.dir; st.w=w; st.media={e.medium,0u}; st.len=1; st.finite=e.finite; st.specular=false; st.light=true;
    st.beta=e.Le*((e.finite?e.cosLight:1.f)/e.emissionPdfW);
    st.dVCM=e.directPdfA/e.emissionPdfW;
    st.dVC=(e.finite?e.cosLight:1.f)/e.emissionPdfW;
    st.dVM=st.dVC*cfg.vcFactor;
    Hitinfo hi;
    for (;;) {
        const Event ev=advance(tracer,st,rng,hi);
        if (ev==ESCAPE || ev==DEAD) return;
        hitUpdate(st,hi);
        if (ev==SPECULAR) { if (!specularEvent(st,hi,rng)) return; continue; }
        if (cfg.useVC || cfg.useVM) {
            Vertex v; v.p=hi.p; v.beta=st.beta; v.sc=hi.sc; v.dVCM=st.dVCM; v.dVC=st.dVC; v.dVM=st.dVM; v.len=st.len;
            v.single=singleWavelength(st.w); v.mergeable=!hi.medium;
            sink.vertex(v);
        }
        if (sink.wantsSplats() && cfg.useVC) { Splat s; if (connectCamera(tracer,cam,st,hi,cfg,s)) sink.splat(s); }
        if (!scatter(st,hi,rng,cfg)) return;
    }
}

// Camera subpath through pixel position (px, py). own: this sample's light vertices (count(), at(i));
// merger.merge(st,hi,cfg): vertex merging at a surface vertex (VCM / PPM).
template<class T,class S,class Own,class Merger> V cameraSubpath(const T& tracer,const Lights& L,const Camera& cam,S& rng,const Wavelengths& w,
                                                                  float px,float py,const Config& cfg,const Own& own,Merger& merger) {
    State st{};
    st.o=cam.pos; st.d=rayDirectionSized(params.camera,px,py,cam.W,cam.H); st.w=w;
    st.media={cameraMediumOf(),0u}; st.len=1; st.finite=true; st.specular=true; st.light=false;
    st.beta=sp(1.f);
    st.dVCM=cfg.lightPaths/fmaxf(cam.pixelPdfW(st.d),1e-30f); st.dVC=0.f; st.dVM=0.f;
    V color=gray(0.f);
    Hitinfo hi;
    for (;;) {
        const Event ev=advance(tracer,st,rng,hi);
        if (ev==DEAD) break;
        if (ev==ESCAPE) { color=color+escapeRadiance(L,st,cfg); break; }
        hitUpdate(st,hi);
        if (ev==VERTEX && !hi.medium && kind(hi.sf.material)==5 && hi.front && (cfg.useVC || st.specular || st.len==1)) {
            const float wE=cfg.useVC?emitterWeight(L,st,hi):1.f;
            color=color+toRgb(st.beta*spec(hi.sf.emission,st.w)*wE,st.w);
        }
        if (ev==SPECULAR) { if (!specularEvent(st,hi,rng)) break; continue; }
        if (cfg.useVC) {
            color=color+directLight(tracer,L,st,hi,rng,cfg);
            for (int i=0;i<own.count();++i) {
                const Vertex& lv=own.at(i);
                if (OFF.maxDepth>0 && st.len+lv.len>OFF.maxDepth+1) continue;
                color=color+connect(tracer,st,hi,lv,cfg,rng.seed());
            }
        }
        if (cfg.useVM && !hi.medium) {
            color=color+merger.merge(st,hi,cfg);
            if (cfg.ppm) break;
        }
        if (!scatter(st,hi,rng,cfg)) break;
    }
    return color;
}

// Fixed-capacity storage usable on the GPU (local memory) and the CPU.
constexpr int LOCAL_VERTICES=16, MLT_SPLATS=32;
template<int K> struct LocalVertices {
    Vertex v[K]; int n=0, dropped=0;                     // dropped: vertices beyond K (reported, never silent)
    void vertex(const Vertex& x) { if (n<K) v[n++]=x; else ++dropped; }
    int count() const { return n; }
    const Vertex& at(int i) const { return v[i]; }
};
template<int N> struct SplatList {
    Splat s[N]; int n=0, dropped=0, droppedVertices=0;
    void splat(const Splat& x) { if (n<N) s[n++]=x; else ++dropped; }
};
template<class Vs,class Ps> struct PairSink {
    Vs* vs; Ps* ps;
    void vertex(const Vertex& x) { if (vs) vs->vertex(x); }
    void splat(const Splat& x) { if (ps) ps->splat(x); }
    bool wantsSplats() const { return ps!=nullptr; }
};
struct NoMerger { V merge(const State&,const Hitinfo&,const Config&) { return gray(0.f); } };
struct NoVertices { int count() const { return 0; } const Vertex& at(int) const { return *static_cast<const Vertex*>(nullptr); } };

// PSSMLT evaluation over BPT: one light subpath (at most LOCAL_VERTICES stored) and one camera subpath from the
// primary samples; contributions (camera pixel + light-tracing splats, at most MLT_SPLATS) and their luminance.
// MIS and splats are in the measure of one pixel sample among W*H (expected contribution = pixel value / pixels).
template<class T,class S> float mltEvaluate(const T& tracer,const Lights& L,const Camera& cam,S& ps,SplatList<MLT_SPLATS>& out) {
    out.n=0;
    Config cfg; cfg.useVC=true; cfg.useVM=false; cfg.lightPaths=cam.W*cam.H;
    const Wavelengths w=sampleWavelengths(ps.next());
    const float px=ps.next()*cam.W, py=ps.next()*cam.H;
    LocalVertices<LOCAL_VERTICES> own;
    SplatList<MLT_SPLATS> splats;
    PairSink<LocalVertices<LOCAL_VERTICES>,SplatList<MLT_SPLATS>> sink{&own,&splats};
    lightSubpath(tracer,L,cam,ps,w,cfg,sink);
    NoMerger nm;
    const V c=cameraSubpath(tracer,L,cam,ps,w,px,py,cfg,own,nm);
    out.splat({px,py,finite3(c)});
    for (int i=0;i<splats.n;++i) out.splat({splats.s[i].x,splats.s[i].y,finite3(splats.s[i].rgb)});
    out.dropped+=splats.dropped; out.droppedVertices=own.dropped;
    float f=0.f;
    for (int i=0;i<out.n;++i) f+=luminance(out.s[i].rgb);
    return fmaxf(f,0.f);
}


// ------------------------------------------------------------------ SPPM paths (shared)
struct VisiblePoint { V p; Scatter sc; SP beta; Wavelengths w; int valid; };   // w: the camera path's (possibly collapsed) packet

// Camera path of one SPPM iteration: through specular events and media (light sampling + BSDF sampling at medium
// vertices, continuing by the phase function) to the first surface vertex, the visible point. Returns the direct
// light gathered on the way (emission on specular paths, light sampling + BSDF sampling with the power heuristic).
template<class T,class S> V sppmCamera(const T& tracer,const Lights& L,const Camera& cam,S& rng,const Wavelengths& w,float px,float py,VisiblePoint& vp) {
    Config cfg; cfg.useVC=true; cfg.useVM=false; cfg.lightPaths=1;
    State st{};
    st.o=cam.pos; st.d=rayDirectionSized(params.camera,px,py,cam.W,cam.H); st.w=w;
    st.media={cameraMediumOf(),0u}; st.len=1; st.finite=true; st.specular=true; st.light=false;
    st.beta=sp(1.f); st.dVCM=0.f; st.dVC=0.f; st.dVM=0.f;
    V direct=gray(0.f); vp.valid=0;
    Hitinfo hi;
    for (;;) {
        const Event ev=advance(tracer,st,rng,hi);
        if (ev==DEAD) break;
        if (ev==ESCAPE) { if (st.specular) direct=direct+toRgb(st.beta*(spec(skyRadiance(st.d),st.w)+spec(st.media.current?gray(0.f):keyRadiance(L.key,st.d),st.w)),st.w); break; }
        st.carry=0.f;
        if (ev==VERTEX && !hi.medium && kind(hi.sf.material)==5 && hi.front && st.specular)
            direct=direct+toRgb(st.beta*spec(hi.sf.emission,st.w),st.w);
        if (ev==SPECULAR) { if (!specularEvent(st,hi,rng)) break; continue; }
        {
            Illum il;
            if (illuminate(L,hi.p,rng,st.w,il) && (il.finite || !st.media.current)) {
                const BsdfEval e=evalDir(hi.sc,hi.sc.wo,il.dir);
                if (maximum(e.value)>0.f) {
                    unsigned sd=rng.seed();
                    const V from=startOf(hi,il.dir);
                    const SP Tr=il.finite?visibility(tracer,from,il.end,st.media,st.w,sd):shadowSpectral(tracer,from,il.dir,RAY_INFINITE,st.media,st.w,sd);
                    const float mis=misWeight(il.directPdfW,e.pdf);
                    if (!spZero(Tr)) direct=direct+toRgb(st.beta*spec(e.value,st.w)*il.Le*Tr*(mis/il.directPdfW),st.w);
                }
            }
            V wi;
            if (sampleScatter(hi.sc,rng,wi)) {
                const BsdfEval e=evalDir(hi.sc,hi.sc.wo,wi);
                if (e.pdf>0.f && maximum(e.value)>0.f) {
                    State probe=st; probe.d=wi; probe.o=startOf(hi,wi); probe.beta=st.beta*spec(e.value,st.w)*(1.f/e.pdf);
                    Hitinfo h2;
                    Event e2=advance(tracer,probe,rng,h2);
                    bool delta=false;            // went through dielectric / film reflections (light sampling cannot)
                    while (e2==SPECULAR && hi.medium) {
                        probe.carry=0.f;
                        if (!specularEvent(probe,h2,rng)) { e2=DEAD; break; }
                        delta=true;
                        e2=advance(tracer,probe,rng,h2);
                    }
                    if (e2==ESCAPE && !probe.media.current) {
                        const V dir=probe.d, sky=skyRadiance(dir), sun=keyRadiance(L.key,dir);
                        const float ws=delta?1.f:L.env?misWeight(e.pdf,L.pEnv*envPdf(dir)):1.f;
                        const float wsun=delta?1.f:L.sun?misWeight(e.pdf,L.pSun/L.key.solid):1.f;
                        direct=direct+toRgb(probe.beta*(spec(sky,probe.w)*ws+spec(sun,probe.w)*wsun),probe.w);
                    } else if (e2==VERTEX && !h2.medium && kind(h2.sf.material)==5 && h2.front && delta) {
                        direct=direct+toRgb(probe.beta*spec(h2.sf.emission,probe.w),probe.w);
                    } else if (e2==VERTEX && !h2.medium && kind(h2.sf.material)==5 && h2.front) {
                        const int index=emitterIndexOf(h2.sf.instance,h2.sf.quad);
                        float wE=1.f;
                        if (index>=0) {
                            const float d2=h2.dist*h2.dist, cosL=fabsf(dot3(h2.sf.ng,wi));
                            const float pl=emitterPick(L,index)/fmaxf(params.emitters[index].corner.w,1e-12f)*d2/fmaxf(cosL,1e-6f);
                            wE=misWeight(e.pdf,pl);
                        }
                        direct=direct+toRgb(probe.beta*spec(h2.sf.emission,st.w)*wE,st.w);
                    }
                }
            }
        }
        if (hi.medium) { if (!scatter(st,hi,rng,cfg)) break; st.specular=false; continue; }
        vp.p=hi.p; vp.sc=hi.sc; vp.beta=st.beta; vp.w=st.w; vp.valid=1;
        break;
    }
    return finite3(direct);
}

// Photon path of one SPPM iteration: deposit(hi, st) at every surface vertex after the first scattering
// (direct light is gathered at the visible points).
template<class T,class S,class D> void sppmPhoton(const T& tracer,const Lights& L,S& rng,const Wavelengths& w,D& deposit) {
    Emission e;
    if (!emit(tracer,L,rng,w,e)) return;
    Config cfg; cfg.useVC=true; cfg.useVM=false; cfg.lightPaths=1;
    State st{};
    st.o=e.origin; st.d=e.dir; st.w=w; st.media={e.medium,0u}; st.len=1; st.finite=e.finite; st.light=true;
    st.beta=e.Le*((e.finite?e.cosLight:1.f)/e.emissionPdfW);
    Hitinfo hi;
    for (;;) {
        const Event ev=advance(tracer,st,rng,hi);
        if (ev==ESCAPE || ev==DEAD) break;
        st.carry=0.f;
        if (ev==SPECULAR) { if (!specularEvent(st,hi,rng)) break; continue; }
        if (!hi.medium && st.len>1) deposit(hi,st);
        if (!scatter(st,hi,rng,cfg)) break;
    }
}
// Flux a photon at a surface vertex adds to a visible point (pure BSDF value: photon power is per area).
// Photon power is a density over the geometric surface (|Ng.wi| per area); the path tracer's kernel is
// value = f |Ns.wi|, so the merge uses value / |Ng.wi| (not f alone). Either end may have collapsed to the hero
// wavelength: the product then keeps only the hero and the compensation is applied once.
inline V sppmFlux(const VisiblePoint& vp,const Hitinfo& hi,const State& st) {
    const BsdfEval e=evalDir(vp.sc,vp.sc.wo,hi.sc.wo);
    const float cg=fabsf(dot3(vp.sc.bsdf.ng,hi.sc.wo));
    if (maximum(e.value)<=0.f || cg<1e-5f) return gray(0.f);
    const bool single=singleWavelength(vp.w) || singleWavelength(st.w);
    SP phi=vp.beta*spec(e.value*(1.f/cg),vp.w)*st.beta;
    if (single) phi=heroOnly(phi);
    return finite3(toRgb(phi,single?combined(vp.w,true):vp.w));
}

} // namespace bidir
