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
// The primary sample space stores 24-bit floats. Keep the high bits
// monotone in one dimension for small steps, and take the low eight
// from another. Bootstrap and replay consume the same two dimensions.
template<class S> unsigned lampWord(S& rng) {
    const unsigned high=unsigned(rng.next()*16777216.f);
    const unsigned low=unsigned(rng.next()*256.f);
    return (high<<8)|low;
}
inline unsigned lampWord(Rng& rng) { return randomWord(rng.s); }

// Merging compares each camera vertex with many light paths. It needs
// the same wavelengths throughout the pass. Connection-only Adaptive
// uses just one light subpath per camera sample. Key both sides by its
// index to avoid a frame-wide colour fluctuation. The new iteration key
// must stay independent of past samples used by the tile scheduler.
SG float packetSample(const OfflineParams& p,unsigned lightPath) {
    if(p.integrator!=7 || p.bidirMode!=3) return p.sharedPacket;
    const unsigned key=hash32((p.seed^0x51ed270bu)+unsigned(p.iteration)*0x9e3779b9u);
    return float(hash32(key^lightPath*0x94d049bbu)>>8)*(1.f/16777216.f);
}
// Primary sample space for PSSMLT: values are mutated lazily (Kelemen et al. 2002, as in pbrt-v3).
// ------------------------------------------------------------------ scene helpers
// spec(): lights only (emitters, sky, sun). BSDFs are evaluated per wavelength from reflectance spectra (evalDirS).
inline SP spec(V rgb,const Wavelengths& w,V dir,SpectralSource source) {
    return sourceSpectrum(rgb,w,dir,source);
}
inline V toRgb(const SP& s,const Wavelengths& w) { return filmRgb(spFinite(s),w); }

// Diagnostics (non-strict only, clampRadiance): -5 camera paths alone (s = 0), -6 light sampling alone (s = 1),
// -7 light tracing alone (t = 1), each with weight 1 (connections s,t >= 2 off). Each one alone is unbiased for the
// paths it can produce.
SG int bidirOnly() {
    if (OFF.strict) return 0;
    return OFF.clampRadiance==-5.f?1:OFF.clampRadiance==-6.f || OFF.clampRadiance==-8.f || OFF.clampRadiance==-9.f?2:OFF.clampRadiance==-7.f?3:0;
}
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
    // Authored droplets may sit outside the terrain and atmosphere
    // bounds. Expand only the emission disk, not the open water path.
    if(mistActive()) radius=fmaxf(radius,mist::radius(params.waves.mist,center));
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
        // The launch disc can be above the cloud deck. Apply its shadow when the
        // ray first touches matter, just as a connection or an escaped camera ray does.
        const V Le=L.key.sun && toSun.y<-.015f?gray(0.f):L.key.E*(keyProfile(toSun)/L.key.solid);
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
        e.dir=-toSun; e.Le=spec(Le,w,toSun,KeySource);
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
        e.dir=-toSky; e.Le=spec(Le,w,toSky,EnvironmentSource);
        const float pdfW=L.pEnv*pdf;
        e.directPdfA=pdfW; e.emissionPdfW=pdfW/(PI*L.radius*L.radius); e.cosLight=1.f; e.finite=false;
        return true;
    }
    if (!L.emit) return false;
    const int index=globalEmitter(lampWord(rng));
    const Emitter& em=params.emitters[index];
    V point,n;
    const auto coord=emitterPoint(em,rng.next(),rng.next(),rng.next(),point,n);
    const V Le=emitterRadiance(em,coord);
    if (maximum(Le)<=0.f) return false;
    const V d=cosineHemisphere(n,rng.next(),rng.next());
    const float c=dot3(d,n);
    if (c<=1e-6f) return false;
    const float pick=emitterPick(L,index), area=fmaxf(em.corner.w,1e-12f);
    e.origin=offsetPoint(point,n,d); e.dir=d; e.Le=sourceSpectrum(Le,w,-d,LampSource,{point,n});
    e.medium=emitterMedium(tracer,index,point,n);
    e.directPdfA=pick/area; e.emissionPdfW=pick/area*c*(1.f/PI); e.cosLight=c; e.finite=true;
    return true;
}

