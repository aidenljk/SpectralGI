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
// One packet for both sides of a shared light pass. A single shift stratifies merging passes,
// but would let previous measurements predict the next BPT packet in non-merging Adaptive.
// Use a separate counter stream there, including measuring iterations and after a resume.
SG float packetSample(const OfflineParams& p) {
    const unsigned shift=hash32(p.seed^0x51ed270bu), step=unsigned(p.iteration)*0x9e3779b9u;
    const unsigned g=p.integrator==7 && p.bidirMode==3 ? hash32(shift^step) : shift+step;
    return float(g>>8)*(1.f/16777216.f);
}
// Primary sample space for PSSMLT: values are mutated lazily (Kelemen et al. 2002, as in pbrt-v3).
// ------------------------------------------------------------------ scene helpers
// spec(): lights only (emitters, sky, sun). BSDFs are evaluated per wavelength from reflectance spectra (evalDirS).
inline SP spec(V rgb,const Wavelengths& w) { return unboundedSpectrum(OFF.rgbTable,rgb,w); }
inline V toRgb(const SP& s,const Wavelengths& w) { return spectrumToRgb(spFinite(s),w); }

// Film margin: with the Gaussian pixel filter a film point up to `radius` outside the image still reaches the edge
// pixels, so light tracing accepts it and PSSMLT samples the film over the image grown by the margin.
// Diagnostics (non-strict only, clampRadiance): -5 camera paths alone (s = 0), -6 light sampling alone (s = 1),
// -7 light tracing alone (t = 1), each with weight 1 (connections s,t >= 2 off). Each one alone is unbiased for the
// paths it can produce.
SG int bidirOnly() {
    if (OFF.strict) return 0;
    return OFF.clampRadiance==-5.f?1:OFF.clampRadiance==-6.f || OFF.clampRadiance==-8.f || OFF.clampRadiance==-9.f?2:OFF.clampRadiance==-7.f?3:0;
}
SG float filmMargin() { return OFF.filterRadius>.5f?OFF.filterRadius:0.f; }
struct Camera {
    V pos,fwd,right,up; float tanY=1.f,aspect=1.f,plane=1.f,margin=0.f; int W=1,H=1;
    void init() {
        pos=read3(params.camera); fwd=read3(params.camera+3); right=read3(params.camera+6); up=read3(params.camera+9);
        tanY=params.camera[12]; aspect=params.camera[13]; W=params.width; H=params.height; plane=H/(2.f*tanY);
        margin=filmMargin();
    }
    bool raster(V p,float& px,float& py) const {
        const V rel=p-pos; const float z=dot3(rel,fwd);
        if (z<=1e-5f) return false;
        px=(dot3(rel,right)/(z*tanY*aspect)+1.f)*.5f*W;
        py=(dot3(rel,up)/(z*tanY)+1.f)*.5f*H;
        return px>=-margin && py>=-margin && px<W+margin && py<H+margin;
    }
    // Film area PSSMLT samples camera positions over (pixel units).
    float filmArea() const { return (W+2.f*margin)*(H+2.f*margin); }
    // Pixel-area pdf of a direction (image plane at `plane` pixels): (plane/cos)^2 / cos.
    float pixelPdfW(V dir) const { const float c=dot3(fwd,dir); return c>0.f?(plane/c)*(plane/c)/c:0.f; }
};

