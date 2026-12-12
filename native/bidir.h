#pragma once
// CPU light transport beyond path tracing, on the same scene, materials, media and spectral model as the
// path tracer (offline.cuh). Included by offline.cpp after scene.cuh / offline.cuh (host `params`).
//
//  * BPT  - bidirectional path tracing: every (s,t) strategy (camera path hitting lights, light sampling,
//           all vertex connections, light tracing to the camera), MIS by the balance heuristic through the
//           recursive quantities of Georgiev et al. 2012 (dVCM, dVC, dVM). Unbiased.
//  * VCM  - BPT plus vertex merging (photon density estimation at surface vertices) with a radius shrinking
//           as r_i = r_1 i^((alpha-1)/2). Consistent (biased for finite radius).
//  * PPM  - merging only (progressive photon mapping through the same machinery). Consistent.
//  * SPPM - stochastic progressive photon mapping (Hachisuka & Jensen 2009): per-pixel visible points with
//           their own radius and flux statistics; direct light by light sampling + MIS. Consistent.
//  * MLT  - primary-sample-space Metropolis (Kelemen et al. 2002) over the BPT estimator, bootstrap
//           normalisation. Consistent (start-up bias vanishes with the number of mutations).
// Vertices: opaque surfaces (BSDF), medium scattering points (Henyey-Greenstein phase; water, haze, height
// fog), and specular events (dielectric interfaces, thin-film reflections) that cannot be connected.
// Thin-film transmission and media attenuation are part of every segment and every connection.
// Merging happens at surface vertices only: a medium vertex has zero merging probability in the MIS
// recursion (per-vertex eta), so the weights still sum to one. Wavelengths: per sample for BPT/MLT, shared
// by all paths of an iteration for VCM/PPM/SPPM (photons and camera vertices must use the same ones).
#include <vector>
#include <thread>
#include <atomic>
#include <mutex>
#include <algorithm>
#include "bdpt.cuh"

