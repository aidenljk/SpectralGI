#pragma once
#include "photon_query.cuh"
// GPU photon storage, VCM and the shared caustic estimators used by Adaptive tiles.
// ---- VCM / PPM: light pass (all light vertices of the iteration stored, chained per path and per grid cell)
SG unsigned cellHash(int x,int y,int z,int lane=0) {
    return (bidir::cellKey(x,y,z)^unsigned(lane)*0x9e3779b1u)&BI.gridMask;
}
// Photons of wavelength branches are chained per lane (band 1..NW) apart from the four-wavelength ones (0): a query by a
// single-wavelength camera branch visits only its own lane and the shared one (the other lanes' products are zero),
// so splitting does not make every merge scan four times as many photons.
SG int laneOf(const SP& s) {
    int lane=0, nonzero=0;
#pragma unroll
    for (int k=0;k<NW;++k) if (s.v[k]!=0.f) { lane=k+1; ++nonzero; }
    return nonzero==1?lane:0;
}
SG bool laneMeets(int camera,int photon) { return camera==0 || photon==0 || camera==photon; }
SG void cellOf(V p,int& x,int& y,int& z) {
    const float s=1.f/BI.gridCell;
    x=int(floorf((p.x-BI.gridLo[0])*s)); y=int(floorf((p.y-BI.gridLo[1])*s)); z=int(floorf((p.z-BI.gridLo[2])*s));
}
struct GlobalVertices {
    unsigned head=0xffffffffu;
    void vertex(const bidir::Vertex& v) {
        const bool caustic=(v.caustic || v.causticScatter) && v.mergeable && BI.causticHead;
        const bool causticMedium=v.caustic && !v.mergeable && BI.causticMedium;
        if (BI.bidirMode==4 && !caustic && !causticMedium) return;     // caustic-only light pass: nothing else is used
        const unsigned i=atomicAdd(BI.vertexCount,1u);
        if(i>=BI.vertexCapacity) {
            // One counter increment per replay. The full vertex count above
            // lets the host provision a complete second pass.
            if(i==BI.vertexCapacity && BI.overflow) atomicAdd(BI.overflow+1,1u);
            return;
        }
        static_cast<bidir::Vertex*>(BI.vertices)[i]=v;
        if (BI.pathNext) { BI.pathNext[i]=head; head=i; }
        if (v.mergeable && BI.gridHead) {
            int cx,cy,cz; cellOf(v.p,cx,cy,cz);
            BI.gridNext[i]=atomicExch(BI.gridHead+cellHash(cx,cy,cz,v.band),i);
        }
        if (caustic) {                                  // second chain for the path-traced tiles' caustic merging
            int cx,cy,cz; cellOf(v.p,cx,cy,cz);
            BI.causticNext[i]=atomicExch(BI.causticHead+cellHash(cx,cy,cz,v.band),i);
            if (BI.causticCount && v.caustic) atomicAdd(BI.causticCount,1u);
            if (BI.causticHead2) {                      // and the coarse one (footprint-widened merges)
                const float s=1.f/BI.causticCell2;
                const int qx=int(floorf((v.p.x-BI.gridLo[0])*s)), qy=int(floorf((v.p.y-BI.gridLo[1])*s)), qz=int(floorf((v.p.z-BI.gridLo[2])*s));
                BI.causticNext2[i]=atomicExch(BI.causticHead2+cellHash(qx,qy,qz,v.band),i);
            }
        }
        if (causticMedium) {                            // list of medium ones (connections from PT tiles) ...
            const unsigned j=atomicAdd(BI.causticMediumCount,1u);
            if (j<BI.causticMediumCapacity) BI.causticMedium[j]=i;
            if (BI.mediumHead && v.water) {             // water queries must not gather air/fog across the interface
                const float s=1.f/BI.mediumCell;
                const int cx=int(floorf((v.p.x-BI.gridLo[0])*s)), cy=int(floorf((v.p.y-BI.gridLo[1])*s)), cz=int(floorf((v.p.z-BI.gridLo[2])*s));
                BI.causticNext[i]=atomicExch(BI.mediumHead+cellHash(cx,cy,cz),i);
                if (BI.causticCount) atomicAdd(BI.causticCount,1u);
            }
        }
    }
};
SG bidir::Config vcmConfig() {
    bidir::Config cfg;
    // bidirMode 1 VCM, 2 PPM, 3 connections and light tracing only (BPT over the shared light paths: unbiased),
    // 4 pure caustic photons only (path-traced tiles of the Adaptive integrator, no bidirectional tile this iteration)
    cfg.causticOnly=BI.bidirMode==4;
    cfg.useVC=BI.bidirMode!=2 && BI.bidirMode!=4; cfg.useVM=BI.bidirMode!=3; cfg.ppm=BI.bidirMode==2;
    cfg.lightPaths=BI.lightPaths;
    cfg.radius2=BI.radius*BI.radius;
    const float eta=PI*cfg.radius2*BI.lightPaths;
    cfg.vmFactor=cfg.useVM?eta:0.f; cfg.vcFactor=cfg.useVC && cfg.useVM?1.f/eta:0.f; cfg.vmNorm=1.f/(PI*cfg.radius2*BI.lightPaths);
    return cfg;
}
#if !defined(SG_SPLIT) || defined(SG_VCM)
extern "C" __global__ void __raygen__vcmLight() {
    const int path=BI.tileX+int(optixGetLaunchIndex().x);
    if (path>=BI.lightPaths) return;
    bidir::Camera cam; cam.init();
    const bidir::Lights L=gpuLights();
    bidir::Rng rng{hash32(BI.seed*0x9e3779b9u^unsigned(BI.iteration)*0x2545f491u^unsigned(path)*0x85ebca6bu)};
    const Wavelengths w=iterationWavelengths(unsigned(path));
    const bidir::Config cfg=vcmConfig();
    GlobalVertices store; ImageSplats splats;
    bidir::PairSink<GlobalVertices,ImageSplats> sink{&store,cfg.useVC?&splats:nullptr};
    bidir::lightSubpath(OptixTracer{},L,cam,rng,w,cfg,sink);
    if (BI.pathHead) BI.pathHead[path]=store.head;
}
#endif
// Merging through the grid; the 8 cells around p are visited once each (vertices are matched to their own cell).
struct GridMerger {
    static constexpr bool enabled=true;
    V caustic=gray(0.f);                // merged light whose photons came through a specular event (Adaptive statistics)
    V merge(const bidir::State& st,const bidir::Hitinfo& hi,const bidir::Config& cfg) {
        const bidir::Vertex* vs=static_cast<const bidir::Vertex*>(BI.vertices);
        const unsigned count=min(*BI.vertexCount,BI.vertexCapacity);
        SP sum=sp(0.f), sumHero=sp(0.f), sumDelta=sp(0.f);
        const float s=1.f/BI.gridCell;
        const int camLane=singleWavelength(st.w)?1:laneOf(st.beta);   // a collapsed camera path: the hero lane
        const int bx=int(floorf((hi.p.x-BI.gridLo[0])*s-.5f)), by=int(floorf((hi.p.y-BI.gridLo[1])*s-.5f)), bz=int(floorf((hi.p.z-BI.gridLo[2])*s-.5f));
        for (int dz=0;dz<2;++dz) for (int dy=0;dy<2;++dy) for (int dx=0;dx<2;++dx) {
            const int cx=bx+dx, cy=by+dy, cz=bz+dz;
            for (int lane=0;lane<=NW;++lane) if (laneMeets(camLane,lane))
            for (unsigned i=BI.gridHead[cellHash(cx,cy,cz,lane)]; i!=0xffffffffu && i<count; i=BI.gridNext[i]) {
                const bidir::Vertex& lv=vs[i];
                int vx,vy,vz; cellOf(lv.p,vx,vy,vz);
                if (vx!=cx || vy!=cy || vz!=cz) continue;
                const V d=lv.p-hi.p;
                if (!bidir::onMergeDisk(d,cfg.radius2,hi.sc.bsdf.ng,lv.sc.bsdf.ng)) continue;
                if (OFF.maxDepth>0 && st.len+lv.len>OFF.maxDepth+1) continue;      // same length rule as the CPU merge
                const V wl=lv.sc.wo;
                const SpecEval e=bidir::evalDirS(hi.sc,hi.sc.wo,wl,st.w);
                if (spMax(e.value)<=0.f) continue;
                const float c=fabsf(dot3(hi.sc.bsdf.ng,wl));     // geometric area density (see bidir::sppmFlux)
                if (c<1e-5f) continue;
                float mis=1.f;
                if (!cfg.ppm) {
                    // camera-type pdf of continuing to the light vertex's predecessor, light-type pdf of the reverse
                    const float rev=bidir::mixPdf(hi.sc,wl,hi.sc.wo,false);
                    const float wLight=lv.dVCM*cfg.vcFactor+lv.dVM*guideMix(e.pdf,hi.sc,wl,true);
                    const float wCamera=st.dVCM*cfg.vcFactor+st.dVM*rev;
                    mis=1.f/(wLight+1.f+wCamera);
                }
                const SP f=e.value*(1.f/c)*lv.beta*mis;
                if (lv.single) sumHero=sumHero+bidir::heroOnly(f); else sum=sum+f;
                if (lv.delta && BI.candStats) sumDelta=sumDelta+(lv.single?bidir::heroOnly(f):f);
            }
        }
        if (BI.candStats && spMax(sumDelta)>0.f) caustic=caustic+bidir::toRgb(st.beta*sumDelta*cfg.vmNorm,st.w);
        V rgb=bidir::toRgb(st.beta*sum*cfg.vmNorm,st.w);
        if (spMax(sumHero)>0.f) rgb=rgb+bidir::toRgb(st.beta*sumHero*cfg.vmNorm,bidir::combined(st.w,true));
        return rgb;
    }
};
// Path-traced tiles of the consistent Adaptive: estimators over pure caustic photons for the paths whose last non-delta
// vertex y is followed by specular events and the sun / moon / a lamp (offline.cuh NoPtMerge: which paths, and the
// path tracer's own weights for them):
//  - merge(): y a surface -> merging of pure caustic surface photons at y, weight 1; plus photons that scattered once
//    in a medium after the caustic chain (Vertex.causticScatter) with the MIS weight against connect();
//  - connect(): from a SURFACE vertex x to pure caustic medium photons y (x -> y straight), MIS (balance) against that
//    merging: R = pA(y->x) pi r^2 Nc / M, connection 1/(1+R), merging R/(1+R) (pA from the light-type sampling pdf at
//    y; without that partner a weight-1 connection has infinite variance as y approaches x, 1/d^2);
//  - sunWeight() / emitterWeight(): camera -> medium vertex y straight -> specular chain -> light, the path tracer's
//    balance weight against light tracing of the medium photons (ptCausticSplat), with its k samples per pixel.
// Density estimates as in VCM: shading kernel over geometric area (value / |Ng.wl|), this iteration's radius and light
// paths, the iteration's wavelength packet (the path tracer runs with it), hero-only photons combined as in GridMerger.
SG float tileSamples(int i,int j) { return BI.tileK?float(min(ADAPT_MAX_K,max(1,int(BI.tileK[tileOfPixel(i,j)])))):1.f; }
// The reconnection's domain: path-traced pixels of tiles that run it (host: tiles where water seen from the camera
// reconnected; the others run plain __raygen__tilePT, whose camera paths keep the collapse). A hero choice exists only
// for these pixels (filmDensity) and lanes are splatted only into them - the same rule as at the image border, so the
// weights over the hero choices that exist still sum to one, and the other pixels' own estimates stay complete.
SG bool reconPixel(int i,int j) {
    const int t=tileOfPixel(i,j);
    return BI.tileMode && BI.tileMode[t]==0 && (!BI.tileRecon || BI.tileRecon[t]!=0);
}
// RC: compiled with the camera-chain wavelength reconnection (recon.cuh; __raygen__tilePTRecon). Without it every
// reconnection branch of offlineSample folds away (it cost the plain path-traced tiles ~20% in registers).
template<bool RC> struct PtCausticsT {
    static constexpr int M=2;            // medium photons connected per surface vertex
    bool active=false; float rel=1.f, k=1.f; Wavelengths w;
    bool heroStratified=false;
    mutable int primary=1;              // 0 pending, 1 inactive, 2 primary water
    void firstSurface(Hit h,unsigned medium) const {
        if(!RC && !primary) primary=!medium && h.t>=0.f && kind(materialOf(h))==3?2:1;
    }
    bool recon=false;                    // camera-chain wavelength reconnection (recon.cuh)
    ReconMem* mem=nullptr;               // its per-sample state (memory, not registers: see ReconMem)
    mutable int recOn=0;                 // the sample produced reconnected lanes to splat
    bool reconnect() const { return RC && recon; }
    // film sampling density of this iteration's path-traced pixels at a film point: their samples per pixel x the
    // normalised pixel filter (the camera-ray density every hero choice of the reconnection is weighted with)
    float filmDensity(float px,float py) const {
        float q=0.f;
        bidir::filteredSplat(px,py,params.width,params.height,[&](int i,int j,float wgt) { if (reconPixel(i,j)) q+=wgt*tileSamples(i,j); });
        return q;
    }
    // everything the photon estimators added to this sample (Adaptive: the part of the iteration variance that more light
    // paths per pass reduce, adaptiveDecide's light-path count). RGB: the statistics weigh each channel's variance by its
    // luminance weight (a luminance-only photon variance under-counted coloured caustics against the colour-aware rest:
    // the aquarium got half the light paths)
    mutable float photonR=0.f, photonG=0.f, photonB=0.f;
    void note(V c) const { photonR+=c.x; photonG+=c.y; photonB+=c.z; }
    bool fixedWavelengths() const { return active || heroStratified; }
    Wavelengths wavelengths() const { return w; }
    SG unsigned mediumCount() { return min(BI.causticMediumCount?*BI.causticMediumCount:0u,BI.causticMediumCapacity); }
    // Merging radius at a camera vertex: this iteration's radius, widened to the pixel footprint `foot` there (first
    // vertex behind the camera's specular chain; 0 elsewhere) up to 4x - a far point otherwise merged through a disc
    // much smaller than its pixel and saw single photons as spikes. Per vertex the estimate is an ordinary kernel
    // estimate of its own radius, which shrinks with the iterations like the set radius (consistent). Used by merge()
    // and, for its MIS partner, connect() at the same vertex.
    SG float radiusAt(float foot) { return BI.causticHead2?fminf(fmaxf(foot,BI.radius),4.f*BI.radius):BI.radius; }
    // alone: no connect() at this vertex (a wavelength branch ending here): photons that scattered once after their
    // caustic chain are merged with weight 1 (merging alone is a consistent estimator of those paths)
    // (lw: per-lane BSDF at the reconnection vertex; lanes: the reconnected sample's lane accumulators, recon.cuh)
    V merge(V p,const Scatter& v,const SP& beta,const Wavelengths& sw,int depth,float foot,bool alone,const LaneWo* lw=nullptr,SP* lanes=nullptr) const {
        const bidir::Vertex* vs=static_cast<const bidir::Vertex*>(BI.vertices);
        const unsigned count=min(*BI.vertexCount,BI.vertexCapacity);
        const float rad=radiusAt(foot), r2=rad*rad, mis2=PI*r2*float(mediumCount())/float(M);
        const bool coarse=rad>BI.radius;
        const unsigned* head=coarse?BI.causticHead2:BI.causticHead;
        const unsigned* next=coarse?BI.causticNext2:BI.causticNext;
        SP sum=sp(0.f), sumHero=sp(0.f);
        const float s=1.f/(coarse?BI.causticCell2:BI.gridCell);
        const int camLane=singleWavelength(sw)?1:laneOf(beta);
        const V cellPoint=(p-read3(BI.gridLo))*s;
        const float support=photonQuery::paddedRadius2(rad,s,p,read3(BI.gridLo));
        const float thickness=.001f*s+2.f*(sqrtf(support)-rad*s);
        const int bx=int(floorf((p.x-BI.gridLo[0])*s-.5f)), by=int(floorf((p.y-BI.gridLo[1])*s-.5f)), bz=int(floorf((p.z-BI.gridLo[2])*s-.5f));
        for (int dz=0;dz<2;++dz) for (int dy=0;dy<2;++dy) for (int dx=0;dx<2;++dx) {
            const int cx=bx+dx, cy=by+dy, cz=bz+dz;
            if (!(OFF.ptcOff&256) && (!photonQuery::touches(cellPoint,cx,cy,cz,support) ||
                !photonQuery::meetsPlane(cellPoint,cx,cy,cz,v.bsdf.ng,thickness))) continue;
            for (int lane=0;lane<=NW;++lane) if (laneMeets(camLane,lane))
            for (unsigned i=head[cellHash(cx,cy,cz,lane)]; i!=0xffffffffu && i<count; i=next[i]) {
                const bidir::Vertex& lv=vs[i];
                const int vx=int(floorf((lv.p.x-BI.gridLo[0])*s)), vy=int(floorf((lv.p.y-BI.gridLo[1])*s)), vz=int(floorf((lv.p.z-BI.gridLo[2])*s));
                if (vx!=cx || vy!=cy || vz!=cz) continue;
                const V d=lv.p-p;
                if (!bidir::onMergeDisk(d,r2,v.bsdf.ng,lv.sc.bsdf.ng)) continue;
                if (OFF.maxDepth>0 && depth+1+lv.len>OFF.maxDepth+1) continue;
                float wgt=1.f;
                if (!lv.caustic && (OFF.ptcOff&2)) continue;          // diagnostics: those paths back to the path tracer
                if (!lv.caustic && !alone) {                        // once scattered in a medium: MIS with connect()
                    const float R=mis2/fmaxf(lv.dVCM,1e-30f);         // 1/dVCM = area pdf from the medium vertex
                    wgt=R/(1.f+R);
                }
                const V wl=lv.sc.wo;
                const SP value=lw?photonLaneValues(v,*lw,wl,sw,lane?1u<<(lane-1):0xfu):evalScatterSpectral(v,wl,sw).value;
                if (spMax(value)<=0.f) continue;
                const float c=fabsf(dot3(v.bsdf.ng,wl));
                if (c<1e-5f) continue;
                const SP f=value*(wgt/c)*lv.beta;
                if (lv.single) sumHero=sumHero+bidir::heroOnly(f); else sum=sum+f;
            }
        }
        const float norm=1.f/(PI*r2*float(BI.lightPaths));
        V rgb=bidir::toRgb(beta*sum*norm,sw);
        if (spMax(sumHero)>0.f) rgb=rgb+bidir::toRgb(beta*sumHero*norm,bidir::combined(sw,true));
        if (lanes) {
            laneAdd(*lanes,spFinite(beta*sum*norm),sw);
            if (spMax(sumHero)>0.f) laneAdd(*lanes,spFinite(beta*sumHero*norm),bidir::combined(sw,true));
        }
        return rgb;
    }
    // Unbiased given the light pass: M of the Nc stored medium photons chosen uniformly, each standing for Nc / M of
    // them; the light-path estimator carries 1 / N.
    template<class T> V connect(const T& tracer,V p,const Scatter& v,const SP& beta,const Wavelengths& sw,const Media& media,unsigned& seed,float foot,
                                const LaneWo* lw=nullptr,SP* lanes=nullptr) const {
        const unsigned nc=mediumCount();
        if (!nc || v.medium) return gray(0.f);          // surface vertices only (see NoPtMerge)
        const bidir::Vertex* vs=static_cast<const bidir::Vertex*>(BI.vertices);
        const float rad=radiusAt(foot), mis2=(OFF.ptcOff&4)?0.f:PI*rad*rad*float(nc)/float(M);
        V rgb=gray(0.f);
        for (int m=0;m<M;++m) {
            const unsigned j=min(nc-1u,unsigned(random01(seed)*float(nc)));
            const bidir::Vertex& lv=vs[BI.causticMedium[j]];
            V dir=lv.p-p; const float d2=dot3(dir,dir);
            if (d2<1e-10f) continue;
            const float dist=sqrtf(d2); dir=dir*(1.f/dist);
            const Wavelengths w=bidir::combined(sw,lv.single);
            const SpecEval e=lw?evalLanes(v,*lw,dir,w):evalScatterSpectral(v,dir,w);
            if (spMax(e.value)<=0.f) continue;
            const SP lval=bidir::importanceS(lv.sc,-dir,w);
            if (spMax(lval)<=0.f) continue;
            // the merging partner: the light path continuing from y toward x (light-type mixture pdf, area measure)
            const float pA=bidir::mixPdf(lv.sc,lv.sc.wo,-dir,false)*fabsf(dot3(v.bsdf.ng,dir))/d2;
            const float wgt=1.f/(1.f+pA*mis2);
            const V from=offsetPoint(p,v.bsdf.ng,dir);
            const SP Tr=bidir::visibility(tracer,from,lv.p,media,w,hash32(seed^0x6a09e667u));
            if (spZero(Tr)) continue;
            SP c=beta*e.value*lval*lv.beta*Tr*(wgt*float(nc)/(float(M)*float(BI.lightPaths)*d2));
            if (singleWavelength(w)) c=bidir::heroOnly(c);
            rgb=rgb+bidir::toRgb(c,w);
            if (lanes) laneAdd(*lanes,spFinite(c),w);
        }
        return rgb;
    }
    // Water segment x photon point. Each collision already includes sigma_s. Integrate
    // the whole visible segment using transmittance, without dividing by sigma_s
    // or sampling a second collision. The disk is perpendicular to the camera ray.
    V beam(V o,V d,float end,const SP& beta,const MediumSpec& ms,const Wavelengths& sw,unsigned seed) const {
        if (!(end>0.f) || !mediumCount()) return gray(0.f);
        const auto* vs=static_cast<const bidir::Vertex*>(BI.vertices);
        const unsigned count=min(*BI.vertexCount,BI.vertexCapacity);
        const float R=BI.mediumRadius, r2=.75f*R*R, scale=1.f/BI.mediumCell;
        const auto plan=waterBeam::schedule(end,R);
        const V grid=read3(BI.gridLo);
        const float support=photonQuery::paddedRadius2(R,scale,o,grid,end);
        const int camLane=singleWavelength(sw)?1:laneOf(beta);
        const float u=random01(seed);
        SP sum=sp(0.f), hero=sp(0.f);
        for (int j=0;j<plan.queries;++j) {
            const int m=waterBeam::choose(plan,j,u);
            const V p=o+d*((float(m)+.5f)*plan.step);
            const V cellPoint=(p-grid)*scale;
            const int bx=int(floorf((p.x-BI.gridLo[0])*scale-.5f)), by=int(floorf((p.y-BI.gridLo[1])*scale-.5f)), bz=int(floorf((p.z-BI.gridLo[2])*scale-.5f));
            for (int cell=0;cell<8;++cell) {
                const int x=bx+(cell&1), y=by+((cell>>1)&1), z=bz+(cell>>2);
                if (!(OFF.ptcOff&128) && !photonQuery::touches(cellPoint,x,y,z,support)) continue;
                for (unsigned i=BI.mediumHead[cellHash(x,y,z)]; i<count; i=BI.causticNext[i]) {
                    const bidir::Vertex& v=vs[i];
                    const V q=v.p-o;
                    const float t=dot3(q,d);
                    if (t<0.f || t>=end || waterBeam::locate(plan,t)!=m) continue;
                    const V off=q-d*t;
                    if (dot3(off,off)>r2) continue;
                    // A hash match alone is insufficient, especially on small maps.
                    if (int(floorf((v.p.x-BI.gridLo[0])*scale))!=x || int(floorf((v.p.y-BI.gridLo[1])*scale))!=y ||
                        int(floorf((v.p.z-BI.gridLo[2])*scale))!=z) continue;
                    if(!laneMeets(camLane,v.band)) continue;
                    const SP phase=evalPhase(v.sc,d,v.sc.wo,sw).value;
                    SP f;
                    const float tau=bubblesActive()?mist::depth(params.waves.bubbles,o,d,t):0.f;
                    for (int l=0;l<NW;++l)
                        f.v[l]=v.beta.v[l]*phase.v[l]*expf(-t*(ms.sigmaA.v[l]+ms.sigmaS.v[l])-tau);
                    if (v.single) hero=hero+bidir::heroOnly(f); else sum=sum+f;
                }
            }
        }
        const float norm=plan.stride/(PI*r2*float(BI.lightPaths));
        V rgb=bidir::toRgb(beta*sum*norm,sw);
        if (spMax(hero)>0.f) rgb=rgb+bidir::toRgb(beta*hero*norm,bidir::combined(sw,true));
        return rgb;
    }
    // Volume merging at a water vertex y (photon-map in-scattering, Jensen 1998): the photons are scattering events
    // (sampled ~ sigma_s T, weight flux x sigma_s T / pdf), so their density estimates sigma_s x fluence; the in-scattered
    // integral the path tracer needs at y (its throughput already holds the free-flight weight) is
    //   sum phase(y.wo, photon.wo) beta / (sigma_s (4/3) pi R^3 N),
    // per wavelength. Pure caustic medium photons only: exactly the light "y -> specular chain -> small light".
    V mergeVolume(V p,const Scatter& v,const SP& beta,const Wavelengths& sw,const Media& media,const LaneWo* lw=nullptr,SP* lanes=nullptr) const {
        if (!BI.mediumHead) return gray(0.f);
        const bidir::Vertex* vs=static_cast<const bidir::Vertex*>(BI.vertices);
        const unsigned count=min(*BI.vertexCount,BI.vertexCapacity);
        const float R=BI.mediumRadius, R2=R*R, s=1.f/BI.mediumCell;
        const V cellPoint=(p-read3(BI.gridLo))*s;
        const float support=photonQuery::paddedRadius2(R,s,p,read3(BI.gridLo));
        const int camLane=singleWavelength(sw)?1:laneOf(beta);
        SP sum=sp(0.f), sumHero=sp(0.f);
        const int bx=int(floorf((p.x-BI.gridLo[0])*s-.5f)), by=int(floorf((p.y-BI.gridLo[1])*s-.5f)), bz=int(floorf((p.z-BI.gridLo[2])*s-.5f));
        for (int dz=0;dz<2;++dz) for (int dy=0;dy<2;++dy) for (int dx=0;dx<2;++dx) {
            const int cx=bx+dx, cy=by+dy, cz=bz+dz;
            if (!(OFF.ptcOff&128) && !photonQuery::touches(cellPoint,cx,cy,cz,support)) continue;
            for (unsigned i=BI.mediumHead[cellHash(cx,cy,cz)]; i!=0xffffffffu && i<count; i=BI.causticNext[i]) {
                const bidir::Vertex& lv=vs[i];
                const int lane=lv.band;
                if (!laneMeets(camLane,lane)) continue;
                if (int(floorf((lv.p.x-BI.gridLo[0])*s))!=cx || int(floorf((lv.p.y-BI.gridLo[1])*s))!=cy || int(floorf((lv.p.z-BI.gridLo[2])*s))!=cz) continue;
                const V d=lv.p-p;
                if (dot3(d,d)>R2) continue;
                const SP value=lw?photonLaneValues(v,*lw,lv.sc.wo,sw,lane?1u<<(lane-1):0xfu):evalScatterSpectral(v,lv.sc.wo,sw).value;
                if (spMax(value)<=0.f) continue;
                const SP f=value*lv.beta;
                if (lv.single) sumHero=sumHero+bidir::heroOnly(f); else sum=sum+f;
            }
        }
        const MediumSpec ms=mediumSpectral(media.current,sw);
        // The photon can come from either component. The camera event
        // has already selected its phase, so divide by the total density.
        const float local=bubblesActive()?mist::density(params.waves.bubbles,p):0.f;
        SP inv;
        for (int k=0;k<NW;++k) {
            const float sigma=ms.sigmaS.v[k]+local;
            inv.v[k]=sigma>1.e-12f?1.f/sigma:0.f;
        }
        const float norm=1.f/((4.f/3.f)*PI*R2*R*float(BI.lightPaths));
        V rgb=bidir::toRgb(beta*sum*inv*norm,sw);
        if (spMax(sumHero)>0.f) rgb=rgb+bidir::toRgb(beta*sumHero*inv*norm,bidir::combined(sw,true));
        if (lanes) {
            laneAdd(*lanes,spFinite(beta*sum*inv*norm),sw);
            if (spMax(sumHero)>0.f) laneAdd(*lanes,spFinite(beta*sumHero*inv*norm),bidir::combined(sw,true));
        }
        return rgb;
    }
    // camera -> medium vertex (straight) -> specular chain -> light: the path tracer's balance weight against light
    // tracing; dVC is the camera path's VCM quantity carried from that medium vertex (offlineSample).
    float sunWeight(V o,V d,float dVC) const {
        const bidir::Lights L=gpuLights();
        float dx,dy; sunDiscCoords(o,d,L.center,L.radius,dx,dy);
        const float p=L.pSun/L.key.solid*sunDiscDensity(dx,dy,L.radius);
        return 1.f/(1.f+p*dVC/k);
    }
    float emitterWeight(int index,float cosL,float dVC) const {
        if (index<0) return 1.f;
        const bidir::Lights L=gpuLights();
        const Emitter& em=params.emitters[index];
        const float emissionPdfW=bidir::emitterPick(L,index)/fmaxf(em.corner.w,1e-12f)*cosL*(1.f/PI);
        return 1.f/(1.f+emissionPdfW*dVC/k);
    }
};
// Light-tracing splats of pure caustic medium photons into path-traced pixels (bdpt.cuh lightSubpath), weighted per
// pixel against that pixel's k path-traced samples (balance: 1 / (1 + k wLight)); the PT tile adds them to each of its
// samples of the iteration (__raygen__tilePT).
namespace bidir {
SG void ptCausticSplat(const Splat& s,float wLight) {
    const V c=finite3(s.rgb);
    filteredSplat(s.x,s.y,params.width,params.height,[&](int i,int j,float w) {
        if (pixelMode(i,j)!=0) return;
        const float k=BI.tileK?fmaxf(1.f,float(BI.tileK[tileOfPixel(i,j)])):1.f;
        addImage(BI.image,float(i),float(j),c*(w/(1.f+k*wLight)));
    });
}
}