struct Illum { V dir, end; float dist,directPdfW,emissionPdfW,cosAtLight; SP Le; bool finite; SpectralSource source; };
// Light sampling from p (the s=1 strategy): same choice probabilities as emit().
template<class S> bool illuminate(const Lights& L,V p,S& rng,const Wavelengths& w,Illum& il) {
    const float u=rng.next();
    if (!OFF.strict && OFF.clampRadiance==-8.f && !(L.sun && u<L.pSun)) return false;        // diagnostics: sun only
    if (!OFF.strict && OFF.clampRadiance==-9.f && (L.sun && u<L.pSun)) return false;         // diagnostics: no sun
    if (L.sun && u<L.pSun) {
        unsigned sd=rng.seed();
        il.dir=sampleKeyCone(L.key,sd);
        const V Le=keyRadianceSampled(L.key,il.dir,p);
        if (maximum(Le)<=0.f) return false;
        float dx,dy; sunDiscCoords(p,il.dir,L.center,L.radius,dx,dy);
        il.source=KeySource; il.Le=spec(Le,w,il.dir,KeySource); il.directPdfW=L.pSun/L.key.solid; il.emissionPdfW=il.directPdfW*sunDiscDensity(dx,dy,L.radius);
        il.cosAtLight=1.f; il.dist=RAY_INFINITE; il.finite=false;
        return true;
    }
    if (L.env && u<L.pSun+L.pEnv) {
        unsigned sd=rng.seed(); V Le; float pdf;
        if (!sampleEnv(sd,il.dir,Le,pdf) || !(pdf>0.f)) return false;
        il.source=EnvironmentSource; il.Le=spec(Le,w,il.dir,EnvironmentSource); il.directPdfW=L.pEnv*pdf; il.emissionPdfW=il.directPdfW/(PI*L.radius*L.radius);
        il.cosAtLight=1.f; il.dist=RAY_INFINITE; il.finite=false;
        return true;
    }
    if (!L.emit) return false;
    const int index=globalEmitter(lampWord(rng));
    const Emitter& em=params.emitters[index];
    V point,n;
    const auto coord=emitterPoint(em,rng.next(),rng.next(),rng.next(),point,n);
    const V delta=point-p; const float d2=dot3(delta,delta);
    if (d2<1e-10f) return false;
    il.dist=sqrtf(d2); il.dir=delta*(1.f/il.dist);
    il.cosAtLight=-dot3(n,il.dir);
    if (il.cosAtLight<=1e-6f) return false;
    const V Le=emitterRadiance(em,coord);
    if (maximum(Le)<=0.f) return false;
    const float pick=emitterPick(L,index), area=fmaxf(em.corner.w,1e-12f);
    il.source=LampSource; il.Le=sourceSpectrum(Le,w,il.dir,LampSource,{point,n});
    il.directPdfW=pick/area*d2/il.cosAtLight; il.emissionPdfW=pick/area*il.cosAtLight*(1.f/PI);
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
    if (r.lambertOnly && r.granular) return r; // raw map is used per boundary direction
    if (r.leaf) { if (dot3(r.ns,w)<0.f) r.ns=-r.ns; }       // two-sided leaf (Bsdf::leaf): no fallback
    else if (dot3(r.ns,w)<=1e-4f) r.ns=r.ng;
    r.pSpec=specularProbability(r,fabsf(dot3(r.ns,w)),w);
    return r;
}
// value: f(from,to) |ns.to| per wavelength (medium: phase), pdf: density of sampling `to` given `from`.
inline SpecEval evalDirS(const Scatter& v,V from,V to,const Wavelengths& w) {
    if (v.medium) return evalPhase(v,-from,to,w);
    const Bsdf b=orient(v.bsdf,from);
    const BsdfParts p=evalBsdfParts(b,from,to);
    return {bsdfSpectrum(b,p,w),p.pdf};
}
inline float pdfDir(const Scatter& v,V from,V to) {
    if (v.medium) return phasePdf(v,-from,to);
    return evalBsdfParts(orient(v.bsdf,from),from,to).pdf;
}
// Sampling pdf of `to` at v as the subpath type that samples it there: camera-type (radiance guide) or light-type
// (importance guide) mixture with the BSDF (guide.cuh); the BSDF pdf alone without guiding.
inline float mixPdf(const Scatter& v,V from,V to,bool camera) { return guideMix(pdfDir(v,from,to),v,to,camera); }
inline float cosAt(const Scatter& v,V d) { return v.medium?1.f:fabsf(dot3(v.bsdf.ng,d)); }
// Light-subpath (importance) factor toward `to`: f(to,wo)|ns.wo| |ng.to|/|ng.wo| (shading-normal adjoint).
inline SP importanceS(const Scatter& v,V to,const Wavelengths& w) {
    if (v.medium) return evalPhase(v,-v.wo,to,w).value;
    // At a displaced rough exit the incoming boundary factor has already
    // been consumed. The remaining factor belongs to 'to' in either walk.
    // Its angular measure is geometric even on a mapped interface.
    if(v.bsdf.lambertOnly && v.bsdf.granular)
        return bsdfSpectrum(v.bsdf,evalBsdfParts(v.bsdf,v.wo,to),w);
    const Bsdf b=orient(v.bsdf,to);
    const BsdfParts p=evalBsdfParts(b,to,v.wo);
    const float go=fabsf(dot3(v.bsdf.ng,v.wo));
    return go>1e-6f?bsdfSpectrum(b,p,w)*(fabsf(dot3(v.bsdf.ng,to))/go):sp(0.f);
}
template<class S> bool sampleScatter(const Scatter& v,S& rng,V& wi) {
    if (v.medium) { unsigned sd=rng.seed(); wi=samplePhase(v,sd); return true; }
    unsigned sd=rng.seed();
    return sampleBsdf(orient(v.bsdf,v.wo),v.wo,sd,wi);
}
inline float albedoOf(const Scatter& v) {
    if (v.medium) return 1.f;
    const Bsdf& b=v.bsdf;
    return fminf(1.f,maximum(b.diffuse)+maximum(specularAlbedo(immersion::normal(b),sqrtf(b.alpha),fabsf(dot3(scatterNormal(b),v.wo)))));
}

// Spatial cell keys wrap in unsigned arithmetic, including for negative
// coordinates and for worlds many cells from the local origin.
SG unsigned cellKey(int x,int y,int z) {
    return unsigned(x)*73856093u ^ unsigned(y)*19349663u ^ unsigned(z)*83492791u;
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
    float sunScore;                     // extra s=0 weight after an underwater scatter
    int band;                           // 0: the packet's wavelengths together; 1..NW: one wavelength (splitting, offline.cuh)
    int fresh;                          // after a split, at the next scattering vertex: 1 stop there, 2 the one branch going on (x NW)
};
enum Event { ESCAPE, VERTEX, SPECULAR, DEAD };
// side: how a dielectric interface was solved (offline.cuh interfaceSpectralN): its normal (water: the wave normal or
// the face, chosen reciprocally), for the shading-normal adjoint of light paths, and which events may be taken.
struct Hitinfo { V p; Surface sf; Scatter sc; float dist; bool front, medium, film; Boundary b; Interface f; InterfaceSide side; };

