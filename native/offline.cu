#define SPECTRALGI_OPTIX
// Offline programs (photo / cinema / reference), a module of their own so the real-time pipeline stays small:
// spectral path tracing, and GPU versions of the bidirectional integrators of bdpt.cuh (BPT, VCM, PPM, SPPM,
// PSSMLT), sharing the exact code the CPU workers run.
#include <optix.h>
#include <optix_device.h>
#include "bsdf.cuh"

extern "C" { __constant__ Params params; }
#include "scene.cuh"
#include "offline.cuh"
#include "bdpt.cuh"

// ---------------------------------------------------------------- Offline (photo / cinema / reference)
struct OptixTracer { Hit closest(V o,V d,float tmax) const { return trace(o,d,tmax); } };
// One thread per pixel of the current tile, samplesPerLaunch camera samples each. The pixel filter is a
// truncated Gaussian sampled by importance (filtered image estimated without bias), or a box (radius .5).
extern "C" __global__ void __raygen__offline() {
    const uint3 id=optixGetLaunchIndex();
    const OfflineParams& off=*params.offline;
    const int x=off.tileX+int(id.x), y=off.tileY+int(id.y);
    if(x>=params.width || y>=params.height) return;
    const int at=y*params.width+x;
    F4 sum=off.sum[at], sq=off.sumSq[at], alb=off.albedo[at], nor=off.normal[at];
    V firstPoint=gray(0.f); bool firstValid=false;
    for(int k=0;k<off.samplesPerLaunch;++k) {
        unsigned seed=hash32(unsigned(at)*0x9e3779b9u^hash32(off.seed*0x85ebca6bu+off.pass+unsigned(k)));
        float fx=random01(seed)-.5f, fy=random01(seed)-.5f;
        if(off.filterRadius>.5f) {
            const float sigma=.5f*off.filterRadius;
            for(int r=0;r<16;++r) {
                const float a=sqrtf(-2.f*logf(fmaxf(1.f-random01(seed),1e-12f)))*sigma, phi=2.f*PI*random01(seed);
                fx=a*cosf(phi); fy=a*sinf(phi);
                if(fx*fx+fy*fy<=off.filterRadius*off.filterRadius) break;
            }
        }
        const V dir=rayDirection(params.camera,x+.5f+fx,y+.5f+fy);
        const Media medium={cameraMediumOf(),0u};
        OfflineAov aov{gray(0.f),gray(0.f),gray(0.f),false};
        V c=finite3(offlineSample(OptixTracer{},cameraOrigin(),dir,medium,seed,&aov));
        if(off.clampRadiance>0.f && !off.strict) {
            const float m=maximum(c);
            if(m>off.clampRadiance) c=c*(off.clampRadiance/m);
        }
        sum.x+=c.x; sum.y+=c.y; sum.z+=c.z; sum.w+=1.f;
        const float lum=luminance(c);
        sq.x+=lum*lum; sq.y+=lum; sq.w+=1.f;
        if(aov.valid) {
            alb.x+=aov.albedo.x; alb.y+=aov.albedo.y; alb.z+=aov.albedo.z;
            nor.x+=aov.normal.x; nor.y+=aov.normal.y; nor.z+=aov.normal.z;
            if(!firstValid) { firstPoint=aov.position; firstValid=true; }
        }
        alb.w+=1.f; nor.w+=1.f;
    }
    off.sum[at]=sum; off.sumSq[at]=sq; off.albedo[at]=alb; off.normal[at]=nor;
    if(off.motion && off.pass==0) {
        // Cinema: where the first surface of this pixel was in the previous frame (OptiX flow input).
        float px=0.f, py=0.f; bool ok=false;
        if(firstValid) {
            const float* c=off.prevCamera;
            V rel=firstPoint-read3(c);
            float z=dot3(rel,read3(c+3));
            if(z>1e-4f) {
                px=(.5f+.5f*dot3(rel,read3(c+6))/(z*c[12]*c[13]))*params.width;
                py=(.5f+.5f*dot3(rel,read3(c+9))/(z*c[12]))*params.height;
                ok=true;
            }
        }
        off.motion[at]=F4{ok?px:0.f,ok?py:0.f,0.f,ok?1.f:0.f};
    }
}