namespace bidir {

struct Primary {
    struct X { float v=0.f, backup=0.f; long modified=0, backupModified=0; };
    std::vector<X> x;
    long iteration=0, lastLarge=0;
    bool large=true;
    int index=0;
    float sigma=.01f, largeProb=.3f;
    Rng rng{1u};
    void start(bool largeStep) { ++iteration; large=largeStep; index=0; }
    float next() {
        if (index>=int(x.size())) x.resize(index+1);
        X& xi=x[index++];
        if (xi.modified<lastLarge) { xi.v=rng.next(); xi.modified=lastLarge; }
        xi.backup=xi.v; xi.backupModified=xi.modified;
        if (large) xi.v=rng.next();
        else {
            const long n=iteration-xi.modified;
            const float normal=sqrtf(-2.f*logf(fmaxf(1.f-rng.next(),1e-12f)))*cosf(2.f*PI*rng.next());
            const float effSigma=sigma*sqrtf(float(n));
            xi.v+=normal*effSigma;
            xi.v-=floorf(xi.v);
        }
        xi.modified=iteration;
        return xi.v;
    }
    unsigned seed() { return hash32(unsigned(next()*4294967040.f)^0x5bd1e995u); }
    void accept() { if (large) lastLarge=iteration; }
    void reject() {
        for (X& xi : x) if (xi.modified==iteration) { xi.v=xi.backup; xi.modified=xi.backupModified; }
        --iteration;
    }
};

// ------------------------------------------------------------------ hash grid (merging)
struct Grid {
    std::vector<int> cellStart, indices; float cell=1.f; V lo; unsigned mask=0;
    static unsigned hashOf(int x,int y,int z) { return unsigned(x*73856093)^unsigned(y*19349663)^unsigned(z*83492791); }
    void build(const std::vector<Vertex>& v,float radius) {
        cell=2.f*radius; lo=gray(1e30f);
        for (const Vertex& x : v) lo=vec(fminf(lo.x,x.p.x),fminf(lo.y,x.p.y),fminf(lo.z,x.p.z));
        unsigned size=1; while (size<v.size()*2+16) size<<=1;
        mask=size-1; cellStart.assign(size+1,0); indices.assign(v.size(),0);
        std::vector<unsigned> key(v.size());
        for (size_t i=0;i<v.size();++i) {
            if (!v[i].mergeable) { key[i]=~0u; continue; }
            const V q=(v[i].p-lo)*(1.f/cell);
            key[i]=hashOf(int(q.x),int(q.y),int(q.z))&mask;
            ++cellStart[key[i]+1];
        }
        for (unsigned i=0;i<size;++i) cellStart[i+1]+=cellStart[i];
        std::vector<int> fill(cellStart.begin(),cellStart.end()-1);
        for (size_t i=0;i<v.size();++i) if (key[i]!=~0u) indices[fill[key[i]]++]=int(i);
    }
    template<class F> void query(V p,float radius,F&& f) const {
        if (indices.empty()) return;
        const V q=(p-lo)*(1.f/cell);
        const int px=int(floorf(q.x-.5f)), py=int(floorf(q.y-.5f)), pz=int(floorf(q.z-.5f));
        // The 8 neighbouring cells may share hash buckets: visit every bucket once (no double counting).
        unsigned seen[8]; int n=0;
        for (int dz=0;dz<2;++dz) for (int dy=0;dy<2;++dy) for (int dx=0;dx<2;++dx) {
            const unsigned k=hashOf(px+dx,py+dy,pz+dz)&mask;
            bool dup=false;
            for (int j=0;j<n;++j) dup|=seen[j]==k;
            if (dup) continue;
            seen[n++]=k;
            for (int i=cellStart[k];i<cellStart[k+1];++i) f(indices[i]);
        }
        (void)radius;
    }
};

// Merging at a camera surface vertex with every light vertex within the radius.
inline V mergeAt(const State& st,const Hitinfo& hi,const std::vector<Vertex>& lights,const Grid& grid,const Config& cfg) {
    SP sum=sp(0.f), sumHero=sp(0.f);
    grid.query(hi.p,sqrtf(cfg.radius2),[&](int i) {
        const Vertex& lv=lights[i];
        const V d=lv.p-hi.p;
        if (!onMergeDisk(d,cfg.radius2,hi.sc.bsdf.ng,lv.sc.bsdf.ng)) return;
        if (OFF.maxDepth>0 && st.len+lv.len>OFF.maxDepth+1) return;     // the same length rule as connections (GPU too)
        const V wl=lv.sc.wo;
        const SpecEval e=evalDirS(hi.sc,hi.sc.wo,wl,st.w);
        if (spMax(e.value)<=0.f) return;
        const float c=fabsf(dot3(hi.sc.bsdf.ng,wl));            // geometric area density (see sppmFlux)
        if (c<1e-5f) return;
        const float rev=pdfDir(hi.sc,wl,hi.sc.wo);
        float mis=1.f;
        if (!cfg.ppm) {
            const float wLight=lv.dVCM*cfg.vcFactor+lv.dVM*e.pdf;
            const float wCamera=st.dVCM*cfg.vcFactor+st.dVM*rev;
            mis=1.f/(wLight+1.f+wCamera);
        }
        const SP f=e.value*(1.f/c)*lv.beta*mis;          // value/|Ng.wl|: shading-normal kernel over geometric area
        if (lv.single) sumHero=sumHero+heroOnly(f); else sum=sum+f;
    });
    V rgb=toRgb(st.beta*sum*cfg.vmNorm,st.w);
    if (spMax(sumHero)>0.f) rgb=rgb+toRgb(st.beta*sumHero*cfg.vmNorm,combined(st.w,true));
    return rgb;
}


// ------------------------------------------------------------------ CPU storage for the shared core
struct VectorSink {
    std::vector<Vertex>* store; std::vector<Splat>* splats;
    void vertex(const Vertex& v) { if (store) store->push_back(v); }
    void splat(const Splat& s) { if (splats) splats->push_back(s); }
    bool wantsSplats() const { return splats!=nullptr; }
};
struct VectorOwn {
    const std::vector<Vertex>* v;
    int count() const { return v?int(v->size()):0; }
    const Vertex& at(int i) const { return (*v)[size_t(i)]; }
    float scale() const { return 1.f; }                    // complete storage
};
struct GridMerger {
    const std::vector<Vertex>* all; const Grid* grid;
    V merge(const State& st,const Hitinfo& hi,const Config& cfg) { return grid?mergeAt(st,hi,*all,*grid,cfg):gray(0.f); }
};

// ------------------------------------------------------------------ drivers
struct Image {
    int W=0,H=0;
    std::vector<V> rgb;
    void reset(int w,int h) { W=w; H=h; rgb.assign(size_t(w)*h,gray(0.f)); }
    void add(float x,float y,V c) {
        const int ix=min(W-1,max(0,int(x))), iy=min(H-1,max(0,int(y)));
        V& p=rgb[size_t(iy)*W+ix]; p=p+c;
    }
};

template<class F> void parallel(int threads,F&& f) {
    std::vector<std::thread> pool;
    for (int t=0;t<threads;++t) pool.emplace_back([&,t] { f(t); });
    for (auto& th : pool) th.join();
}

// BPT / VCM / PPM iteration: light subpaths (stored for merging), camera subpaths, splats. Adds one sample
// per pixel to `out` (rgb per pixel for this iteration).
template<class T> void vcmIteration(const T& tracer,const Lights& L,const Camera& cam,int mode,int iteration,unsigned seed,int threads,
                                    std::vector<V>& out,const std::atomic<bool>& stop) {
    const int W=cam.W, H=cam.H, pixels=W*H;
    Config cfg;
    cfg.useVC=mode!=2; cfg.useVM=mode!=0; cfg.ppm=mode==2;
    const int lightPaths=cfg.useVM?min(pixels,262144):pixels;
    cfg.lightPaths=lightPaths;
    float radius=OFF.mergeRadius*powf(float(iteration+1),.5f*(OFF.mergeAlpha-1.f));
    radius=fmaxf(radius,1e-5f);
    cfg.radius2=radius*radius;
    const float eta=PI*cfg.radius2*lightPaths;
    cfg.vmFactor=cfg.useVM?eta:0.f; cfg.vcFactor=cfg.useVC?1.f/eta:0.f; cfg.vmNorm=1.f/(PI*cfg.radius2*lightPaths);
    if (!cfg.useVM) { cfg.vmFactor=0.f; cfg.vcFactor=0.f; }
    std::vector<std::vector<Splat>> splats(threads);
    out.assign(size_t(pixels),gray(0.f));
    if (cfg.useVM) {
        // Shared wavelengths for this iteration (photons and camera vertices must agree).
        Rng wr{hash32(seed^0x1234567u)};
        const Wavelengths w=sampleWavelengths(wr.next());
        std::vector<std::vector<Vertex>> parts(threads);
        parallel(threads,[&](int t) {
            for (int i=t;i<lightPaths && !stop.load();i+=threads) {
                Rng rng{hash32(seed*0x9e3779b9u^unsigned(i)*0x85ebca6bu)};
                VectorSink sink{&parts[t],cfg.useVC?&splats[t]:nullptr};
                lightSubpath(tracer,L,cam,rng,w,cfg,sink);
            }
        });
        std::vector<Vertex> all;
        for (auto& p : parts) all.insert(all.end(),p.begin(),p.end());
        Grid grid; grid.build(all,radius);
        parallel(threads,[&](int t) {
            std::vector<Vertex> own;
            for (int y=t;y<H && !stop.load();y+=threads) for (int x=0;x<W;++x) {
                const int at=y*W+x;
                Rng rng{hash32(seed*0x632be5abu^unsigned(at)*0x27d4eb2fu)};
                own.clear();
                // connections use a fresh light subpath of this pixel (same wavelengths)
                if (cfg.useVC) { VectorSink sink{&own,nullptr}; lightSubpath(tracer,L,cam,rng,w,cfg,sink); }
                VectorOwn ownView{cfg.useVC?&own:nullptr}; GridMerger merger{&all,&grid};
                const bidir::PixelPos pp=bidir::pixelSample(rng,x,y);
                out[at]=cameraSubpath(tracer,L,cam,rng,w,pp.x,pp.y,cfg,ownView,merger);
            }
        });
    } else {
        parallel(threads,[&](int t) {
            std::vector<Vertex> own;
            for (int y=t;y<H && !stop.load();y+=threads) for (int x=0;x<W;++x) {
                const int at=y*W+x;
                Rng rng{hash32(seed*0x632be5abu^unsigned(at)*0x27d4eb2fu)};
                const Wavelengths w=sampleWavelengths(rng.next());
                own.clear();
                VectorSink sink{&own,&splats[t]};
                lightSubpath(tracer,L,cam,rng,w,cfg,sink);
                VectorOwn ownView{&own}; NoMerger nm;
                const bidir::PixelPos pp=bidir::pixelSample(rng,x,y);
                out[at]=cameraSubpath(tracer,L,cam,rng,w,pp.x,pp.y,cfg,ownView,nm);
            }
        });
    }
    for (auto& s : splats) for (const Splat& p : s) {
        const V c=finite3(p.rgb);
        filteredSplat(p.x,p.y,W,H,[&](int i,int j,float wgt) { V& o=out[size_t(j)*W+i]; o=o+c*wgt; });
    }
}

// ---- SPPM (CPU driver around the shared sppmCamera / sppmPhoton)
struct SppmPixel {
    V direct=gray(0.f); V tau=gray(0.f); V phi=gray(0.f); float r2=0.f, n=0.f; int m=0;
    V directNow=gray(0.f);                 // this iteration's direct light
    double inst[3]{}, inst2[3]{};          // per-iteration estimates per channel and their squares (noise statistics only)
};

template<class T> void sppmIteration(const T& tracer,const Lights& L,const Camera& cam,int iteration,unsigned seed,int threads,
                                     std::vector<SppmPixel>& px,long long& emitted,const std::atomic<bool>& stop) {
    const int W=cam.W, H=cam.H, pixels=W*H;
    Rng wr{hash32(seed^0x51ed270bu)};
    const Wavelengths w=sampleWavelengths(wr.next());
    std::vector<VisiblePoint> vp(static_cast<size_t>(pixels));
    (void)iteration;
    parallel(threads,[&](int t) {
        for (int y=t;y<H && !stop.load();y+=threads) for (int x=0;x<W;++x) {
            const int at=y*W+x;
            Rng rng{hash32(seed*0x2545f491u^unsigned(at)*0x9e3779b9u)};
            const bidir::PixelPos pp=bidir::pixelSample(rng,x,y);
            const V direct=sppmCamera(tracer,L,cam,rng,w,pp.x,pp.y,vp[at]);
            SppmPixel& p=px[at];
            p.direct=p.direct+direct; p.directNow=direct;
            if (p.r2<=0.f) {
                const float foot=vp[at].valid?4.f*sqrtf(dot3(vp[at].p-cam.pos,vp[at].p-cam.pos))*(2.f*cam.tanY/H):0.f;
                const float r=fmaxf(OFF.mergeRadius,fminf(foot,4.f*OFF.mergeRadius));
                p.r2=r*r;
            }
        }
    });
    float rmax=0.f;
    for (int i=0;i<pixels;++i) if (vp[i].valid) rmax=fmaxf(rmax,sqrtf(px[i].r2));
    std::vector<Vertex> pts; std::vector<int> owner;
    for (int i=0;i<pixels;++i) if (vp[i].valid) { Vertex v{}; v.p=vp[i].p; v.mergeable=true; pts.push_back(v); owner.push_back(i); }
    Grid grid; grid.build(pts,fmaxf(rmax,1e-5f));
    const int photons=min(pixels,1<<20);
    std::vector<std::vector<std::pair<int,V>>> hits(threads);
    parallel(threads,[&](int t) {
        for (int i=t;i<photons && !stop.load();i+=threads) {
            Rng rng{hash32(seed*0x6c8e9cf5u^unsigned(i)*0xcc9e2d51u)};
            auto deposit=[&](const Hitinfo& hi,const State& st) {
                grid.query(hi.p,rmax,[&](int k) {
                    const int at=owner[k];
                    const V d=vp[at].p-hi.p;
                    if (!onMergeDisk(d,px[at].r2,vp[at].sc.bsdf.ng,hi.sc.bsdf.ng)) return;
                    const V phi=sppmFlux(vp[at],hi,st);
                    hits[t].push_back({at,phi});
                });
            };
            sppmPhoton(tracer,L,rng,w,deposit);
        }
    });
    emitted+=photons;
    for (auto& h : hits) for (auto& [at,phi] : h) { px[at].phi=px[at].phi+phi; ++px[at].m; }
    const float alpha=OFF.mergeAlpha;
    for (int i=0;i<pixels;++i) {
        SppmPixel& p=px[i];
        const double k=p.r2>0.f?1.0/(double(photons)*PI*p.r2):0.0;
        const double now[3]={p.directNow.x+p.phi.x*k,p.directNow.y+p.phi.y*k,p.directNow.z+p.phi.z*k};
        for (int c=0;c<3;++c) { p.inst[c]+=now[c]; p.inst2[c]+=now[c]*now[c]; }
        if (p.m>0) {
            const float n=p.n+alpha*p.m, r2=p.r2*n/(p.n+p.m);
            p.tau=(p.tau+p.phi)*(r2/p.r2); p.n=n; p.r2=r2;
        }
        p.phi=gray(0.f); p.m=0;
    }
}

} // namespace bidir