#if defined(SG_AUDIT_PATH) && defined(SG_VCM)
// Decompose the Adaptive film estimate in SGI without changing a single
// sample. Source 0 is a light vertex projected through the reconstruction
// filter. The other terms belong to the launched camera pixel.
SG void auditVertex(const State& st,V rgb,int src,int mat=-1,float px=0,float py=0) {
    if(!OFF.tileMode || OFF.measureOnly || fmaxf(maximum(rgb),maximum(-rgb))<float(SG_AUDIT_PATH)) return;
    if(src!=0) {
        const uint3 id=optixGetLaunchIndex();
        const int tile=int(OFF.tileList[id.z]);
        px=(tile%OFF.tilesX)*ADAPT_TILE+int(id.x)+.5f;
        py=(tile/OFF.tilesX)*ADAPT_TILE+int(id.y)+.5f;
    }
    printf("SGB %.6f %.6f %u %d %d %d %d %d %d %.7g %.7g %.7g %.7g %.7g %.7g %.7g %.7g %.7g %.7g %.7g %.7g %.7g\n",
        px,params.height-py,unsigned(OFF.iteration),src,st.len,mat,st.band,int(st.specular),int(st.look),
        rgb.x,rgb.y,rgb.z,st.o.x,st.o.y,st.o.z,st.d.x,st.d.y,st.d.z,spMax(st.beta),st.dVCM,st.dVC,st.sunScore);
}
#endif

// A batch query needs the first distance, so it can return spectral
// camera sources separately from throughput. An integrator applies
// the same measurement before transmitting or reflecting a filter.
inline void eyeSegment(State& st,float t,V& color) {
    atmosphere::measure(st.d,t,st.w,color,st.beta);
}
inline void eyeSegment(State&,float t,float& distance) { distance=t; }

// Follows the state's ray to its next event: media (freeFlight in offline.cuh: the same spatial regions and event
// rules as the path tracer and the shadow rays), thin-film transmission (continues), dielectric or film reflection
// (SPECULAR), opaque surface or medium scattering (VERTEX), or escape.
template<bool Camera=false,class T,class S,class Eye=V>
Event advance(const T& tracer,State& st,S& rng,Hitinfo& hi,Eye* eye=nullptr) {
    for (int films=0;;) {
        const Hit h=tracer.closest(st.o,st.d,offlineFar(),st.look,true);
        const bool hit=h.t>=0.f;
        recoverIncident(st.media,h,st.o,st.d);
        const MediumSpec ms=mediumSpectral(st.media.current,st.w);
        const FreeFlight ff=freeFlight(ms,st.media.current,st.o,st.d,hit,h.t,st.beta,st.w,rng);
        // A transmitting thin filter does not add a vertex. It still
        // ends the primary eye segment, including when the ray escapes
        // immediately afterwards. Match the independent camera walk.
        if constexpr (Camera) if (st.len==1 && !films && (hit || ff.medium))
            eyeSegment(st,ff.medium?ff.t:h.t,*eye);
        if (ff.medium) {
            hi.p=onSegment(st.o,st.d,ff.t); hi.dist=st.carry+ff.t; hi.medium=true; hi.film=false;
            hi.sc.medium=true; hi.sc.wo=-st.d; applyPhase(hi.sc,ms,ff.fog,ff.local,st.media.current); hi.sc.cell=guideFind(hi.p);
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
            if(!sampledBoundary(sf))
                hi.f=interfaceSpectralN(st.d,sf.ng,sf.point,sf.material,hi.b,laneWavelength(st.w,st.band),
                                        params.camera[C_TIME],hi.side,sf.displaced);
            return SPECULAR;
        }
        hi.film=false;
        hi.sc.medium=false; hi.sc.wo=-st.d; hi.sc.bsdf=makeBsdfRaw(sf,-st.d,st.media.current); hi.sc.cell=guideFind(hi.p);
        diffusion::prepare(hi.sc,sf);
        return VERTEX;
    }
    return DEAD;
}

template<class S> void spatialEvent(State& st,Hitinfo& hi,S& rng) {
    if(!hi.medium && hi.sc.diffusionFace) scatterSpatial(hi.sc,hi.p,st.beta,st.w,rng.seed());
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
    struct Branch { V o,d; float beta,dVCM,dVC,dVM,sunScore; Media media; int len; unsigned flags, rng; };
    Branch b[N]; int n=0;
    static constexpr bool enabled=true;
    void push(const State& st,unsigned x,unsigned rng) {
        if (n>=N) return;
        Branch& r=b[n++];
        r.o=st.o; r.d=st.d; r.beta=laneValue(st.beta,st.band); r.dVCM=st.dVCM; r.dVC=st.dVC; r.dVM=st.dVM;
        r.media=st.media; r.len=st.len; r.rng=rng; r.sunScore=st.sunScore;
        r.flags=unsigned(st.band)|(st.finite?8u:0u)|(st.specular?16u:0u)|(st.light?32u:0u)|(unsigned(st.fresh)<<6)|(st.look?256u:0u)|(x<<9);
    }
    // st keeps the path's wavelength packet (splitting leaves it unchanged)
    template<class S> bool pop(State& st,unsigned& x,S& rng) {
        if (!n) return false;
        const Branch& r=b[--n];
        st.o=r.o; st.d=r.d; st.dVCM=r.dVCM; st.dVC=r.dVC; st.dVM=r.dVM; st.media=r.media; st.len=r.len; st.carry=0.f; st.sunScore=r.sunScore;
        st.band=int(r.flags&7u); st.finite=r.flags&8u; st.specular=r.flags&16u; st.light=r.flags&32u; st.fresh=int((r.flags>>6)&3u); st.look=r.flags&256u; x=r.flags>>9;
        st.beta=bandOnly(sp(r.beta),st.band-1);
        if (OFF.waveCrn) rngRestore(rng,r.rng);
        return true;
    }
};
struct NoSplit { static constexpr bool enabled=false; void push(const State&,unsigned,unsigned) {} template<class S> bool pop(State&,unsigned&,S&) { return false; } };