// ======================================================================== GPU bidirectional integrators
#define BI (*params.offline)
SG bidir::Lights gpuLights() { return bidir::makeLights(vec(BI.sceneCenter[0],BI.sceneCenter[1],BI.sceneCenter[2]),BI.sceneRadius); }
SG void addImage(F4* img,float x,float y,V c) {
    const int ix=min(params.width-1,max(0,int(x))), iy=min(params.height-1,max(0,int(y)));
    F4* p=img+iy*params.width+ix;
    atomicAdd(&p->x,c.x); atomicAdd(&p->y,c.y); atomicAdd(&p->z,c.z);
}
SG void addFiltered(F4* img,float x,float y,V c) {
    bidir::filteredSplat(x,y,params.width,params.height,[&](int i,int j,float w) { addImage(img,float(i),float(j),c*w); });
}
struct ImageSplats { void splat(const bidir::Splat& s) { addFiltered(BI.image,s.x,s.y,finite3(s.rgb)); } };
SG Wavelengths iterationWavelengths() { unsigned s=hash32(BI.seed^unsigned(BI.iteration)*0x51ed270bu); return sampleWavelengths(random01(s)); }

// BPT: one light subpath (16 connectable vertices kept) and one camera subpath per pixel; splats go to the image.
extern "C" __global__ void __raygen__bdpt() {
    const uint3 id=optixGetLaunchIndex();
    const int x=BI.tileX+int(id.x), y=BI.tileY+int(id.y);
    if (x>=params.width || y>=params.height) return;
    const int at=y*params.width+x;
    bidir::Camera cam; cam.init();
    const bidir::Lights L=gpuLights();
    bidir::Rng rng{hash32(BI.seed*0x632be5abu^unsigned(BI.iteration)*0x9e3779b9u^unsigned(at)*0x27d4eb2fu)};
    const Wavelengths w=sampleWavelengths(rng.next());
    bidir::Config cfg; cfg.useVC=true; cfg.useVM=false; cfg.lightPaths=params.width*params.height;
    bidir::LocalVertices<bidir::LOCAL_VERTICES> own;
    ImageSplats splats;
    bidir::PairSink<bidir::LocalVertices<bidir::LOCAL_VERTICES>,ImageSplats> sink{&own,&splats};
    bidir::lightSubpath(OptixTracer{},L,cam,rng,w,cfg,sink);
    bidir::NoMerger nm;
    const bidir::PixelPos pp=bidir::pixelSample(rng,x,y);
    const V c=bidir::cameraSubpath(OptixTracer{},L,cam,rng,w,pp.x,pp.y,cfg,own,nm);
    addImage(BI.image,float(x),float(y),finite3(c));
    if (own.dropped && BI.overflow) atomicAdd(BI.overflow+0,unsigned(own.dropped));
}

// Iteration image -> accumulation (one sample per pixel: camera paths + every splat of the iteration).
extern "C" __global__ void __raygen__accumulate() {
    const uint3 id=optixGetLaunchIndex();
    const int at=int(id.y)*params.width+int(id.x);
    F4& img=BI.image[at];
    const V c=finite3(vec(img.x,img.y,img.z));
    const float lum=luminance(c);
    F4& s=BI.sum[at]; s.x+=c.x; s.y+=c.y; s.z+=c.z; s.w+=1.f;
    F4& q=BI.sumSq[at]; q.x+=lum*lum; q.y+=lum; q.w+=1.f;
    img=F4{0.f,0.f,0.f,0.f};
}

