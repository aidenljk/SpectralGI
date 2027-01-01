#pragma once
// In namespace bidir, following camera projection and scattering. Connect
// the endpoints of a sampled camera and light path using the same visibility,
// emitter probabilities and MIS ratios on the host and the device.
struct Splat { float x,y; V rgb; };

// Transmittance of a connection segment (media, films; dielectrics block).
template<class T> SP visibility(const T& tracer,V from,V to,Media media,const Wavelengths& w,unsigned seed,bool look=false,float* eyeDistance=nullptr) {
    const V d=to-from; const float l=sqrtf(dot3(d,d));
    if (!(l>1e-6f)) return sp(0.f);
    return shadowSpectral(tracer,from,d*(1.f/l),l,media,w,seed,look,eyeDistance);
}
// Offset a finite endpoint exactly as for a vertex connection. Keep a
// single spectral shadow walk for both local lights and the environment.
template<class T> SP visibility(const T& tracer,V from,const Illum& il,Media media,const Wavelengths& w,unsigned seed) {
    V dir=il.dir;
    float limit=RAY_INFINITE;
    if(il.finite) {
        const V r=il.end-from;
        limit=sqrtf(dot3(r,r));
        if(!(limit>1e-6f)) return sp(0.f);
        dir=r*(1.f/limit);
    }
    return shadowSpectral(tracer,from,dir,limit,media,w,seed);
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
#ifdef SPECTRALGI_OPTIX
SG void ptCausticSplat(const Splat& s,float wLight);   // offline.cu: light-tracing splat into path-traced pixels (MIS)
#endif
// unweighted: weight 1 instead of the VCM MIS weight, and *wLightOut = the camera-side pdf ratio wLight (the PT tiles'
// caustic estimators weight it per pixel themselves, see lightSubpath)
template<class T,class S> bool connectCamera(const T& tracer,const Camera& cam,S& rng,const State& st,const Hitinfo& hi,const Config& cfg,Splat& out,bool unweighted=false,float* wLightOut=nullptr) {
    float px,py;
    const auto a=samplePupil(rng);
    if (!cam.raster(hi.p,px,py,a)) return false;
    const V eye=pupilOrigin(params.camera,a);
    V toCam=eye-hi.p; const float d2=dot3(toCam,toCam), d=sqrtf(d2);
    if (!(d>1e-5f)) return false;
    toCam=toCam*(1.f/d);
    const float cosCam=dot3(cam.fwd,-toCam);
    if (cosCam<=0.f) return false;
    const SP value=importanceS(hi.sc,toCam,st.w);
    if (spMax(value)<=0.f) return false;
    const float rev=mixPdf(hi.sc,toCam,hi.sc.wo,true);
    const float c=cosAt(hi.sc,toCam);
    const float imageToSolid=pixelDensity(cam.focalXY,cosCam);
    const float cameraPdfA=imageToSolid*c/d2;
    const bool merge=!hi.medium && cfg.useVM;
    const float wLight=(cameraPdfA/cfg.lightPaths)*((merge?cfg.vmFactor:0.f)+st.dVCM+st.dVC*rev);
    float mis=cfg.useVC?1.f/(wLight+1.f):1.f;
    if (bidirOnly()) mis=bidirOnly()==3?1.f:0.f;
    if (unweighted) mis=1.f;
    if (wLightOut) *wLightOut=(cameraPdfA/cfg.lightPaths)*(st.dVCM+st.dVC*rev);   // (medium vertex: no merging term)
    float eyeDistance=d;
    const SP Tr=visibility(tracer,startOf(hi,toCam),eye,st.media,st.w,hash32(__float_as_uint(px)*31u^__float_as_uint(py)),true,&eyeDistance);
    if (spZero(Tr)) return false;
    const SP contrib=st.beta*value*Tr*(mis*imageToSolid/(d2*cfg.lightPaths));
    // t=1 is a *connection* to the camera. Only transmit its radiance.
    // The camera subpath already includes the foreground source exactly once.
    const auto front=atmosphere::foreground(-toCam,eyeDistance,st.w,false);
    out={px,py,toRgb(contrib*front.through,st.w)};
    return true;
}

// Light sampling at a camera vertex (s=1).
template<class T,class S> V directLight(const T& tracer,const Lights& L,const State& st,const Hitinfo& hi,S& rng,const Config& cfg) {
    Illum il;
    if (!illuminate(L,hi.p,rng,st.w,il)) return gray(0.f);
    if (!il.finite && st.media.current) return gray(0.f);      // the sun and sky are not reached straight from a medium
    const SpecEval e=evalDirS(hi.sc,hi.sc.wo,il.dir,st.w);
    if (spMax(e.value)<=0.f) return gray(0.f);
    const float rev=mixPdf(hi.sc,il.dir,hi.sc.wo,false);
    const float cosToLight=cosAt(hi.sc,il.dir);
    const float wLight=guideMix(e.pdf,hi.sc,il.dir,true)/il.directPdfW;
    const bool merge=!hi.medium && cfg.useVM;
    const float wCamera=(il.emissionPdfW*cosToLight/(il.directPdfW*il.cosAtLight))*((merge?cfg.vmFactor:0.f)+st.dVCM+st.dVC*rev);
    float mis=1.f/(wLight+1.f+wCamera);
    if (bidirOnly()) mis=bidirOnly()==2?1.f:0.f;
    const V from=startOf(hi,il.dir);
    unsigned sd=rng.seed();
    const SP Tr=visibility(tracer,from,il,st.media,st.w,sd);
    if (spZero(Tr)) return gray(0.f);
    const V out=toRgb(st.beta*e.value*il.Le*Tr*(mis/il.directPdfW),st.w);
#ifdef SPECTRALGI_OPTIX
    if (OFF.techStats) { float* t=OFF.techStats+(il.finite?0:il.directPdfW>1000.f?4:8); atomicAdd(t,1.f); atomicAdd(t+1,luminance(out)); atomicAdd(t+2,mis); atomicAdd(t+3,il.directPdfW); }
#endif
    return out;
}

// Emission found by a camera path (s=0), MIS against light sampling and light subpaths.
inline float emitterWeight(const Lights& L,const State& st,const Hitinfo& hi) {
    if (st.len==1) return 1.f;
    if (bidirOnly()) return bidirOnly()==1?1.f:0.f;
    const int index=emitterIndexOf(hi.sf.instance,hi.sf.quad);
    if (index<0) return 1.f;
    const Emitter& em=params.emitters[index];
    const float pick=emitterPick(L,index), area=fmaxf(em.corner.w,1e-12f);
    const float cosL=fabsf(dot3(hi.sf.ng,st.d));
    const float directPdfA=pick/area, emissionPdfW=pick/area*cosL*(1.f/PI);
    return 1.f/(1.f+directPdfA*st.dVCM+emissionPdfW*st.dVC);
}
// Sky and sun seen by an escaping camera path (s=0).
inline V escapeRadiance(const Lights& L,const State& st,const Config& cfg,bool external=false) {
    const V sky=skyRadiance(st.d), sun=st.media.current || external?gray(0.f):keyRadiance(L.key,st.d,st.o);
    // Primary rays, and escapes from inside a medium (water beyond the traced geometry: neither light sampling nor a
    // light path from the sky disc reaches these paths) belong to this strategy alone.
    if (st.len==1 || st.media.current) return toRgb(st.beta*(spec(sky,st.w,st.d,EnvironmentSource)+spec(sun,st.w,st.d,KeySource)),st.w);   // each light spectralised on its own
    if (!cfg.useVC && !st.specular) return gray(0.f);                  // PPM: merging owns these paths
    const float disc=PI*L.radius*L.radius;
    float wSky=0.f, wSun=0.f;
    if (L.env) { const float p=L.pEnv*envPdf(st.d); wSky=1.f/(1.f+p*st.dVCM+p/disc*st.dVC); }
    if (L.sun && maximum(sun)>0.f) {
        // origin density of the light path that would produce this escape (its start projected onto the disc; the
        // ray origin is offset 1e-4 from its surface: a disc bin boundary between the two is a ~1e-5 event)
        float dx,dy; sunDiscCoords(st.o,st.d,L.center,L.radius,dx,dy);
        const float p=L.pSun/L.key.solid;
        const float inv=cameraCompetitorScale(st);
        wSun=1.f/(1.f+p*st.dVCM+p*sunDiscDensity(dx,dy,L.radius)*st.dVC*inv);
    }
    if (!cfg.useVC) wSky=wSun=1.f;
    if (bidirOnly()) wSky=wSun=bidirOnly()==1?1.f:0.f;
    return toRgb(st.beta*(spec(sky,st.w,st.d,EnvironmentSource)*wSky+spec(sun,st.w,st.d,KeySource)*wSun),st.w);
}

// Vertex connection between a camera vertex and a stored light vertex (s,t >= 2).
template<class T> V connect(const T& tracer,const State& st,const Hitinfo& hi,const Vertex& lv,const Config& cfg,unsigned seed) {
    V dir=lv.p-hi.p; const float d2=dot3(dir,dir);
    if (d2<1e-10f) return gray(0.f);
    const float dist=sqrtf(d2); dir=dir*(1.f/dist);
    const Wavelengths w=combined(st.w,lv.single);
    const SpecEval ce=evalDirS(hi.sc,hi.sc.wo,dir,w);
    if (spMax(ce.value)<=0.f || !(ce.pdf>0.f)) return gray(0.f);
    const float cFwd=guideMix(ce.pdf,hi.sc,dir,true);
    const float cRev=mixPdf(hi.sc,dir,hi.sc.wo,false);
    const SP lval=importanceS(lv.sc,-dir,w);
    if (spMax(lval)<=0.f) return gray(0.f);
    const float lFwd=mixPdf(lv.sc,lv.sc.wo,-dir,false), lRev=mixPdf(lv.sc,-dir,lv.sc.wo,true);
    const float cosCam=cosAt(hi.sc,dir), cosLight=cosAt(lv.sc,-dir);
    const float camPdfA=cFwd*cosLight/d2, lightPdfA=lFwd*cosCam/d2;
    const bool camMerge=!hi.medium && cfg.useVM, lightMerge=lv.mergeable && cfg.useVM;
    const float wLight=camPdfA*((lightMerge?cfg.vmFactor:0.f)+lv.dVCM+lv.dVC*lRev);
    const float wCamera=lightPdfA*((camMerge?cfg.vmFactor:0.f)+st.dVCM+st.dVC*cRev);
    const float mis=bidirOnly()?0.f:1.f/(wLight+1.f+wCamera);
    const SP Tr=visibility(tracer,startOf(hi,dir),startOf(lv,-dir),st.media,w,seed);
    if (spZero(Tr)) return gray(0.f);
    SP c=st.beta*ce.value*lval*lv.beta*Tr*(mis/d2);
    if (singleWavelength(w)) c=heroOnly(c);
    const V color=toRgb(c,w);
#if defined(SG_AUDIT_PATH) && defined(SG_VCM)
    if(OFF.tileMode && !OFF.measureOnly && fmaxf(maximum(color),maximum(-color))>=.25f*float(SG_AUDIT_PATH)) {
        const uint3 id=optixGetLaunchIndex();
        const int tile=int(OFF.tileList[id.z]);
        const int x=(tile%OFF.tilesX)*ADAPT_TILE+int(id.x),y=(tile/OFF.tilesX)*ADAPT_TILE+int(id.y);
        // Per connection before any reservoir compensation. Direction to
        // the source on the light side is wo, the camera is along -dir.
        printf("SGL %d %d %u %d %d %d %d %d %d %d %d %.7g %.7g %.7g %.7g %.7g %.7g %.7g %.7g %.7g %.7g %.7g %.7g %.7g %.7g %.7g %.7g %.7g %.7g\n",
               x,params.height-1-y,unsigned(OFF.iteration),st.len,lv.len,hi.medium?-1:int(kind(hi.sf.material)),
               int(lv.sc.medium),int(lv.water),int(lv.caustic),int(lv.delta),lv.band,dist,
               color.x,color.y,color.z,mis,wLight,wCamera,lv.dVC,lv.dVCM,spMax(lv.beta),cosCam,cosLight,
               dot3(lv.sc.wo,dir),spMax(lval),spMax(ce.value),cFwd,lRev,float(lv.single));
    }
#endif
    return color;
}

#if defined(SPECTRALGI_OPTIX) && (defined(SG_VCM) || !defined(SG_SPLIT))
#include "volume_connections.cuh"
#endif