#include "transport/bidir_interface.cuh"

// lightPaths: light subpaths per iteration (connections, merging), or for PSSMLT the film area its camera positions
// are drawn over (pixel units, margin included), which need not be an integer.
struct Config {
    bool useVC=true, useVM=false, ppm=false;
    bool causticOnly=false;             // light pass for pure caustic photons only (ends at the first non-delta vertex)
    float rel=1.f;                      // camera paths: relMSE weight of their importance records (Adaptive tiles)
    float vmFactor=0.f, vcFactor=0.f, vmNorm=0.f, radius2=0.f;
    float lightPaths=1.f;
    bool externalDisk=false, externalWater=false;
    unsigned pairSeed=0;
};

// Increase the relative MIS weight of the camera strategy for one path
// class: key -> one or more delta events -> a water vertex. Its s=1
// technique is absent. At the first light-side scatter dVC and dVM still
// consist exclusively of the s=0 competitor, so we can rescale them once.
// On escape divide all light-strategy ratios by the very same factor.
// Never use the sampled wavelength, side of a surface, path state of the
// opposite subpath, or the unstable pointwise inverse in this score.
// The outgoing direction at the water vertex is shared by all strategies.
inline float waterSunScore(const KeyLight& key,V wi,bool medium) {
    // The Adaptive photon splats have a separate PT counterpart. In
    // connection-only mode there are neither merges nor PT splats.
    // Both walks then use the same camera competitor as ordinary BPT.
    const float share=OFF.integrator!=7?1.f:OFF.bidirMode==3?OFF.adaptiveSunShare:0.f;
    if(OFF.waterGuide<3 || !(share>0.f) || key.dir.y<=.02f) return 0.f;
    const V axis=-solveInterface(-key.dir,vec(0.f,1.f,0.f),1.f,1.335f).refracted;
    const float width=.03f+.029f*(1.f-key.dir.y);
    const float p=solarLobe(axis,wi,width);
    // Compare to a cosine lobe (isotropic for volumes). The reference
    // cone covers wind deflections and chromatic spread in either walk.
    const float gain=OFF.waterGuide>=4?12.f:1.f;
    return fminf(32768.f,share*gain*(medium?4.f:1.f)*PI*p);
}

// Only the camera-only path competes across a delta chain at the first
// light vertex. Its multiplier must enter the MIS recurrence before
// *any* connection, including the t=1 splat. At the opposite end dVCM
// vanishes exactly at a delta, excluding direct sampling from this sum.
inline void promoteCamera(State& st,float score) {
    const float factor=1.f+score;
    st.dVC*=factor;
    st.dVM*=factor;
}
inline float cameraCompetitorScale(const State& st) {
    return st.dVCM==0.f?1.f/(1.f+st.sunScore):1.f;
}

// MIS uses a common reference density for each strategy, as with
// roulette. Changing a camera continuation changes its throughput, not
// the density ratios for paths reached by connections from either side.
// This avoids a second inverse at arbitrary reverse connection vertices.
inline SolarGuide cameraGuide(const Lights& L,const State& st,const Hitinfo& hi) {
    if(!L.sun) return {};
    if(!st.media.current) return windowSun::inAir(hi.p,L.key,hi.sc);
    if(kind(st.media.current)!=3) return windowSun::inSolid(st.media.current,L.key,st.w,st.band,hi.sc);
    if(OFF.waterGuide<2 || L.key.dir.y<=.02f) return {};
    // Query the same side of a voxel boundary as the incoming water ray.
    const V from=hi.medium?hi.p:offsetPoint(hi.p,hi.sc.bsdf.ng,hi.sc.wo);
    return solarAtVertex(from,L.key,st.w,st.band,hi.sc);
}
template<class S> bool pickSolar(const SolarGuide& g,S& rng,V& wi) {
    if(g.fraction<=0.f || rng.next()>=g.fraction) return false;
    unsigned seed=rng.seed();
    wi=sampleSolar(g,seed);
    return true;
}