// ---- VCM / PPM: light pass (all light vertices of the iteration stored, chained per path and per grid cell)
SG unsigned cellHash(int x,int y,int z) { return (unsigned(x*73856093)^unsigned(y*19349663)^unsigned(z*83492791))&BI.gridMask; }
SG void cellOf(V p,int& x,int& y,int& z) {
    const float s=1.f/BI.gridCell;
    x=int(floorf((p.x-BI.gridLo[0])*s)); y=int(floorf((p.y-BI.gridLo[1])*s)); z=int(floorf((p.z-BI.gridLo[2])*s));
}
struct GlobalVertices {
    unsigned head=0xffffffffu;
    void vertex(const bidir::Vertex& v) {
        const unsigned i=atomicAdd(BI.vertexCount,1u);
        if (i>=BI.vertexCapacity) { if (BI.overflow) atomicAdd(BI.overflow+1,1u); return; }
        static_cast<bidir::Vertex*>(BI.vertices)[i]=v;
        BI.pathNext[i]=head; head=i;
        if (v.mergeable && BI.bidirMode!=0) {
            int cx,cy,cz; cellOf(v.p,cx,cy,cz);
            BI.gridNext[i]=atomicExch(BI.gridHead+cellHash(cx,cy,cz),i);
        }
    }
};
SG bidir::Config vcmConfig() {
    bidir::Config cfg;
    cfg.useVC=BI.bidirMode!=2; cfg.useVM=true; cfg.ppm=BI.bidirMode==2;
    cfg.lightPaths=BI.lightPaths;
    cfg.radius2=BI.radius*BI.radius;
    const float eta=PI*cfg.radius2*BI.lightPaths;
    cfg.vmFactor=eta; cfg.vcFactor=cfg.useVC?1.f/eta:0.f; cfg.vmNorm=1.f/(PI*cfg.radius2*BI.lightPaths);
    return cfg;
}
extern "C" __global__ void __raygen__vcmLight() {
    const int path=BI.tileX+int(optixGetLaunchIndex().x);
    if (path>=BI.lightPaths) return;
    bidir::Camera cam; cam.init();
    const bidir::Lights L=gpuLights();
    bidir::Rng rng{hash32(BI.seed*0x9e3779b9u^unsigned(BI.iteration)*0x2545f491u^unsigned(path)*0x85ebca6bu)};
    const Wavelengths w=iterationWavelengths();
    const bidir::Config cfg=vcmConfig();
    GlobalVertices store; ImageSplats splats;
    bidir::PairSink<GlobalVertices,ImageSplats> sink{&store,cfg.useVC?&splats:nullptr};
    bidir::lightSubpath(OptixTracer{},L,cam,rng,w,cfg,sink);
    BI.pathHead[path]=store.head;
}
// Merging through the grid; the 8 cells around p are visited once each (vertices are matched to their own cell).
struct GridMerger {
    V merge(const bidir::State& st,const bidir::Hitinfo& hi,const bidir::Config& cfg) {
        const bidir::Vertex* vs=static_cast<const bidir::Vertex*>(BI.vertices);
        const unsigned count=min(*BI.vertexCount,BI.vertexCapacity);
        SP sum=sp(0.f), sumHero=sp(0.f);
        const float s=1.f/BI.gridCell;
        const int bx=int(floorf((hi.p.x-BI.gridLo[0])*s-.5f)), by=int(floorf((hi.p.y-BI.gridLo[1])*s-.5f)), bz=int(floorf((hi.p.z-BI.gridLo[2])*s-.5f));
        for (int dz=0;dz<2;++dz) for (int dy=0;dy<2;++dy) for (int dx=0;dx<2;++dx) {
            const int cx=bx+dx, cy=by+dy, cz=bz+dz;
            for (unsigned i=BI.gridHead[cellHash(cx,cy,cz)]; i!=0xffffffffu && i<count; i=BI.gridNext[i]) {
                const bidir::Vertex& lv=vs[i];
                int vx,vy,vz; cellOf(lv.p,vx,vy,vz);
                if (vx!=cx || vy!=cy || vz!=cz) continue;
                const V d=lv.p-hi.p;
                if (dot3(d,d)>cfg.radius2) continue;
                if (OFF.maxDepth>0 && st.len+lv.len>OFF.maxDepth+1) continue;      // same length rule as the CPU merge
                const V wl=lv.sc.wo;
                const BsdfEval e=bidir::evalDir(hi.sc,hi.sc.wo,wl);
                if (maximum(e.value)<=0.f) continue;
                const float c=fabsf(dot3(hi.sc.bsdf.ng,wl));     // geometric area density (see bidir::sppmFlux)
                if (c<1e-5f) continue;
                float mis=1.f;
                if (!cfg.ppm) {
                    const float rev=bidir::evalDir(hi.sc,wl,hi.sc.wo).pdf;
                    const float wLight=lv.dVCM*cfg.vcFactor+lv.dVM*e.pdf;
                    const float wCamera=st.dVCM*cfg.vcFactor+st.dVM*rev;
                    mis=1.f/(wLight+1.f+wCamera);
                }
                const SP f=bidir::spec(e.value*(1.f/c),st.w)*lv.beta*mis;
                if (lv.single) sumHero=sumHero+bidir::heroOnly(f); else sum=sum+f;
            }
        }
        V rgb=bidir::toRgb(st.beta*sum*cfg.vmNorm,st.w);
        if (spMax(sumHero)>0.f) rgb=rgb+bidir::toRgb(st.beta*sumHero*cfg.vmNorm,bidir::combined(st.w,true));
        return rgb;
    }
};
extern "C" __global__ void __raygen__vcmCamera() {
    const uint3 id=optixGetLaunchIndex();
    const int x=BI.tileX+int(id.x), y=BI.tileY+int(id.y);
    if (x>=params.width || y>=params.height) return;
    const int at=y*params.width+x;
    bidir::Camera cam; cam.init();
    const bidir::Lights L=gpuLights();
    bidir::Rng rng{hash32(BI.seed*0x632be5abu^unsigned(BI.iteration)*0x68e31da4u^unsigned(at)*0x27d4eb2fu)};
    const Wavelengths w=iterationWavelengths();
    const bidir::Config cfg=vcmConfig();
    // connections: the light path with this pixel's index (one light path per camera path)
    bidir::LocalVertices<bidir::LOCAL_VERTICES> own;
    if (cfg.useVC) {
        const bidir::Vertex* vs=static_cast<const bidir::Vertex*>(BI.vertices);
        const unsigned count=min(*BI.vertexCount,BI.vertexCapacity);
        for (unsigned i=BI.pathHead[at%BI.lightPaths]; i!=0xffffffffu && i<count; i=BI.pathNext[i]) own.vertex(vs[i]);
        if (own.dropped && BI.overflow) atomicAdd(BI.overflow+3,unsigned(own.dropped));
    }
    GridMerger merger;
    const bidir::PixelPos pp=bidir::pixelSample(rng,x,y);
    const V c=bidir::cameraSubpath(OptixTracer{},L,cam,rng,w,pp.x,pp.y,cfg,own,merger);
    addImage(BI.image,float(x),float(y),finite3(c));
}