struct Lights {
    KeyLight key; bool sun=false, env=false, emit=false;
    float pSun=0.f, pEnv=0.f, pEmit=0.f;
    V center; float radius=1.f;
};
// Infinite lights emit from a disc perpendicular to their direction that covers the scene's bounding sphere AND the
// atmosphere around the camera (haze sphere, fog sphere; see offline.cuh), so every medium vertex a camera path can
// produce can also be produced by a light path (MIS support). With fog on this makes the disc much larger than the
// geometry and light paths of the sun/sky less efficient: the price of a complete strategy.
inline Lights makeLights(V center,float radius) {
    Lights L; const LightPick s=lightStrategies();
    L.key=keyLight(); L.sun=s.sun; L.env=s.env; L.emit=s.emitters;
    L.pSun=s.pSun; L.pEnv=s.pEnv; L.pEmit=s.pEmitters; L.center=center;
    const V toCamera=cameraOrigin()-center;
    L.radius=fmaxf(radius,sqrtf(dot3(toCamera,toCamera))+atmosphereRadius())+16.f;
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

struct Emission { V origin,dir; SP Le; float emissionPdfW,directPdfA,cosLight; bool finite; unsigned medium; int discBin=-1; };
// Medium a lamp face emits into (the water faces next to a lamp are culled by the game, so a light path that started
// in air would never enter the water around it). The mod stores the medium outside each emitter face, queried from
// the world (Emitter.ident.z: 0 air, a water material word); faces of older data are probed (mediumAt).
template<class T> unsigned emitterMedium(const T& tracer,int index,V point,V n) {
    const unsigned m=__float_as_uint(params.emitters[index].ident.z);
    if (m!=EMITTER_MEDIUM_UNKNOWN) return m;
    return mediumAt(tracer,point+n*.05f);
}
// Starts a light subpath: light chosen by the strategy probabilities (emitters by power).
template<class T,class S> bool emit(const T& tracer,const Lights& L,S& rng,const Wavelengths& w,Emission& e) {
    e.medium=0u;
    const float u=rng.next();
    if (L.sun && u<L.pSun) {
        unsigned sd=rng.seed();
        const V toSun=sampleKeyCone(L.key,sd);
        const V Le=keyRadianceSampled(L.key,toSun);
        if (maximum(Le)<=0.f) return false;
        // origin on the disc: uniform, or (Adaptive) the guided mixture over disc bins (guide.cuh, sunDiscDensity)
        float dx,dy;
        if (OFF.guide && OFF.discProb && OFF.discAlpha<1.f && rng.next()>=OFF.discAlpha) {
            constexpr int N=GUIDE_DISC*GUIDE_DISC;
            const int b=min(N-1,upperBound(OFF.discProb,N,rng.next()));
            if (!(OFF.discProb[b]-(b?OFF.discProb[b-1]:0.f)>0.f)) return false;
            dx=-1.f+2.f*(float(b%GUIDE_DISC)+rng.next())/GUIDE_DISC; dy=-1.f+2.f*(float(b/GUIDE_DISC)+rng.next())/GUIDE_DISC;
            if (dx*dx+dy*dy>1.f) return false;                       // a bin's corner beyond the disc: no path
        } else concentric(rng.next(),rng.next(),dx,dy);
        const Frame f=frameOf(toSun);
        e.origin=L.center+toSun*L.radius+(f.t*dx+f.b*dy)*L.radius;
        e.dir=-toSun; e.Le=spec(Le,w);
        const float pdfW=L.pSun/L.key.solid;
        e.directPdfA=pdfW; e.emissionPdfW=pdfW*sunDiscDensity(dx,dy,L.radius); e.cosLight=1.f; e.finite=false;
        e.discBin=sunDiscBin(dx,dy);
        return e.emissionPdfW>0.f;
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
    e.medium=emitterMedium(tracer,index,point,n);
    e.directPdfA=pick/area; e.emissionPdfW=pick/area*c*(1.f/PI); e.cosLight=c; e.finite=true;
    return true;
}

struct Illum { V dir, end; float dist,directPdfW,emissionPdfW,cosAtLight; SP Le; bool finite; };
// Light sampling from p (the s=1 strategy): same choice probabilities as emit().
template<class S> bool illuminate(const Lights& L,V p,S& rng,const Wavelengths& w,Illum& il) {
    const float u=rng.next();
    if (!OFF.strict && OFF.clampRadiance==-8.f && !(L.sun && u<L.pSun)) return false;        // diagnostics: sun only
    if (!OFF.strict && OFF.clampRadiance==-9.f && (L.sun && u<L.pSun)) return false;         // diagnostics: no sun
    if (L.sun && u<L.pSun) {
        unsigned sd=rng.seed();
        il.dir=sampleKeyCone(L.key,sd);
        const V Le=keyRadianceSampled(L.key,il.dir);
        if (maximum(Le)<=0.f) return false;
        float dx,dy; sunDiscCoords(p,il.dir,L.center,L.radius,dx,dy);
        il.Le=spec(Le,w); il.directPdfW=L.pSun/L.key.solid; il.emissionPdfW=il.directPdfW*sunDiscDensity(dx,dy,L.radius);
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
// Vertices keep the ORIGINAL shading normal (makeBsdfRaw). The fallback to the geometric normal (a shading normal
// facing away from the viewer) is applied per evaluation from the CAMERA-SIDE direction: `from` for radiance
// evaluation, `to` for importance. Both ends of a connection therefore evaluate one function of the direction pair,
// whichever end reached the vertex first; sampling and its pdf use the side the path arrived from, the reverse pdf
// the other side, exactly as the reverse path would sample.
inline Bsdf orient(const Bsdf& b,V w) {
    Bsdf r=b;
    if (dot3(r.ng,w)<0.f) { r.ng=-r.ng; r.ns=-r.ns; }
    if (r.leaf) { if (dot3(r.ns,w)<0.f) r.ns=-r.ns; }       // two-sided leaf (Bsdf::leaf): no fallback
    else if (dot3(r.ns,w)<=1e-4f) r.ns=r.ng;
    r.pSpec=specularProbability(r.diffuse,r.f0,fabsf(dot3(r.ns,w)));
    return r;
}
// value: f(from,to) |ns.to| per wavelength (medium: phase), pdf: density of sampling `to` given `from`.
inline SpecEval evalDirS(const Scatter& v,V from,V to,const Wavelengths& w) {
    if (v.medium) { const float ph=henyeyGreenstein(dot3(-from,to),v.g); return {sp(ph),ph}; }
    const Bsdf b=orient(v.bsdf,from);
    const BsdfParts p=evalBsdfParts(b,from,to);
    return {bsdfSpectrum(b,p,w),p.pdf};
}
inline float pdfDir(const Scatter& v,V from,V to) {
    if (v.medium) return henyeyGreenstein(dot3(-from,to),v.g);
    return evalBsdfParts(orient(v.bsdf,from),from,to).pdf;
}
// Sampling pdf of `to` at v as the subpath type that samples it there: camera-type (radiance guide) or light-type
// (importance guide) mixture with the BSDF (guide.cuh); the BSDF pdf alone without guiding.
inline float mixPdf(const Scatter& v,V from,V to,bool camera) { return guideMix(pdfDir(v,from,to),v,to,camera); }
inline float cosAt(const Scatter& v,V d) { return v.medium?1.f:fabsf(dot3(v.bsdf.ng,d)); }
// Light-subpath (importance) factor toward `to`: f(to,wo)|ns.wo| |ng.to|/|ng.wo| (shading-normal adjoint).
inline SP importanceS(const Scatter& v,V to,const Wavelengths& w) {
    if (v.medium) return sp(henyeyGreenstein(dot3(-v.wo,to),v.g));
    const Bsdf b=orient(v.bsdf,to);
    const BsdfParts p=evalBsdfParts(b,to,v.wo);
    const float go=fabsf(dot3(v.bsdf.ng,v.wo));
    return go>1e-6f?bsdfSpectrum(b,p,w)*(fabsf(dot3(v.bsdf.ng,to))/go):sp(0.f);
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
    bool delta;                         // its light passed a specular event since the emission (caustic light)
    bool caustic;                       // pure caustic photon: sun / moon / lamp -> one or more specular events -> this
                                        // vertex (the first non-delta vertex of the path). Adaptive PT tiles merge the surface
                                        // ones and connect to / light-trace the medium ones (offline.cu PtCaustics)
    bool causticScatter;                // surface vertex reached straight from a pure caustic MEDIUM vertex (merged in PT
                                        // tiles with MIS against the connection to that medium vertex; 1/dVCM = its area pdf)
    bool water;                         // medium collision in water (uses existing padding)
    int band;                           // 0: all wavelengths; 1..NW: a wavelength branch (its own chains in the photon grids)
};
// The spatial grid is a broad phase for a *surface* disk. A photon on a step tread has
// the wrong area density for the riser: dividing by the riser's grazing cosine can make
// it arbitrarily bright. Use geometric planes, not shading normals or quad IDs. Opposite
// sides of one sheet can meet (transmission); allow 1 mm for floating-point hit error.
SG bool onMergeDisk(V d,float radius2,V receiver,V photon) {
    return dot3(d,d)<=radius2 && fabsf(dot3(receiver,photon))>.9999f && fabsf(dot3(receiver,d))<1e-3f;
}
struct State {
    V o,d; SP beta; Wavelengths w; Media media; int len; bool finite, specular, light;
    bool look;                          // camera subpath before its first scattering vertex: rays look (scene.cuh VIS_LOOK)
    float dVCM,dVC,dVM, carry;
    int band;                           // 0: the packet's wavelengths together; 1..NW: one wavelength (splitting, offline.cuh)
    int fresh;                          // after a split, at the next scattering vertex: 1 stop there, 2 the one branch going on (x NW)
};
enum Event { ESCAPE, VERTEX, SPECULAR, DEAD };
// side: how a dielectric interface was solved (offline.cuh interfaceSpectralN): its normal (water: the wave normal or
// the face, chosen reciprocally), for the shading-normal adjoint of light paths, and which events may be taken.
struct Hitinfo { V p; Surface sf; Scatter sc; float dist; bool front, medium, film; Boundary b; Interface f; InterfaceSide side; };

// Follows the state's ray to its next event: media (freeFlight in offline.cuh: the same spatial regions and event
// rules as the path tracer and the shadow rays), thin-film transmission (continues), dielectric or film reflection
// (SPECULAR), opaque surface or medium scattering (VERTEX), or escape.
template<class T,class S> Event advance(const T& tracer,State& st,S& rng,Hitinfo& hi) {
    for (int films=0;;) {
        const Hit h=tracer.closest(st.o,st.d,offlineFar(),st.look,true);
        const bool hit=h.t>=0.f;
        const MediumSpec ms=mediumSpectral(st.media.current,st.w);
        const FreeFlight ff=freeFlight(ms,st.media.current,st.o,st.d,hit,h.t,st.beta,st.w,rng);
        if (ff.medium) {
            hi.p=st.o+st.d*ff.t; hi.dist=st.carry+ff.t; hi.medium=true; hi.film=false;
            hi.sc.medium=true; hi.sc.wo=-st.d; hi.sc.g=ff.fog?OFF.fogAnisotropy:ms.g; hi.sc.cell=guideFind(hi.p);
            return VERTEX;
        }
        if (!hit) { hi.dist=st.carry; return ESCAPE; }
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
            hi.f=interfaceSpectralN(st.d,sf.ng,sf.point,sf.material,hi.b,laneWavelength(st.w,st.band),params.camera[C_TIME],hi.side);
            return SPECULAR;
        }
        hi.film=false;
        hi.sc.medium=false; hi.sc.wo=-st.d; hi.sc.bsdf=makeBsdfRaw(sf,-st.d); hi.sc.g=0.f; hi.sc.cell=guideFind(hi.p);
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
// Wavelength branches waiting to be traced. A path splits at most once (only while its wavelengths travel together),
// so NW-1 entries always suffice; `extra` holds the caller's per-branch loop flags. NoSplit: the old collapse to the
// hero wavelength (SPPM visible points: one camera path per pixel).
// A branch carries one wavelength, so it is stored compactly (its channel's throughput only; the packet is the path's).
SG float laneValue(const SP& s,int band) { return band<=1?s.v[0]:band==2?s.v[1]:band==3?s.v[2]:s.v[3]; }
// Common random numbers for wavelength branches: every branch of one split continues from the random state the split
// left (rngSave / rngRestore), so the branches take the same decisions (free-flight distances, light samples, lobes)
// on their slightly different rays. Each branch stays an ordinary sample of its own wavelength (unbiased); sharing the
// numbers only correlates them, which is what lets the RGB weights of the four wavelengths cancel again - with
// independent numbers a dispersed path's colour noise was that of single-wavelength samples (red ~200x a packet's for
// water light). Samplers without a plain state (PSSMLT's primary samples) keep their own order.
template<class S> SG unsigned rngSave(const S&) { return 0u; }
SG unsigned rngSave(const Rng& r) { return r.s; }
template<class S> SG void rngRestore(S&,unsigned) {}
SG void rngRestore(Rng& r,unsigned s) { if (s) r.s=s; }
template<int N> struct SplitStack {
    struct Branch { V o,d; float beta,dVCM,dVC,dVM; Media media; int len; unsigned flags, rng; };
    Branch b[N]; int n=0;
    static constexpr bool enabled=true;
    void push(const State& st,unsigned x,unsigned rng) {
        if (n>=N) return;
        Branch& r=b[n++];
        r.o=st.o; r.d=st.d; r.beta=laneValue(st.beta,st.band); r.dVCM=st.dVCM; r.dVC=st.dVC; r.dVM=st.dVM;
        r.media=st.media; r.len=st.len; r.rng=rng;
        r.flags=unsigned(st.band)|(st.finite?8u:0u)|(st.specular?16u:0u)|(st.light?32u:0u)|(unsigned(st.fresh)<<6)|(st.look?256u:0u)|(x<<9);
    }
    // st keeps the path's wavelength packet (splitting leaves it unchanged)
    template<class S> bool pop(State& st,unsigned& x,S& rng) {
        if (!n) return false;
        const Branch& r=b[--n];
        st.o=r.o; st.d=r.d; st.dVCM=r.dVCM; st.dVC=r.dVC; st.dVM=r.dVM; st.media=r.media; st.len=r.len; st.carry=0.f;
        st.band=int(r.flags&7u); st.finite=r.flags&8u; st.specular=r.flags&16u; st.light=r.flags&32u; st.fresh=int((r.flags>>6)&3u); st.look=r.flags&256u; x=r.flags>>9;
        st.beta=bandOnly(sp(r.beta),st.band-1);
        if (OFF.waveCrn) rngRestore(rng,r.rng);
        return true;
    }
};
struct NoSplit { static constexpr bool enabled=false; void push(const State&,unsigned,unsigned) {} template<class S> bool pop(State&,unsigned&,S&) { return false; } };

// Leaves a specular vertex along newDir (normal used: the interface's solved normal, for the importance adjoint).
template<class S> bool leaveSpecular(State& st,const Hitinfo& hi,V newDir,S& rng) {
    // Importance through a delta interface solved on a shading normal Ns (water waves) that is not the face Ng:
    // the adjoint carries |wo.Ns||wi.Ng| / (|wo.Ng||wi.Ns|) (reflection and refraction alike; 1 on flat faces).
    // Radiance (camera paths) needs no factor. Photons and VCM light vertices pass the same code.
    if (st.light && !hi.film) {
        const V wo=-st.d, ns=sideNormal(hi.side,st.d,hi.sf.ng);
        const float num=fabsf(dot3(wo,ns))*fabsf(dot3(newDir,hi.sf.ng));
        const float den=fabsf(dot3(wo,hi.sf.ng))*fabsf(dot3(newDir,ns));
        st.beta=den>0.f?st.beta*(num/den):sp(0.f);
    }
    const float c=fabsf(dot3(hi.sf.ng,newDir));
    st.dVCM=0.f; st.dVC*=c; st.dVM*=c;
    st.o=offsetPoint(hi.sf.point,hi.sf.ng,newDir); st.d=newDir;
    ++st.len;
    return deepRoulette(st,rng);
}
// Specular event: reflection or refraction (hero - or the branch's wavelength - decides, the other wavelengths are
// weighted; a dispersive refraction of the whole packet splits it into single-wavelength branches, see offline.cuh
// bandOnly). extra: the caller's loop flags, stored with each new branch.
template<class S,class Split> bool specularEvent(State& st,const Hitinfo& hi,S& rng,Split& split,unsigned extra=0u) {
    V newDir;
    if (hi.film) newDir=st.d-hi.sf.ng*(2.f*dot3(st.d,hi.sf.ng));
    else {
        const Interface& f=hi.f;
        const bool disp=dispersive(hi.b.from,hi.b.to) && !(OFF.dispDiag&(st.light?2:1));
        const bool packet=st.band==0 && !singleWavelength(st.w);
        if (rng.next()<f.fresnel) {
            if (!hi.side.rOk) return false;                 // absorbed (reciprocal wave normal)
            if (disp && packet)
                #pragma unroll
                for (int i=1;i<NW;++i) {
                    bool ok;
                    const Interface fi=interfaceOnNormal(st.d,hi.sf.ng,hi.b,st.w.l[i],hi.side,ok);
                    st.beta.v[i]*=fi.fresnel/fmaxf(f.fresnel,1e-6f);
                }
            newDir=f.reflected;
        } else {
            if (!hi.side.tOk) return false;
            V outDir=f.refracted; float outEta=f.eta;
            if (disp && packet) {
                if (OFF.waveSplit==1 && !st.light && st.specular && hi.b.next.current) {
                    // camera paths ENTERING a medium before any scattering vertex: the hero wavelength alone, x NW (as
                    // offlineSample: splitting there multiplied the whole path, merges included, by four); the pdf form,
                    // as the light paths' collapse, so two collapsed ends compensate once (combined)
                    terminateSecondary(st.w);
                } else if (Split::enabled && OFF.waveSplit && (!st.light || OFF.waveSplit==2 || (OFF.reconnect && !(OFF.reconnect&8)) || sameMedium(hi.b.next.current,cameraMediumOf()))) {
                    // (with the reconnection, camera paths keep all four wavelengths behind the water too: photons there
                    // split as well, so a merge is not single-wavelength from the light side)
                    // (light paths split only into the camera's own medium: a camera path meets photons in another medium
                    // through a dispersive interface too, collapsed to the hero (above), so only their hero lane would be
                    // used - the other three were light-pass cost for nothing: pool from above, relMSE x1.4)
                    // every branch is evaluated at its next scattering vertex (stored photon, light sampling, merging), then one
                    // of them, chosen here uniformly, goes on x NW (offline.cuh): the dispersed light keeps all wavelengths
                    // where it lands, the rest of the path costs what one path costs
                    const int go=min(NW-1,int(rng.next()*NW));
                    const unsigned crn=rngSave(rng);           // every branch continues from here (common random numbers)
                    #pragma unroll
                    for (int i=1;i<NW;++i) {
                        bool ok;
                        const Interface fi=interfaceOnNormal(st.d,hi.sf.ng,hi.b,st.w.l[i],hi.side,ok);
                        if (!ok) continue;                      // total reflection (or absorbed) for this wavelength
                        State b=st;
                        b.band=i+1; b.media=hi.b.next; b.fresh=i==go?2:1;
                        b.beta=bandOnly(st.beta,i)*((1.f-fi.fresnel)/fmaxf(1.f-f.fresnel,1e-6f)*(st.light?1.f:fi.eta*fi.eta));
                        if (!spZero(b.beta) && leaveSpecular(b,hi,fi.refracted,rng)) split.push(b,extra,crn);
                    }
                    if (OFF.waveCrn) rngRestore(rng,crn);       // (a deep roulette above must not move the shared state)
                    st.band=1; st.beta=bandOnly(st.beta,0); st.fresh=go==0?2:1;
                } else terminateSecondary(st.w);
            }
            newDir=outDir; st.media=hi.b.next;
            if (!st.light) st.beta=st.beta*(outEta*outEta);  // radiance across the interface; importance unscaled
        }
    }
    return leaveSpecular(st,hi,newDir,rng);
}

// lightPaths: light subpaths per iteration (connections, merging), or for PSSMLT the film area its camera positions
// are drawn over (pixel units, margin included), which need not be an integer.
struct Config {
    bool useVC=true, useVM=false, ppm=false;
    bool causticOnly=false;             // light pass for pure caustic photons only (ends at the first non-delta vertex)
    float rel=1.f;                      // camera paths: relMSE weight of their importance records (Adaptive tiles)
    float vmFactor=0.f, vcFactor=0.f, vmNorm=0.f, radius2=0.f;
    float lightPaths=1.f;
};

// Scattering from a non-specular vertex (camera: radiance, light: importance), with the MIS update.
template<class S> bool scatter(State& st,const Hitinfo& hi,S& rng,const Config& cfg) {
    // wavelength branches: evaluated at this vertex, then only the chosen one goes on, x NW (see specularEvent)
    if (st.fresh) { const bool goOn=st.fresh==2; st.fresh=0; if (!goOn) return false; st.beta=st.beta*float(NW); }
    V wi;
    const bool camera=!st.light;
    const float a=guideMixture(hi.sc,camera);
    if (a<1.f && rng.next()>=a) guideSample(hi.sc,camera,rng,wi);       // the guide part of the mixture
    else if (!sampleScatter(hi.sc,rng,wi)) return false;
    SpecEval fwd=evalDirS(hi.sc,hi.sc.wo,wi,st.w);
    fwd.pdf=guideMix(fwd.pdf,hi.sc,wi,camera);
    if (!(fwd.pdf>0.f)) return false;
    const float rev=mixPdf(hi.sc,wi,hi.sc.wo,!camera);
    SP f;
    if (st.light) f=importanceS(hi.sc,wi,st.w)*(1.f/fwd.pdf);
    else f=fwd.value*(1.f/fwd.pdf);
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
    st.look=false;
    st.o=hi.medium?hi.p:offsetPoint(hi.p,hi.sc.bsdf.ng,wi); st.d=wi;
    ++st.len;
    return (OFF.maxDepth<=0 || st.len<=OFF.maxDepth+1) && deepRoulette(st,rng);
}

// ------------------------------------------------------------------ strategies
struct Splat { float x,y; V rgb; };

// Transmittance of a connection segment (media, films; dielectrics block).
template<class T> SP visibility(const T& tracer,V from,V to,Media media,const Wavelengths& w,unsigned seed,bool look=false) {
    const V d=to-from; const float l=sqrtf(dot3(d,d));
    if (!(l>1e-6f)) return sp(0.f);
    return shadowSpectral(tracer,from,d*(1.f/l),l,media,w,seed,look);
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
template<class T> bool connectCamera(const T& tracer,const Camera& cam,const State& st,const Hitinfo& hi,const Config& cfg,Splat& out,bool unweighted=false,float* wLightOut=nullptr) {
    float px,py;
    if (!cam.raster(hi.p,px,py)) return false;
    V toCam=cam.pos-hi.p; const float d2=dot3(toCam,toCam), d=sqrtf(d2);
    if (!(d>1e-5f)) return false;
    toCam=toCam*(1.f/d);
    const float cosCam=dot3(cam.fwd,-toCam);
    if (cosCam<=0.f) return false;
    const SP value=importanceS(hi.sc,toCam,st.w);
    if (spMax(value)<=0.f) return false;
    const float rev=mixPdf(hi.sc,toCam,hi.sc.wo,true);
    const float c=cosAt(hi.sc,toCam);
    const float imageToSolid=(cam.plane/cosCam)*(cam.plane/cosCam)/cosCam;
    const float cameraPdfA=imageToSolid*c/d2;
    const bool merge=!hi.medium && cfg.useVM;
    const float wLight=(cameraPdfA/cfg.lightPaths)*((merge?cfg.vmFactor:0.f)+st.dVCM+st.dVC*rev);
    float mis=cfg.useVC?1.f/(wLight+1.f):1.f;
    if (bidirOnly()) mis=bidirOnly()==3?1.f:0.f;
    if (unweighted) mis=1.f;
    if (wLightOut) *wLightOut=(cameraPdfA/cfg.lightPaths)*(st.dVCM+st.dVC*rev);   // (medium vertex: no merging term)
    const SP Tr=visibility(tracer,startOf(hi,toCam),cam.pos,st.media,st.w,hash32(__float_as_uint(px)*31u^__float_as_uint(py)),true);
    if (spZero(Tr)) return false;
    const SP contrib=st.beta*value*Tr*(mis*imageToSolid/(d2*cfg.lightPaths));
    out={px,py,toRgb(contrib,st.w)};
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
    const SP Tr=il.finite?visibility(tracer,from,il.end,st.media,st.w,sd):shadowSpectral(tracer,from,il.dir,RAY_INFINITE,st.media,st.w,sd);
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
inline V escapeRadiance(const Lights& L,const State& st,const Config& cfg) {
    const V sky=skyRadiance(st.d), sun=st.media.current?gray(0.f):keyRadiance(L.key,st.d);
    // Primary rays, and escapes from inside a medium (water beyond the traced geometry: neither light sampling nor a
    // light path from the sky disc reaches these paths) belong to this strategy alone.
    if (st.len==1 || st.media.current) return toRgb(st.beta*(spec(sky,st.w)+spec(sun,st.w)),st.w);   // each light spectralised on its own
    if (!cfg.useVC && !st.specular) return gray(0.f);                  // PPM: merging owns these paths
    const float disc=PI*L.radius*L.radius;
    float wSky=0.f, wSun=0.f;
    if (L.env) { const float p=L.pEnv*envPdf(st.d); wSky=1.f/(1.f+p*st.dVCM+p/disc*st.dVC); }
    if (L.sun && maximum(sun)>0.f) {
        // origin density of the light path that would produce this escape (its start projected onto the disc; the
        // ray origin is offset 1e-4 from its surface: a disc bin boundary between the two is a ~1e-5 event)
        float dx,dy; sunDiscCoords(st.o,st.d,L.center,L.radius,dx,dy);
        const float p=L.pSun/L.key.solid;
        wSun=1.f/(1.f+p*st.dVCM+p*sunDiscDensity(dx,dy,L.radius)*st.dVC);
    }
    if (!cfg.useVC) wSky=wSun=1.f;
    if (bidirOnly()) wSky=wSun=bidirOnly()==1?1.f:0.f;
    return toRgb(st.beta*(spec(sky,st.w)*wSky+spec(sun,st.w)*wSun),st.w);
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
    return {x+.5f+OFF.filmShift[0]+fx,y+.5f+OFF.filmShift[1]+fy};
}
// (film position -> the frame of unshifted pixel centres: pixel i's filter is centred at i + .5 + filmShift)
template<class F> void filteredSplat(float x,float y,int W,int H,F&& add) {
    x-=OFF.filmShift[0]; y-=OFF.filmShift[1];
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
    st.o=e.origin; st.d=e.dir; st.w=w; st.media={e.medium,0u}; st.len=1; st.finite=e.finite; st.specular=false; st.light=true; st.look=false;
    st.beta=e.Le*((e.finite?e.cosLight:1.f)/e.emissionPdfW);
    st.dVCM=e.directPdfA/e.emissionPdfW;
    st.dVC=(e.finite?e.cosLight:1.f)/e.emissionPdfW;
    st.dVM=st.dVC*cfg.vcFactor;
    Hitinfo hi;
    // Adaptive: photons train the radiance guide; a sun path's score (its flux times the importance density of the
    // cells it reaches) trains the disc it started from. Both only feed the NEXT iterations' tables.
    float score=0.f; bool delta=false;      // delta: a specular event since the emission (light sampling cannot)
    bool lastDelta=false;                   // a specular event since the previous vertex
    bool scattered=false;                   // a non-delta vertex since the emission (no pure caustic photon after it)
    bool afterCausticMedium=false;          // the previous vertex was a pure caustic medium vertex
    const bool smallSource=e.finite || e.discBin>=0;     // lamps and the key light (sun / moon); not the sky
    struct Scored { int bin; float& s; ~Scored() { discRecord(bin,s); } } scored{e.discBin,score};
    // wavelength branches (dispersive refraction): traced one after the other, each with the loop flags of its split
    SplitStack<NW-1> pending;
    // (one pop site, outside the tracing loop: the state stays in registers while a branch is traced)
    for (unsigned x=0;;) {
    for (;;) {
        const Event ev=advance(tracer,st,rng,hi);
        if (ev==ESCAPE || ev==DEAD) break;
        hitUpdate(st,hi);
        if (ev==SPECULAR) {
            delta=true; lastDelta=true;
            if (!specularEvent(st,hi,rng,pending,3u|(scattered?4u:0u)|(afterCausticMedium?8u:0u))) break;
            continue;
        }
        const bool caustic=delta && !scattered && smallSource;
        const bool causticScatter=afterCausticMedium && !lastDelta && !hi.medium;
        if (OFF.guideTrain) {
            const float wgt=guideWeight(st.beta);
            // the first light vertex only says where the light is (light sampling's job): no direction record
            // (unless the light came through a dielectric or mirror: then nothing else finds it). Pure caustic
            // photons are left out where merging owns that light (OFF.causticOwned): camera paths need not go there.
            if ((st.len>1 || delta) && !((caustic || causticScatter) && OFF.causticOwned)) guideRecord(hi.p,hi.sc.wo,wgt,GUIDE_PHOTON);
            if (hi.sc.cell>=0 && OFF.guideImp) score+=wgt*OFF.guideImp[hi.sc.cell];
        }
        if (cfg.useVC || cfg.useVM) {
            Vertex v; v.p=hi.p; v.beta=st.beta; v.sc=hi.sc; v.dVCM=st.dVCM; v.dVC=st.dVC; v.dVM=st.dVM; v.len=st.len;
            v.single=singleWavelength(st.w); v.mergeable=!hi.medium; v.delta=delta; v.caustic=caustic; v.causticScatter=causticScatter; v.band=st.band;
            v.water=hi.medium && kind(st.media.current)==3;
            sink.vertex(v);
        }
#ifdef SPECTRALGI_OPTIX
        // Path-traced tiles with caustic merging: the camera seeing a pure caustic MEDIUM vertex straight (camera ->
        // medium -> specular chain -> small light) is shared by light tracing and the path tracer's own camera path,
        // MIS (balance) with the path tracer's k samples per pixel (ptCausticSplat / PtCaustics::sunWeight).
        // The camera beam owns this class exclusively when active in water.
        if (caustic && hi.medium && OFF.ptCaustics && !(OFF.ptcOff&1) &&
            !(kind(st.media.current)==3 && cameraWaterBeam())) {
            Splat s; float wl=0.f;
            if (connectCamera(tracer,cam,st,hi,cfg,s,true,&wl)) ptCausticSplat(s,wl);
        }
#endif
        scattered=true;
        afterCausticMedium=caustic && hi.medium;
        // nothing after the first non-delta vertex is a pure caustic photon (one more vertex after a medium one)
        if (cfg.causticOnly && !afterCausticMedium) break;
        lastDelta=false;
        if (sink.wantsSplats() && cfg.useVC) { Splat s; if (connectCamera(tracer,cam,st,hi,cfg,s)) sink.splat(s); }
        if (!scatter(st,hi,rng,cfg)) break;
    }
        if (!pending.pop(st,x,rng)) return;
        delta=x&1u; lastDelta=x&2u; scattered=x&4u; afterCausticMedium=x&8u;
    }
}

// Camera subpath through pixel position (px, py). own: this sample's light vertices (count(), at(i));
// merger.merge(st,hi,cfg): vertex merging at a surface vertex (VCM / PPM).
template<class T,class S,class Own,class Merger> V cameraSubpath(const T& tracer,const Lights& L,const Camera& cam,S& rng,const Wavelengths& w,
                                                                  float px,float py,const Config& cfg,const Own& own,Merger& merger) {
    State st{};
    st.o=cam.pos; st.d=rayDirectionSized(params.camera,px,py,cam.W,cam.H); st.w=w;
    st.media={cameraMediumOf(),0u}; st.len=1; st.finite=true; st.specular=true; st.light=false; st.look=true;
    st.beta=sp(1.f);
    st.dVCM=cfg.lightPaths/fmaxf(cam.pixelPdfW(st.d),1e-30f); st.dVC=0.f; st.dVM=0.f;
    V color=gray(0.f);
    Hitinfo hi;
    bool delta=false;                        // a specular event since the camera (importons, see below)
    SplitStack<NW-1> pending;                // wavelength branches (dispersive refraction), traced in turn
    for (unsigned x=0;;) {
    for (;;) {
        const Event ev=advance(tracer,st,rng,hi);
        if (ev==DEAD) break;
        if (ev==ESCAPE) { color=color+escapeRadiance(L,st,cfg); break; }
        hitUpdate(st,hi);
        if (ev==VERTEX && !hi.medium && kind(hi.sf.material)==5 && hi.front && (cfg.useVC || st.specular || st.len==1)) {
            const float wE=cfg.useVC?emitterWeight(L,st,hi):1.f;
            color=color+toRgb(st.beta*spec(hi.sf.emission,st.w)*wE,st.w);
        }
        if (ev==SPECULAR) { delta=true; if (!specularEvent(st,hi,rng,pending)) break; continue; }
        // importons (light-path guide); the first camera vertex only points at the camera (light tracing's job): it
        // counts for the cell's importance (sun disc scores) but not for directions
        // (cfg.rel: relMSE weight of the pixel's tile, Adaptive; 1 otherwise)
        if (OFF.guideTrain) guideRecord(hi.p,hi.sc.wo,guideWeight(st.beta)*cfg.rel,st.len>1 || delta?GUIDE_IMPORTON:GUIDE_IMPORTANCE);
        if (cfg.useVC) {
            color=color+directLight(tracer,L,st,hi,rng,cfg);
            // own.scale(): a fixed-capacity store keeps a uniform subset of the light vertices (reservoir); each kept
            // one stands for seen/K of them, so every connection strategy stays unbiased.
            V connected=gray(0.f);
            for (int i=0;i<own.count();++i) {
                const Vertex& lv=own.at(i);
                if (OFF.maxDepth>0 && st.len+lv.len>OFF.maxDepth+1) continue;
                if (spZero(st.beta*lv.beta)) continue;      // wavelength branches of different lanes never meet
                connected=connected+connect(tracer,st,hi,lv,cfg,rng.seed());
            }
            color=color+connected*own.scale();
        }
        if (cfg.useVM && !hi.medium) {
            color=color+merger.merge(st,hi,cfg);
            if (cfg.ppm) break;
        }
        if (!scatter(st,hi,rng,cfg)) break;
    }
        if (!pending.pop(st,x,rng)) break;
        delta=true;
    }
    return color;
}

// Fixed-capacity storage usable on the GPU (local memory) and the CPU: reservoirs (Algorithm R) instead of
// truncation. Beyond the capacity every item is kept with probability K/seen, and the kept ones are weighted
// seen/K (scale()), so the stored subset estimates the full sum without bias. The replacement choices come from
// `salt`, one random number per reservoir drawn by its owner from its own random stream (PSSMLT: a primary sample,
// so the result stays a deterministic function of the primary samples) - independent of the items themselves, as
// Algorithm R needs (hashing the item's position made the choice a fixed function of the path).
constexpr int LOCAL_VERTICES=16, MLT_SPLATS=32;
SG unsigned reservoirSlot(unsigned salt,unsigned seen) { return hash32(salt^hash32(seen*0x27d4eb2fu+0x9e3779b9u))%seen; }
SG unsigned saltOf(float u) { return hash32(__float_as_uint(u)*0x85ebca6bu+0xc2b2ae35u); }
template<int K> struct LocalVertices {
    Vertex v[K]; int n=0, seen=0; unsigned salt=0;
    void vertex(const Vertex& x) {
        ++seen;
        if (n<K) { v[n++]=x; return; }
        const unsigned j=reservoirSlot(salt,unsigned(seen));
        if (j<unsigned(K)) v[j]=x;
    }
    int count() const { return n; }
    const Vertex& at(int i) const { return v[i]; }
    float scale() const { return seen>K?float(seen)/float(K):1.f; }
    int subsampled() const { return seen>K?seen-K:0; }     // vertices represented by others (reported only)
};
template<int N> struct SplatList {
    Splat s[N]; int n=0, seen=0, subsampled=0, subsampledVertices=0; unsigned salt=0;
    void splat(const Splat& x) {
        ++seen;
        if (n<N) { s[n++]=x; return; }
        const unsigned j=reservoirSlot(salt,unsigned(seen));
        if (j<unsigned(N)) s[j]=x;
    }
    float scale() const { return seen>N?float(seen)/float(N):1.f; }
};
template<class Vs,class Ps> struct PairSink {
    Vs* vs; Ps* ps;
    void vertex(const Vertex& x) { if (vs) vs->vertex(x); }
    void splat(const Splat& x) { if (ps) ps->splat(x); }
    bool wantsSplats() const { return ps!=nullptr; }
};
struct NoMerger { V merge(const State&,const Hitinfo&,const Config&) { return gray(0.f); } };

// PSSMLT evaluation over BPT: one light subpath (reservoir of LOCAL_VERTICES connectable vertices) and one camera
// subpath from the primary samples; contributions (the camera splat + a reservoir of MLT_SPLATS-1 light-tracing
// splats, weighted) and their luminance. The camera position is uniform over the film grown by the filter margin
// (Camera::filmArea), so pixels at the image border receive every film point their filter reaches; MIS and splats
// are in the measure of one film sample over that area (expected contribution = pixel value / area).
template<class T,class S> float mltEvaluate(const T& tracer,const Lights& L,const Camera& cam,S& ps,SplatList<MLT_SPLATS>& out) {
    out.n=0; out.seen=0;
    Config cfg; cfg.useVC=true; cfg.useVM=false; cfg.lightPaths=cam.filmArea();
    const Wavelengths w=sampleWavelengths(ps.next());
    const float px=-cam.margin+ps.next()*(cam.W+2.f*cam.margin), py=-cam.margin+ps.next()*(cam.H+2.f*cam.margin);
    LocalVertices<LOCAL_VERTICES> own;
    SplatList<MLT_SPLATS-1> splats;
    own.salt=saltOf(ps.next()); splats.salt=saltOf(ps.next());     // reservoir choices: primary samples too
    PairSink<LocalVertices<LOCAL_VERTICES>,SplatList<MLT_SPLATS-1>> sink{&own,&splats};
    lightSubpath(tracer,L,cam,ps,w,cfg,sink);
    NoMerger nm;
    const V c=cameraSubpath(tracer,L,cam,ps,w,px,py,cfg,own,nm);
    out.splat({px,py,finite3(c)});
    const float k=splats.scale();
    for (int i=0;i<splats.n;++i) out.splat({splats.s[i].x,splats.s[i].y,finite3(splats.s[i].rgb)*k});
    out.subsampled=splats.seen>splats.n?splats.seen-splats.n:0; out.subsampledVertices=own.subsampled();
    // Target function: luminance weights on the ABSOLUTE channel values. A few hero wavelengths give RGB with
    // negative channels (deep blue samples: negative red/green), so the plain luminance of a sample with real
    // contributions can be <= 0; such states were never accepted and their light was lost (sunlit water: blue
    // -50%, the pool floor at 13-23% of PT). Any f > 0 wherever a splat is non-zero keeps PSSMLT unbiased.
    float f=0.f;
    for (int i=0;i<out.n;++i) { const V c=out.s[i].rgb; f+=.2126f*fabsf(c.x)+.7152f*fabsf(c.y)+.0722f*fabsf(c.z); }
    return isfinite(f)?f:0.f;
}
// Markov chains target min(f, cap) instead of f (any target that is > 0 wherever a contribution is non-zero keeps
// PSSMLT unbiased: image = b' E[splat / f'] with b' = E[f']). Uncapped, one sunlit path through the water surface
// (f ~ 1e5 times a typical path) took most chains at the bootstrap and kept them: one pixel held the image's energy.
// The cap comes from one half of the bootstrap; the other half seeds the chains and estimates b' (independent).
SG float mltTarget(float f) { return OFF.mltCap>0.f?fminf(f,OFF.mltCap):f; }
// The cap: 4x the 99th percentile of the non-zero raw values of the even bootstrap samples (host.cpp, offline.cpp).


// ------------------------------------------------------------------ SPPM paths (shared)
struct VisiblePoint { V p; Scatter sc; SP beta; Wavelengths w; int valid; };   // w: the camera path's (possibly collapsed) packet

// Camera path of one SPPM iteration: through specular events and media (light sampling + BSDF sampling at medium
// vertices, continuing by the phase function) to the first surface vertex, the visible point. Returns the direct
// light gathered on the way (emission on specular paths, light sampling + BSDF sampling with the power heuristic).
template<class T,class S> V sppmCamera(const T& tracer,const Lights& L,const Camera& cam,S& rng,const Wavelengths& w,float px,float py,VisiblePoint& vp) {
    Config cfg; cfg.useVC=true; cfg.useVM=false; cfg.lightPaths=1;
    State st{};
    st.o=cam.pos; st.d=rayDirectionSized(params.camera,px,py,cam.W,cam.H); st.w=w;
    st.media={cameraMediumOf(),0u}; st.len=1; st.finite=true; st.specular=true; st.light=false; st.look=true;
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
        if (ev==SPECULAR) { NoSplit ns; if (!specularEvent(st,hi,rng,ns)) break; continue; }   // one visible point per pixel
        {
            Illum il;
            if (illuminate(L,hi.p,rng,st.w,il) && (il.finite || !st.media.current)) {
                const SpecEval e=evalDirS(hi.sc,hi.sc.wo,il.dir,st.w);
                if (spMax(e.value)>0.f) {
                    unsigned sd=rng.seed();
                    const V from=startOf(hi,il.dir);
                    const SP Tr=il.finite?visibility(tracer,from,il.end,st.media,st.w,sd):shadowSpectral(tracer,from,il.dir,RAY_INFINITE,st.media,st.w,sd);
                    const float mis=misWeight(il.directPdfW,e.pdf);
                    if (!spZero(Tr)) direct=direct+toRgb(st.beta*e.value*il.Le*Tr*(mis/il.directPdfW),st.w);
                }
            }
            V wi;
            if (sampleScatter(hi.sc,rng,wi)) {
                const SpecEval e=evalDirS(hi.sc,hi.sc.wo,wi,st.w);
                if (e.pdf>0.f && spMax(e.value)>0.f) {
                    State probe=st; probe.d=wi; probe.o=startOf(hi,wi); probe.beta=st.beta*e.value*(1.f/e.pdf);
                    Hitinfo h2;
                    Event e2=advance(tracer,probe,rng,h2);
                    bool delta=false;            // went through dielectric / film reflections (light sampling cannot)
                    while (e2==SPECULAR && hi.medium) {
                        probe.carry=0.f;
                        NoSplit ns;
                        if (!specularEvent(probe,h2,rng,ns)) { e2=DEAD; break; }
                        delta=true;
                        e2=advance(tracer,probe,rng,h2);
                    }
                    if (e2==ESCAPE) {
                        // from inside a medium (water beyond the geometry) light sampling cannot reach the sky: weight 1
                        const bool inside=probe.media.current!=0u;
                        const V dir=probe.d, sky=skyRadiance(dir), sun=inside?gray(0.f):keyRadiance(L.key,dir);
                        const float ws=delta || inside?1.f:L.env?misWeight(e.pdf,L.pEnv*envPdf(dir)):1.f;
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
    st.o=e.origin; st.d=e.dir; st.w=w; st.media={e.medium,0u}; st.len=1; st.finite=e.finite; st.light=true; st.look=false;
    st.beta=e.Le*((e.finite?e.cosLight:1.f)/e.emissionPdfW);
    Hitinfo hi;
    SplitStack<NW-1> pending;                // photons split per wavelength at dispersive refractions
    unsigned x=0;
    for (;;) {
        const Event ev=advance(tracer,st,rng,hi);
        if (ev==ESCAPE || ev==DEAD) { if (pending.pop(st,x,rng)) continue; break; }
        st.carry=0.f;
        if (ev==SPECULAR) { if (!specularEvent(st,hi,rng,pending)) { if (pending.pop(st,x,rng)) continue; break; } continue; }
        if (!hi.medium && st.len>1) deposit(hi,st);
        if (!scatter(st,hi,rng,cfg)) { if (pending.pop(st,x,rng)) continue; break; }
    }
}
// Flux a photon at a surface vertex adds to a visible point (pure BSDF value: photon power is per area).
// Photon power is a density over the geometric surface (|Ng.wi| per area); the path tracer's kernel is
// value = f |Ns.wi|, so the merge uses value / |Ng.wi| (not f alone). Either end may have collapsed to the hero
// wavelength: the product then keeps only the hero and the compensation is applied once.
inline V sppmFlux(const VisiblePoint& vp,const Hitinfo& hi,const State& st) {
    const SpecEval e=evalDirS(vp.sc,vp.sc.wo,hi.sc.wo,vp.w);
    const float cg=fabsf(dot3(vp.sc.bsdf.ng,hi.sc.wo));
    if (spMax(e.value)<=0.f || cg<1e-5f) return gray(0.f);
    const bool single=singleWavelength(vp.w) || singleWavelength(st.w);
    SP phi=vp.beta*e.value*(1.f/cg)*st.beta;
    if (single) phi=heroOnly(phi);
    return finite3(toRgb(phi,single?combined(vp.w,true):vp.w));
}

} // namespace bidir