// Scattering from a non-specular vertex (camera: radiance, light: importance), with the MIS update.
// Only camera paths that can terminate on a small distant light need the solar proposal.
template<class S> bool scatter(State& st,const Hitinfo& hi,S& rng,const Config& cfg,const Lights* distant=nullptr) {
    // wavelength branches: evaluated at this vertex, then only the chosen one goes on, x NW (see specularEvent)
    if (st.fresh) { const bool goOn=st.fresh==2; st.fresh=0; if (!goOn) return false; st.beta=st.beta*float(NW); }
    V wi;
    const bool camera=!st.light;
    const float a=guideMixture(hi.sc,camera);
    const SolarGuide solar=distant?cameraGuide(*distant,st,hi):SolarGuide{};
    if (!pickSolar(solar,rng,wi)) {
        if (a<1.f && rng.next()>=a) guideSample(hi.sc,camera,rng,wi);
        else if (!sampleScatter(hi.sc,rng,wi)) return false;
    }
    SpecEval fwd=evalDirS(hi.sc,hi.sc.wo,wi,st.w);
    fwd.pdf=guideMix(fwd.pdf,hi.sc,wi,camera);
    if (!(fwd.pdf>0.f)) return false;
    const float rev=mixPdf(hi.sc,wi,hi.sc.wo,!camera);
    const float pdf=solarMix(solar,fwd.pdf,wi);
    const SP f=(st.light?importanceS(hi.sc,wi,st.w):fwd.value)*(1.f/pdf);
    if (spMax(f)<=0.f) return false;
    st.beta=st.beta*f;
    // Russian roulette on the throughput (unbiased; not part of the MIS pdfs, consistently for all strategies)
    if (st.len>=OFF.rrDepth) {
        const float beta=spMax(st.beta);
        // A good inverse can raise the direction PDF by 10^5. In that
        // case beta is small *because* the next event is likely to reach
        // the sun. Basing roulette on that small beta recreates the rare
        // million-fold splats that the proposal removed. Use the larger
        // of the actual and ordinary walk's throughput to predict survival.
        const float estimate=beta*fmaxf(1.f,pdf/fwd.pdf);
        // The current density ratio cannot see a concentrated proposal
        // on an earlier segment interrupted by a water collision.
        const bool pool=hi.medium && solar.fraction>0.f && kind(st.media.current)==3;
        const float q=graphics::survival(params.shaders,solarSurvival(estimate,pool),beta,st.len);
        if (rng.next()>=q) return false;
        st.beta=st.beta*(1.f/q);
    }
    // Only the underwater strategy has a matching caustic score at the
    // first light-side scatter. Air guides change throughput only.
    if(distant) st.sunScore=distant->sun && kind(st.media.current)==3?waterSunScore(distant->key,wi,hi.medium):0.f;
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

#include "transport/bidir_connections.cuh"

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
        if (st.len==1 && e.discBin>=0) st.beta=st.beta*cloudT(hi.p,-st.d);
        hitUpdate(st,hi);
        if (ev==SPECULAR) {
            delta=true; lastDelta=true;
            if (!specularEvent(st,hi,rng,pending,3u|(scattered?4u:0u)|(afterCausticMedium?8u:0u))) break;
            continue;
        }
        const bool caustic=delta && !scattered && smallSource;
        if (caustic && e.discBin>=0 && cfg.useVC && kind(st.media.current)==3)
            promoteCamera(st,waterSunScore(L.key,hi.sc.wo,hi.medium));
        const bool causticScatter=afterCausticMedium && !lastDelta && !hi.medium;
        if (OFF.guideTrain) {
            const float wgt=guideWeight(st.beta);
            // the first light vertex only says where the light is (light sampling's job): no direction record
            // (unless the light came through a dielectric or mirror: then nothing else finds it). Pure caustic
            // photons are left out where merging owns that light (OFF.causticOwned): camera paths need not go there.
            if ((st.len>1 || delta) && !((caustic || causticScatter) && OFF.causticOwned)) guideRecord(hi.p,hi.sc.wo,wgt,GUIDE_PHOTON);
            if (hi.sc.cell>=0 && OFF.guideImp) score+=wgt*OFF.guideImp[hi.sc.cell];
        }
        // PPM samples direct lighting at the visible point. A surface
        // reached straight from a light must not also enter the photon map.
        // A specular deflection increments len and remains a caustic photon.
        if ((cfg.useVC || cfg.useVM) && (!cfg.ppm || (st.len>1 && !hi.medium))) {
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
            if (connectCamera(tracer,cam,rng,st,hi,cfg,s,true,&wl)) ptCausticSplat(s,wl);
        }
#endif
        scattered=true;
        afterCausticMedium=caustic && hi.medium;
        // nothing after the first non-delta vertex is a pure caustic photon (one more vertex after a medium one)
        if (cfg.causticOnly && !afterCausticMedium) break;
        lastDelta=false;
        // Store the incident photon. The receiving camera path applies the
        // spatial lobe during merging. Displace only the continuation and
        // camera splat, otherwise the same photon would diffuse twice.
        spatialEvent(st,hi,rng);
        if (sink.wantsSplats() && cfg.useVC) {
            Splat s;
            if (connectCamera(tracer,cam,rng,st,hi,cfg,s)) {
#if defined(SG_AUDIT_PATH) && defined(SG_VCM)
                auditVertex(st,s.rgb,0,hi.medium?-1:int(kind(hi.sf.material)),s.x,s.y);
#endif
                sink.splat(s);
            }
        }
        if (!scatter(st,hi,rng,cfg)) break;
    }
        if (!pending.pop(st,x,rng)) return;
        delta=x&1u; lastDelta=x&2u; scattered=x&4u; afterCausticMedium=x&8u;
    }
}