// ---- SPPM
extern "C" __global__ void __raygen__sppmCamera() {
    const uint3 id=optixGetLaunchIndex();
    const int x=BI.tileX+int(id.x), y=BI.tileY+int(id.y);
    if (x>=params.width || y>=params.height) return;
    const int at=y*params.width+x;
    bidir::Camera cam; cam.init();
    const bidir::Lights L=gpuLights();
    bidir::Rng rng{hash32(BI.seed*0x2545f491u^unsigned(BI.iteration)*0x9e3779b9u^unsigned(at)*0x85ebca6bu)};
    const Wavelengths w=iterationWavelengths();
    bidir::VisiblePoint& vp=static_cast<bidir::VisiblePoint*>(BI.visible)[at];
    const bidir::PixelPos pp=bidir::pixelSample(rng,x,y);
    const V direct=bidir::sppmCamera(OptixTracer{},L,cam,rng,w,pp.x,pp.y,vp);
    F4& d=BI.sppmDirect[at]; d.x+=direct.x; d.y+=direct.y; d.z+=direct.z; d.w+=1.f;
    BI.sppmStats[at].w=luminance(direct);
    F4& tau=BI.sppmTau[at];
    if (tau.w<=0.f) {
        const float foot=vp.valid?4.f*sqrtf(dot3(vp.p-cam.pos,vp.p-cam.pos))*(2.f*cam.tanY/params.height):0.f;
        const float r=fmaxf(BI.mergeRadius,fminf(foot,4.f*BI.mergeRadius));   // far points: at most 4x the set radius
        tau.w=r*r;
    }
    if (vp.valid) atomicMax(BI.rmaxBits,__float_as_uint(sqrtf(tau.w)));
}
extern "C" __global__ void __raygen__sppmGrid() {
    const uint3 id=optixGetLaunchIndex();
    const int at=int(id.y)*params.width+int(id.x);
    const bidir::VisiblePoint& vp=static_cast<const bidir::VisiblePoint*>(BI.visible)[at];
    if (!vp.valid) return;
    int cx,cy,cz; cellOf(vp.p,cx,cy,cz);
    BI.gridNext[at]=atomicExch(BI.gridHead+cellHash(cx,cy,cz),unsigned(at));
}
struct SppmDeposit {
    void operator()(const bidir::Hitinfo& hi,const bidir::State& st) const {
        const bidir::VisiblePoint* vps=static_cast<const bidir::VisiblePoint*>(BI.visible);
        const float s=1.f/BI.gridCell;
        const int bx=int(floorf((hi.p.x-BI.gridLo[0])*s-.5f)), by=int(floorf((hi.p.y-BI.gridLo[1])*s-.5f)), bz=int(floorf((hi.p.z-BI.gridLo[2])*s-.5f));
        const unsigned pixels=unsigned(params.width*params.height);
        for (int dz=0;dz<2;++dz) for (int dy=0;dy<2;++dy) for (int dx=0;dx<2;++dx) {
            const int cx=bx+dx, cy=by+dy, cz=bz+dz;
            for (unsigned k=BI.gridHead[cellHash(cx,cy,cz)]; k!=0xffffffffu && k<pixels; k=BI.gridNext[k]) {
                const bidir::VisiblePoint& vp=vps[k];
                int vx,vy,vz; cellOf(vp.p,vx,vy,vz);
                if (vx!=cx || vy!=cy || vz!=cz) continue;
                const V d=vp.p-hi.p;
                if (dot3(d,d)>BI.sppmTau[k].w) continue;
                const V phi=bidir::sppmFlux(vp,hi,st);
                F4* a=BI.sppmPhi+k;
                atomicAdd(&a->x,phi.x); atomicAdd(&a->y,phi.y); atomicAdd(&a->z,phi.z); atomicAdd(&a->w,1.f);
            }
        }
    }
};
extern "C" __global__ void __raygen__sppmPhoton() {
    const int i=BI.tileX+int(optixGetLaunchIndex().x);
    if (i>=BI.photons) return;
    const bidir::Lights L=gpuLights();
    bidir::Rng rng{hash32(BI.seed*0x6c8e9cf5u^unsigned(BI.iteration)*0x27d4eb2fu^unsigned(i)*0xcc9e2d51u)};
    const Wavelengths w=iterationWavelengths();
    SppmDeposit deposit;
    bidir::sppmPhoton(OptixTracer{},L,rng,w,deposit);
}
extern "C" __global__ void __raygen__sppmUpdate() {
    const uint3 id=optixGetLaunchIndex();
    const int at=int(id.y)*params.width+int(id.x);
    F4& phi=BI.sppmPhi[at]; F4& tau=BI.sppmTau[at]; F4& stat=BI.sppmStats[at];
    const V flux=finite3(vec(phi.x,phi.y,phi.z));
    const float m=phi.w;
    const double now=stat.w+(tau.w>0.f?luminance(flux)/(double(BI.photons)*PI*tau.w):0.0);
    stat.y+=float(now); stat.z+=float(now*now);
    if (m>0.f) {
        const float n=stat.x+BI.mergeAlpha*m, r2=tau.w*n/(stat.x+m);
        const float k=r2/tau.w;
        tau.x=(tau.x+flux.x)*k; tau.y=(tau.y+flux.y)*k; tau.z=(tau.z+flux.z)*k; tau.w=r2; stat.x=n;
    }
    phi=F4{0.f,0.f,0.f,0.f};
    const F4 d=BI.sppmDirect[at];
    const float iters=fmaxf(d.w,1.f);
    const float norm=tau.w>0.f && BI.emitted>0.f?1.f/(BI.emitted*PI*tau.w):0.f;
    const V est=vec(d.x/iters+tau.x*norm,d.y/iters+tau.y*norm,d.z/iters+tau.z*norm);
    BI.sum[at]=F4{est.x*iters,est.y*iters,est.z*iters,iters};
    BI.sumSq[at]=F4{stat.z,stat.y,0.f,iters};
}