#if !defined(SG_SPLIT) || defined(SG_VCM)
SG void vcmCameraPixel(int x,int y) {
    const int at=y*params.width+x;
    bidir::Camera cam; cam.init();
    const bidir::Lights L=gpuLights();
    bidir::Rng rng{hash32(BI.seed*0x632be5abu^unsigned(BI.iteration)*0x68e31da4u^unsigned(at)*0x27d4eb2fu)};
    const unsigned lightPath=unsigned(at)%unsigned(BI.lightPaths);
    const Wavelengths w=iterationWavelengths(lightPath);
    bidir::Config cfg=vcmConfig();
    cfg.pairSeed=hash32(BI.seed*0x9e1271cbu ^ unsigned(BI.iteration)*0x27d4eb2fu ^ unsigned(at)*0xf1357ae5u);
    if(keyImages::enabled(1)) {
        const auto probes=keyImages::choose(x,y,1);
        cfg.externalDisk=probes.direct>0;
        cfg.externalWater=probes.water>0;
        BI.image[at].w=keyImages::encode(probes);
    }
    if (BI.tileRel && BI.tileMode) cfg.rel=BI.tileRel[tileOfPixel(x,y)];
    // connections: the light path with this pixel's index (one light path per camera path), as a reservoir
    bidir::VertexIndices<bidir::LOCAL_VERTICES> own;
    own.salt=rng.seed();
    own.storage=static_cast<const bidir::Vertex*>(BI.vertices);
    if (cfg.useVC) {
        const unsigned count=min(*BI.vertexCount,BI.vertexCapacity);
        for (unsigned i=BI.pathHead[lightPath]; i!=0xffffffffu && i<count; i=BI.pathNext[i]) own.index(i);
        if (own.subsampled() && BI.overflow) atomicAdd(BI.overflow+3,unsigned(own.subsampled()));
    }
    GridMerger merger;
    const bidir::PixelPos pp=bidir::pixelSample(rng,x,y);
    const V c=bidir::cameraSubpath(OptixTracer{},L,cam,rng,w,pp.x,pp.y,cfg,own,merger);
    addImage(BI.image,float(x),float(y),finite3(c));
    if (BI.candStats && BI.tileMode) {
        const int slot=candidateSlot(x,y);
        if(slot>=0) BI.candStats[CAND_STRIDE*(size_t(candidateSlots())+size_t(slot))+CS_W]+=fmaxf(0.f,luminance(finite3(merger.caustic)));
    }
}
extern "C" __global__ void __raygen__vcmCamera() {
    const uint3 id=optixGetLaunchIndex();
    const int x=BI.tileX+int(id.x), y=BI.tileY+int(id.y);
    if (x>=params.width || y>=params.height) return;
    vcmCameraPixel(x,y);
}
#endif