// Direct light at a visible point, shared by PPM and SPPM. Sampling the
// source and the BSDF avoids estimating a sharp sun or a small emitter from
// the handful of first-hit photons in a shrinking disc. Delta continuations
// at surfaces belong to merging. Medium vertices have no surface merge.
template<bool Volumes=true,class T,class S> V visibleDirect(const T& tracer,const Lights& L,const State& st,const Hitinfo& hi,S& rng) {
    V direct=gray(0.f);
    Illum il;
    if (illuminate(L,hi.p,rng,st.w,il) && (il.finite || !st.media.current)) {
        const SpecEval e=evalDirS(hi.sc,hi.sc.wo,il.dir,st.w);
        if (spMax(e.value)>0.f) {
            unsigned sd=rng.seed();
            const V from=startOf(hi,il.dir);
            const SP Tr=visibility(tracer,from,il,st.media,st.w,sd);
            const float mis=misWeight(il.directPdfW,e.pdf);
            if (!spZero(Tr)) direct=direct+toRgb(st.beta*e.value*il.Le*Tr*(mis/il.directPdfW),st.w);
        }
    }
    V wi;
    // SPPM's medium probe follows specular events. A surface probe
    // stops there; that caustic path is accounted for by merging.
    const SolarGuide solar=Volumes && hi.medium?cameraGuide(L,st,hi):SolarGuide{};
    if (pickSolar(solar,rng,wi) || sampleScatter(hi.sc,rng,wi)) {
        const SpecEval e=evalDirS(hi.sc,hi.sc.wo,wi,st.w);
        if (e.pdf>0.f && spMax(e.value)>0.f) {
            State probe=st; probe.d=wi; probe.o=startOf(hi,wi); probe.beta=st.beta*e.value*(1.f/solarMix(solar,e.pdf,wi));
            Hitinfo h2;
            Event e2=advance(tracer,probe,rng,h2);
            bool delta=false;            // went through dielectric / film reflections (light sampling cannot)
            while (Volumes && e2==SPECULAR && hi.medium) {
                probe.carry=0.f;
                NoSplit ns;
                if (!specularEvent(probe,h2,rng,ns)) { e2=DEAD; break; }
                delta=true;
                e2=advance(tracer,probe,rng,h2);
            }
            if (e2==ESCAPE) {
                // from inside a medium (water beyond the geometry) light sampling cannot reach the sky: weight 1
                const bool inside=probe.media.current!=0u;
                const V dir=probe.d, sky=skyRadiance(dir), sun=inside?gray(0.f):keyRadiance(L.key,dir,probe.o);
                const float ws=delta || inside?1.f:L.env?misWeight(e.pdf,L.pEnv*envPdf(dir)):1.f;
                const float wsun=delta?1.f:L.sun?misWeight(e.pdf,L.pSun/L.key.solid):1.f;
                direct=direct+toRgb(probe.beta*(spec(sky,probe.w,probe.d,EnvironmentSource)*ws+spec(sun,probe.w,probe.d,KeySource)*wsun),probe.w);
            } else if (e2==VERTEX && !h2.medium && kind(h2.sf.material)==5 && h2.front && delta) {
                direct=direct+toRgb(probe.beta*emitterSpectrum(h2.sf,probe.w,probe.d),probe.w);
            } else if (e2==VERTEX && !h2.medium && kind(h2.sf.material)==5 && h2.front) {
                const int index=emitterIndexOf(h2.sf.instance,h2.sf.quad);
                float wE=1.f;
                if (index>=0) {
                    const float d2=h2.dist*h2.dist, cosL=fabsf(dot3(h2.sf.ng,wi));
                    const float pl=emitterPick(L,index)/fmaxf(params.emitters[index].corner.w,1e-12f)*d2/fmaxf(cosL,1e-6f);
                    wE=misWeight(e.pdf,pl);
                }
                direct=direct+toRgb(probe.beta*emitterSpectrum(h2.sf,st.w,probe.d)*wE,st.w);
            }
        }
    }
    return direct;
}