// ---- PSSMLT
struct BootSampler {                         // the first (large-step) evaluation of a fresh primary sample vector
    bidir::Rng rng;
    float next() { return rng.next(); }
    unsigned seed() { return hash32(unsigned(next()*4294967040.f)^0x5bd1e995u); }
};
struct GpuPrimary {                          // bidir::Primary with the sample vector in global memory
    float* x; int* mod; float* bx; int* bmod; int dims;
    int iteration, lastLarge, index; bool large; bidir::Rng rng;
    float next() {
        const int i=index++;
        if (i>=dims) return rng.next();                          // beyond the stored dimensions: fresh (pseudo-marginal)
        float& v=x[i]; int& m=mod[i];
        if (m<lastLarge) { v=rng.next(); m=lastLarge; }
        bx[i]=v; bmod[i]=m;
        if (large) v=rng.next();
        else {
            const float nrm=sqrtf(-2.f*logf(fmaxf(1.f-rng.next(),1e-12f)))*cosf(2.f*PI*rng.next());
            v+=nrm*.01f*sqrtf(float(iteration-m));
            v-=floorf(v);
        }
        m=iteration;
        return v;
    }
    unsigned seed() { return hash32(unsigned(next()*4294967040.f)^0x5bd1e995u); }
    void start(bool l) { ++iteration; large=l; index=0; }
    void accept() { if (large) lastLarge=iteration; }
    void reject() {
        const int n=min(index,dims);
        for (int i=0;i<n;++i) if (mod[i]==iteration) { x[i]=bx[i]; mod[i]=bmod[i]; }
        --iteration;
    }
};
extern "C" __global__ void __raygen__mltBootstrap() {
    const int i=BI.tileX+int(optixGetLaunchIndex().x);
    if (i>=BI.chains) return;                                    // chains = bootstrap count during the bootstrap
    bidir::Camera cam; cam.init();
    const bidir::Lights L=gpuLights();
    BootSampler ps{{hash32(BI.seed^unsigned(i)*0x85ebca6bu)}};
    bidir::SplatList<bidir::MLT_SPLATS> out;
    BI.mltF[i]=bidir::mltEvaluate(OptixTracer{},L,cam,ps,out);
}
SG void splatList(const bidir::SplatList<bidir::MLT_SPLATS>& l,float weight,F4* image) {
    for (int k=0;k<l.n;++k) addFiltered(image,l.s[k].x,l.s[k].y,l.s[k].rgb*weight);
}
extern "C" __global__ void __raygen__mltChain() {
    const int c=int(optixGetLaunchIndex().x);
    if (c>=BI.chains) return;
    bidir::Camera cam; cam.init();
    const bidir::Lights L=gpuLights();
    const size_t off=size_t(c)*BI.mltDims;
    GpuPrimary ps{BI.mltX+off,BI.mltMod+off,BI.mltBackup+off,BI.mltBackupMod+off,BI.mltDims,
                  BI.mltIter[c],BI.mltLastLarge[c],0,false,{BI.mltRng[c]}};
    bidir::SplatList<bidir::MLT_SPLATS>& cur=static_cast<bidir::SplatList<bidir::MLT_SPLATS>*>(BI.mltCur)[c];
    float fc=BI.mltFc[c];
    F4* image=BI.image+size_t(c%BI.groups)*params.width*params.height;
    if (fc<0.f) {                                                // reproduce the chosen bootstrap sample
        ps.rng.s=BI.mltSeed[c]; ps.iteration=0; ps.lastLarge=0;
        for (int i=0;i<BI.mltDims;++i) { ps.mod[i]=0; }
        ps.start(true);
        fc=bidir::mltEvaluate(OptixTracer{},L,cam,ps,cur);
        ps.accept();
        ps.rng.s=hash32(BI.seed*0x27d4eb2fu+unsigned(c));
    }
    bidir::SplatList<bidir::MLT_SPLATS> prop;
    for (int k=0;k<BI.mutations;++k) {
        const bool large=ps.rng.next()<BI.largeStep;
        ps.start(large);
        const float fp=bidir::mltEvaluate(OptixTracer{},L,cam,ps,prop);
        if ((prop.dropped || prop.droppedVertices) && BI.overflow) { atomicAdd(BI.overflow+2,unsigned(prop.dropped)); atomicAdd(BI.overflow+0,unsigned(prop.droppedVertices)); }
        if (large) { BI.mltLarge[2*c]+=isfinite(fp)?fmaxf(fp,0.f):0.f; BI.mltLarge[2*c+1]+=1.f; }
        const float a=fc>0.f?fminf(1.f,fp/fc):1.f;
        if (fp>0.f) splatList(prop,a/fp,image);
        if (fc>0.f) splatList(cur,(1.f-a)/fc,image);
        if (ps.rng.next()<a) { fc=fp; cur=prop; ps.accept(); } else ps.reject();
    }
    BI.mltFc[c]=fc; BI.mltIter[c]=ps.iteration; BI.mltLastLarge[c]=ps.lastLarge; BI.mltRng[c]=ps.rng.s;
}
// Image = pixels * b * splats / mutations; noise statistics from the independent chain groups.
extern "C" __global__ void __raygen__mltPublish() {
    const uint3 id=optixGetLaunchIndex();
    const int at=int(id.y)*params.width+int(id.x), pixels=params.width*params.height;
    if (!(BI.mltTotal>0.f)) return;
    const float scale=float(pixels)*BI.mltB/BI.mltTotal, groupScale=scale*BI.groups;
    V est=gray(0.f); float s1=0.f, s2=0.f;
    for (int g=0;g<BI.groups;++g) {
        const F4 v=BI.image[size_t(g)*pixels+at];
        const V c=finite3(vec(v.x,v.y,v.z));
        est=est+c*scale;
        const float e=luminance(c)*groupScale;
        s1+=e; s2+=e*e;
    }
    // weight = mutations per pixel, the same unit as the CPU chains (GPU + CPU merge by sample count)
    const float wgt=fmaxf(1.f,BI.mltTotal/float(pixels));
    BI.sum[at]=F4{est.x*wgt,est.y*wgt,est.z*wgt,wgt};
    BI.sumSq[at]=F4{s2,s1,0.f,float(BI.groups)};
}