// Camera subpath through pixel position (px, py). own: this sample's light vertices (count(), at(i));
// merger.merge(st,hi,cfg): vertex merging at a surface vertex (VCM / PPM).
template<class T,class S,class Own,class Merger> V cameraSubpath(const T& tracer,const Lights& L,const Camera& cam,S& rng,const Wavelengths& w,
                                                                  float px,float py,const Config& cfg,const Own& own,Merger& merger) {
    State st{};
    const auto ray=primaryRay(samplePupil(rng),px,py);
    st.o=ray.origin; st.d=ray.direction; st.w=w;
    st.media={cameraMediumOf(),0u}; st.len=1; st.finite=true; st.specular=true; st.light=false; st.look=true;
    st.beta=sp(1.f);
    st.dVCM=cfg.lightPaths/fmaxf(cam.pixelPdfW(st.d),1e-30f); st.dVC=0.f; st.dVM=0.f;
    V color=gray(0.f);
    Hitinfo hi;
    bool delta=false;                        // a specular event since the camera (importons, see below)
    SplitStack<NW-1> pending;                // wavelength branches (dispersive refraction), traced in turn
    DiscReturn reflected;
    bool firstWater=false;
    for (unsigned x=0;;) {
    for (;;) {
        const Event ev=advance<true>(tracer,st,rng,hi,&color);
        if (ev==DEAD) break;
        if (ev==ESCAPE) {
            // Only unbroken segments are also tested by keyImages.
            // A thin transmitting film adds to carry, a scatter or
            // another interface adds to len, and a refraction is inside
            // water. Keep those terms along with the entire sky integral.
            const bool measured=st.carry==0.f && ((cfg.externalDisk && st.len==1) ||
                                       (firstWater && st.len==2 && st.specular && !st.media.current));
            const V c=escapeRadiance(L,st,cfg,measured);
#if defined(SG_AUDIT_PATH) && defined(SG_VCM)
            auditVertex(st,c,1);
#endif
            color=color+c;
            break;
        }
        if (st.len==1) {
            firstWater=cfg.externalWater && ev==SPECULAR && st.carry==0.f &&
                       !st.media.current && waterImage(hi.sf,st.d);
        }
        hitUpdate(st,hi);
        if (ev==VERTEX && !hi.medium && kind(hi.sf.material)==5 && hi.front && (cfg.useVC || st.specular || st.len==1)) {
            const float wE=cfg.useVC?emitterWeight(L,st,hi):1.f;
            const V c=toRgb(st.beta*emitterSpectrum(hi.sf,st.w,st.d)*wE,st.w);
#if defined(SG_AUDIT_PATH) && defined(SG_VCM)
            auditVertex(st,c,2,5);
#endif
            color=color+c;
        }
        if (ev==SPECULAR) {
            delta=true;
            const bool primary=st.len==1 && !firstWater && L.sun && OFF.integrator==7 && OFF.bidirMode==3;
            if (!specularEvent(st,hi,rng,pending,0u,primary?&L.key:nullptr,&reflected)) break;
            continue;
        }
        spatialEvent(st,hi,rng);
        // importons (light-path guide); the first camera vertex only points at the camera (light tracing's job): it
        // counts for the cell's importance (sun disc scores) but not for directions
        // (cfg.rel: relMSE weight of the pixel's tile, Adaptive; 1 otherwise)
        if (OFF.guideTrain) guideRecord(hi.p,hi.sc.wo,guideWeight(st.beta)*cfg.rel,st.len>1 || delta?GUIDE_IMPORTON:GUIDE_IMPORTANCE);
        if (cfg.useVC) {
            const V direct=directLight(tracer,L,st,hi,rng,cfg);
#if defined(SG_AUDIT_PATH) && defined(SG_VCM)
            auditVertex(st,direct,3,hi.medium?-1:int(kind(hi.sf.material)));
#endif
            color=color+direct;
            // own.scale(): a fixed-capacity store keeps a uniform subset of the light vertices (reservoir); each kept
            // one stands for seen/K of them, so every connection strategy stays unbiased.
            V connected=gray(0.f);
            int pairs=own.count();
#if defined(SPECTRALGI_OPTIX) && (defined(SG_VCM) || !defined(SG_SPLIT))
            const bool pooled=hi.medium && kind(st.media.current)==3 && OFF.bidirMode==1 &&
                              OFF.volumeConnections && OFF.causticMediumCount;
            volumePairs::Batch batch{};
            if (pooled) batch=volumePairs::sample(st,hi,cfg);
            pairs+=batch.extra;
#endif
            for (int i=0;i<pairs;++i) {
#if defined(SPECTRALGI_OPTIX) && (defined(SG_VCM) || !defined(SG_SPLIT))
                const bool replacement=i>=own.count();
                Vertex lv=replacement?batch.at():own.at(i);
#else
                Vertex lv=own.at(i);
#endif
                if (OFF.maxDepth>0 && st.len+lv.len>OFF.maxDepth+1) continue;
                if (spZero(st.beta*lv.beta)) continue;      // wavelength branches of different lanes never meet
#if defined(SPECTRALGI_OPTIX) && (defined(SG_VCM) || !defined(SG_SPLIT))
                // The list estimator below replaces precisely this subset.
                // Preserve the camera's continuation stream and the scale of
                // every other item in the original path's reservoir.
                if (replacement) {
                    if(!volumePairs::member(lv)) continue;
                } else if (pooled && volumePairs::member(lv)) { (void)rng.seed(); continue; }
#endif
                // Own vertices share storage with the incident photon map.
                // Only a connection requires a new light-side exit point.
                if(!lv.sc.medium && lv.sc.diffusionFace) scatterSpatial(lv.sc,lv.p,lv.beta,st.w,rng.seed());
                unsigned shadow;
                float weight=1.f;
#if defined(SPECTRALGI_OPTIX) && (defined(SG_VCM) || !defined(SG_SPLIT))
                if (replacement) {
                    shadow=randomWord(batch.seed);
                    weight=batch.scale/own.scale();
                } else
#endif
                shadow=rng.seed();
                connected=connected+connect(tracer,st,hi,lv,cfg,shadow)*weight;
            }
            color=color+connected*own.scale();
#if defined(SG_AUDIT_PATH) && defined(SG_VCM)
            auditVertex(st,connected*own.scale(),4,hi.medium?-1:int(kind(hi.sf.material)));
#endif
        }
        // Keep the extra PPM visibility probes out of the BDPT and MLT
        // programs, even when the compiler declines to specialise cfg.
        if constexpr (Merger::enabled) if (cfg.useVM && !hi.medium) {
            color=color+merger.merge(st,hi,cfg);
            if (cfg.ppm) {
                color=color+visibleDirect<false>(tracer,L,st,hi,rng);
                break;
            }
        }
        if (!scatter(st,hi,rng,cfg,&L)) break;
    }
        if (!pending.pop(st,x,rng) && !reflected.pop(st,w,rng)) break;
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
template<int K> struct Reservoir {
    int n=0, seen=0;
    unsigned salt=0;
    int retain() {
        if(++seen<=K) return n++;
        const unsigned j=reservoirSlot(salt,unsigned(seen));
        return j<unsigned(K)?int(j):-1;
    }
    int count() const { return n; }
    float scale() const { return seen>K?float(seen)/float(K):1.f; }
    int subsampled() const { return seen>K?seen-K:0; }
};
template<int K> struct LocalVertices : Reservoir<K> {
    Vertex v[K];
    void vertex(const Vertex& x) {
        const int j=this->retain();
        if (j>=0) v[j]=x;
    }
    const Vertex& at(int i) const { return v[i]; }
};
// VCM already has a read-only vertex array. A reservoir of indices
// gives exactly the same random subset with a smaller continuation.
template<int K> struct VertexIndices : Reservoir<K> {
    const Vertex* storage;
    unsigned ids[K];
    void index(unsigned x) {
        const int j=this->retain();
        if (j>=0) ids[j]=x;
    }
    const Vertex& at(int i) const { return storage[ids[i]]; }
};
template<int N> struct SplatList {
    Splat s[N];
    int n=0, subsampled=0, subsampledVertices=0;

    // Persist just the active splats. A typical state contains one camera
    // sample, so copying the tail can dominate the stores of an accepted step.
    void accept(const SplatList& proposal) {
        n=proposal.n;
        for(int i=0;i<n;++i) s[i]=proposal.s[i];
    }
};
template<int N> struct LightSplats : Reservoir<N-1> {
    // Deposit directly into slots 1..N-1 of the proposal. Slot 0 always
    // belongs to the camera, independent of the light reservoir.
    Splat* target;
    void splat(const Splat& x) {
        const int j=this->retain();
        if(j>=0) target[j+1]=x;
    }
};
template<class Vs,class Ps> struct PairSink {
    Vs* vs; Ps* ps;
    void vertex(const Vertex& x) { if (vs) vs->vertex(x); }
    void splat(const Splat& x) { if (ps) ps->splat(x); }
    bool wantsSplats() const { return ps!=nullptr; }
};
struct NoMerger { static constexpr bool enabled=false; };

// PSSMLT evaluation over BPT: one light subpath (reservoir of LOCAL_VERTICES connectable vertices) and one camera
// subpath from the primary samples; contributions (the camera splat + a reservoir of MLT_SPLATS-1 light-tracing
// splats, weighted) and their luminance. The camera position is uniform over the film grown by the filter margin
// (Camera::filmArea), so pixels at the image border receive every film point their filter reaches; MIS and splats
// are in the measure of one film sample over that area (expected contribution = pixel value / area).
template<class Store=LocalVertices<LOCAL_VERTICES>,class T,class S>
float mltEvaluate(const T& tracer,const Lights& L,const Camera& cam,S& ps,SplatList<MLT_SPLATS>& out) {
    Config cfg; cfg.useVC=true; cfg.useVM=false; cfg.lightPaths=cam.filmArea();
    const Wavelengths w=pathWavelengths(ps.next());
    const float u=ps.next(), v=ps.next();
    const PixelPos film=cam.uniform(u,v);
    const float px=film.x, py=film.y;
    Store own;
    LightSplats<MLT_SPLATS> splats;
    splats.target=out.s;
    own.salt=saltOf(ps.next()); splats.salt=saltOf(ps.next());     // reservoir choices: primary samples too
    PairSink<Store,LightSplats<MLT_SPLATS>> sink{&own,&splats};
    lightSubpath(tracer,L,cam,ps,w,cfg,sink);
    NoMerger nm;
    const V c=cameraSubpath(tracer,L,cam,ps,w,px,py,cfg,own,nm);
    out.s[0]={px,py,finite3(c)};
    out.n=1+splats.count();
    const float k=splats.scale();
    for(int i=1;i<out.n;++i) out.s[i].rgb=finite3(out.s[i].rgb)*k;
    out.subsampled=splats.subsampled();
    out.subsampledVertices=own.subsampled();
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
template<class T,class S> V sppmCamera(const T& tracer,const Lights& L,const Camera& /*cam*/,S& rng,const Wavelengths& w,float px,float py,VisiblePoint& vp) {
    Config cfg; cfg.useVC=true; cfg.useVM=false; cfg.lightPaths=1;
    State st{};
    const auto ray=primaryRay(samplePupil(rng),px,py);
    st.o=ray.origin; st.d=ray.direction; st.w=w;
    st.media={cameraMediumOf(),0u}; st.len=1; st.finite=true; st.specular=true; st.light=false; st.look=true;
    st.beta=sp(1.f); st.dVCM=0.f; st.dVC=0.f; st.dVM=0.f;
    V direct=gray(0.f); vp.valid=0;
    Hitinfo hi;
    for (;;) {
        const Event ev=advance<true>(tracer,st,rng,hi,&direct);
        if (ev==DEAD) break;
        if (ev==ESCAPE) { if (st.specular) direct=direct+toRgb(st.beta*(spec(skyRadiance(st.d),st.w,st.d,EnvironmentSource)+spec(st.media.current?gray(0.f):keyRadiance(L.key,st.d,st.o),st.w,st.d,KeySource)),st.w); break; }
        st.carry=0.f;
        if (ev==VERTEX && !hi.medium && kind(hi.sf.material)==5 && hi.front && st.specular)
            direct=direct+toRgb(st.beta*emitterSpectrum(hi.sf,st.w,st.d),st.w);
        if (ev==SPECULAR) { NoSplit ns; if (!specularEvent(st,hi,rng,ns)) break; continue; }   // one visible point per pixel
        spatialEvent(st,hi,rng);
        direct=direct+visibleDirect(tracer,L,st,hi,rng);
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
        if (st.len==1 && e.discBin>=0) st.beta=st.beta*cloudT(hi.p,-st.d);
        st.carry=0.f;
        if (ev==SPECULAR) { if (!specularEvent(st,hi,rng,pending)) { if (pending.pop(st,x,rng)) continue; break; } continue; }
        if (!hi.medium && st.len>1) deposit(hi,st);
        spatialEvent(st,hi,rng);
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
