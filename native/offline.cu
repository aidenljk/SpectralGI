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
// look: a ray that looks at the scene (camera chain, connection to the camera): foliage as drawn (scene.cuh VIS_LOOK)
// sort: shader execution reordering before the caller shades the hit (scene.cuh trace); the walks' own segments ask for it
struct OptixTracer {
    Hit closest(V o,V d,float tmax,bool look=false,bool sort=false) const { return trace(o,d,tmax,OPTIX_RAY_FLAG_NONE,look?255u:RAY_LIGHT,sort); }
};
// One thread per pixel of the current tile, samplesPerLaunch camera samples each. The pixel filter is a
// truncated Gaussian sampled by importance (filtered image estimated without bias), or a box (radius .5).
extern "C" __global__ void __raygen__offline() {
    const uint3 id=optixGetLaunchIndex();
    const OfflineParams& off=*params.offline;
    const int x=off.tileX+int(id.x), y=off.tileY+int(id.y);
    if(x>=params.width || y>=params.height) return;
    const int at=y*params.width+x;
    F4 sum=off.sum[at], sq=off.sumSq[at], alb=off.albedo[at], nor=off.normal[at];
    // (state kept across the traces costs at every segment: the motion's ray is the first sample's (sky) or the first
    // surface's, rebuilt from its film offset after the loop; the specular sums go to their buffer per sample)
    V firstPoint=gray(0.f); bool firstValid=false; float firstDx=0.f, firstDy=0.f;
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
        fx+=off.filmShift[0]; fy+=off.filmShift[1];        // (offsets from the unshifted pixel centre from here on)
        const V dir=rayDirection(params.camera,x+.5f+fx,y+.5f+fy);
        if(k==0) { firstDx=fx; firstDy=fy; }
        const Media medium={cameraMediumOf(),0u};
        OfflineAov aov{gray(0.f),gray(0.f),gray(0.f),false,gray(0.f),1.f};
        V c=finite3(offlineSample(OptixTracer{},cameraOrigin(),dir,medium,seed,&aov));
        if(off.clampRadiance>0.f && !off.strict) {
            const float m=maximum(c);
            if(m>off.clampRadiance) c=c*(off.clampRadiance/m);
        }
        if(off.ptImage) { F4& im=off.image[at]; im.x+=c.x; im.y+=c.y; im.z+=c.z; }   // Adaptive: one sample, accumulated later
        else {
            sum.x+=c.x; sum.y+=c.y; sum.z+=c.z; sum.w+=1.f;
            sq.x+=c.x*c.x; sq.y+=c.y*c.y; sq.z+=c.z*c.z; sq.w+=1.f;
        }
        if(aov.valid) {
            alb.x+=aov.albedo.x; alb.y+=aov.albedo.y; alb.z+=aov.albedo.z;
            nor.x+=aov.normal.x; nor.y+=aov.normal.y; nor.z+=aov.normal.z;
            if(!firstValid) { firstPoint=aov.position; firstValid=true; firstDx=fx; firstDy=fy; }
        }
        if(off.specular) {   // (sky: no surface; Ray Reconstruction's sky guides, as the real-time pass writes them: roughness 1)
            F4& spe=off.specular[at];
            spe.x+=aov.specular.x; spe.y+=aov.specular.y; spe.z+=aov.specular.z; spe.w+=aov.valid?aov.roughness:1.f;
        }
        alb.w+=1.f; nor.w+=1.f;
    }
    off.sum[at]=sum; off.sumSq[at]=sq; off.albedo[at]=alb; off.normal[at]=nor;
    if(off.motion && off.pass==0) {
        // Cinema: where the first surface of this pixel was in the previous frame (OptiX flow input); a pixel that sees
        // the sky: where its direction was (the sky moves with the camera's rotation).
        float px=0.f, py=0.f; bool ok=false;
        const V firstDir=rayDirection(params.camera,x+.5f+firstDx,y+.5f+firstDy);
        // The surface's virtual position: on the sample's camera ray at the surface's distance (primary surface
        // replacement, as the real-time guides): the surface itself where it is seen directly; behind water or glass the
        // AOV surface lies off the ray (refraction), and its own reprojection put that offset into the motion (the
        // pool's flow was off by tens of pixels and Ray Reconstruction rejected or smeared its history there).
        if(firstValid) firstPoint=cameraOrigin()+firstDir*sqrtf(dot3(firstPoint-cameraOrigin(),firstPoint-cameraOrigin()));
        {
            const float* c=off.prevCamera;
            V rel=firstValid?firstPoint-read3(c):firstDir;
            float z=dot3(rel,read3(c+3));
            if(z>1e-4f) {
                px=(.5f+.5f*dot3(rel,read3(c+6))/(z*c[12]*c[13]))*params.width;
                py=(.5f+.5f*dot3(rel,read3(c+9))/(z*c[12]))*params.height;
                ok=true;
            }
        }
        // Stored relative to the pixel centre: the consumers take flow = (x + .5) - motion, which is then exactly the
        // motion of that sample's surface point (it lies up to the filter radius, 1.5 px, off the centre: the flow of a
        // 2x upscaling temporal denoiser was off by up to 3 output pixels).
        // z: view depth of that surface (distance along the camera axis, blocks; 0 = none, the sky): the depth buffer of
        // shader packs' post-processing of offline renders (ShaderPost.processImage). Like the albedo and normal AOVs it
        // is the first surface that is not a clear window or water.
        const float viewDepth=firstValid?fmaxf(0.f,dot3(firstPoint-cameraOrigin(),read3(params.camera+3))):0.f;
        off.motion[at]=F4{ok?px-firstDx:0.f,ok?py-firstDy:0.f,viewDepth,ok?1.f:0.f};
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
// Tile-local Adaptive: the mode of the 16x16 tile holding a pixel in this iteration (1 when no tile map is set).
constexpr int ADAPT_TILE=16;
SG int tileOfPixel(int x,int y) { return (y/ADAPT_TILE)*BI.tilesX+x/ADAPT_TILE; }
SG int pixelMode(int x,int y) { return BI.tileMode?int(BI.tileMode[tileOfPixel(x,y)]):1; }
// Light-tracing splats reach a pixel only where the pixel's technique set contains light tracing (bidirectional tiles):
// for a path ending in a path-traced pixel the light-tracing weight is 0 and that pixel's own BSDF / light-sampling
// weights sum to 1 without it, so every (path, pixel) pair keeps a partition of unity.
SG void addFiltered(F4* img,float x,float y,V c) {
    bidir::filteredSplat(x,y,params.width,params.height,[&](int i,int j,float w) { if (pixelMode(i,j)==1) addImage(img,float(i),float(j),c*w); });
}
struct ImageSplats { void splat(const bidir::Splat& s) { addFiltered(BI.image,s.x,s.y,finite3(s.rgb)); } };
// One wavelength packet per iteration (shared by its light and camera paths, so connections and merges see one
// spectrum). Successive iterations follow a randomly shifted golden-ratio sequence: each packet is still uniformly
// distributed (unbiased), but the packets of consecutive iterations stratify the spectrum instead of clustering
// (independent packets gave the whole image a per-iteration colour cast that averaged out only as 1/sqrt(n)).
SG Wavelengths iterationWavelengths() {
    const unsigned g=hash32(BI.seed^0x51ed270bu)+unsigned(BI.iteration)*2654435769u;
    return sampleWavelengths(float(g>>8)*(1.f/16777216.f));
}

// BPT: one light subpath (a reservoir of 16 connectable vertices) and one camera subpath per pixel; splats go to the image.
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
    own.salt=rng.seed();
    ImageSplats splats;
    bidir::PairSink<bidir::LocalVertices<bidir::LOCAL_VERTICES>,ImageSplats> sink{&own,&splats};
    bidir::lightSubpath(OptixTracer{},L,cam,rng,w,cfg,sink);
    bidir::NoMerger nm;
    const bidir::PixelPos pp=bidir::pixelSample(rng,x,y);
    const V c=bidir::cameraSubpath(OptixTracer{},L,cam,rng,w,pp.x,pp.y,cfg,own,nm);
    addImage(BI.image,float(x),float(y),finite3(c));
    if (own.subsampled() && BI.overflow) atomicAdd(BI.overflow+0,unsigned(own.subsampled()));
}

// Adaptive statistics (CS_* in shared.h): luminance-weighted square sum_c Y_c c_c^2, and one iteration estimate added
SG float lumSq(V c) { return .2126f*c.x*c.x+.7152f*c.y*c.y+.0722f*c.z*c.z; }
SG void candAdd(float* m,V c) { m[CS_R]+=c.x; m[CS_G]+=c.y; m[CS_B]+=c.z; m[CS_Q]+=lumSq(c); m[CS_N]+=1.f; m[CS_MAX]=fmaxf(m[CS_MAX],fabsf(luminance(c))); }
// Iteration image -> accumulation (one sample per pixel: camera paths + every splat of the iteration).
// Path-traced tiles of the tile-local Adaptive add their samples themselves (__raygen__tilePT); idle tiles take none.
extern "C" __global__ void __raygen__accumulate() {
    const uint3 id=optixGetLaunchIndex();
    const int at=int(id.y)*params.width+int(id.x);
    F4& img=BI.image[at];
    V c=finite3(vec(img.x,img.y,img.z));
    img=F4{0.f,0.f,0.f,0.f};
    if (pixelMode(int(id.x),int(id.y))!=1) return;
    // the non-strict radiance clamp (biased; it was applied to path-traced samples only)
    if (BI.clampRadiance>0.f && !BI.strict) { const float m=maximum(c); if (m>BI.clampRadiance) c=c*(BI.clampRadiance/m); }
    if (!BI.measureOnly) {
        F4& s=BI.sum[at]; s.x+=c.x; s.y+=c.y; s.z+=c.z; s.w+=1.f;
        F4& q=BI.sumSq[at]; q.x+=c.x*c.x; q.y+=c.y*c.y; q.z+=c.z*c.z; q.w+=1.f;
    }
    if (BI.candStats) {                             // Adaptive: moments (and largest sample) of the bidirectional samples
        const float l=luminance(c);
        candAdd(BI.candStats+CAND_STRIDE*(size_t(params.width*params.height)+size_t(at)),c);
        if (BI.tileMoments) { float* t=BI.tileMoments+ADAPT_MOMENTS*(2*size_t(tileOfPixel(int(id.x),int(id.y)))+1); atomicAdd(t,l); atomicAdd(t+1,1.f); }
    }
}
// Adaptive: per tile and mode, this iteration's tile mean -> the moments of the per-iteration tile means (one thread per
// tile, after every iteration). Pixels of a tile share the iteration's wavelengths, photons and splats, so their errors
// are correlated: the standard error of a tile mean has to come from its spread over iterations, not from per-pixel
// variances added up as if independent.
extern "C" __global__ void __raygen__tileFold() {
    const int tile=int(optixGetLaunchIndex().x);
    if (tile>=BI.tilesX*BI.tilesY || !BI.tileMoments) return;
    for (int c=0;c<2;++c) {
        float* t=BI.tileMoments+ADAPT_MOMENTS*(2*size_t(tile)+c);
        if (!(t[1]>0.f)) continue;
        const float m=t[0]/t[1];
        t[2]+=m; t[3]+=m*m; t[4]+=1.f; t[0]=0.f; t[1]=0.f;
    }
}

// Adaptive: guide tables from the training sums (one thread per slot), between iterations.
extern "C" __global__ void __raygen__guideBuild() {
    const unsigned s=unsigned(BI.tileX)+optixGetLaunchIndex().x;
    if (s>BI.guideMask || BI.guideKeys[s]==0u) return;
    // radiance guide: photons (mean flux per bin) and path-traced estimates (square root of the second moment per bin:
    // variance-aware), each normalised, weighted by their record counts
    const float* ph=BI.guideAccC+size_t(s)*GUIDE_STRIDE; const float* pt2=BI.guideAccP+size_t(s)*GUIDE_STRIDE;
    const float* im=BI.guideAccL+size_t(s)*GUIDE_STRIDE;
    float pt[GUIDE_BINS];
    for (int b=0;b<GUIDE_BINS;++b) pt[b]=pt2[b]>0.f && isfinite(pt2[b])?(BI.guideSecondMoment?sqrtf(pt2[b]):pt2[b]):0.f;
    float tPh=0.f, tPt=0.f, tIm=0.f;
    for (int b=0;b<GUIDE_BINS;++b) { tPh+=ph[b]; tPt+=pt[b]; tIm+=im[b]; }
    const float size=BI.guideAccC[size_t(s)*GUIDE_STRIDE+65];
    const float imp=tIm+im[65];                     // importons + first camera vertices (importance totals only)
    BI.guideImp[s]=size>0.f && isfinite(imp)?imp/(size*size):0.f;           // importance per cell area
    const float nPh=tPh>0.f && isfinite(tPh)?ph[64]:0.f, nPt=tPt>0.f && isfinite(tPt)?pt2[64]:0.f;
    if (nPh+nPt>=GUIDE_MIN_RECORDS) {
        float* p=BI.guideProbC+size_t(s)*GUIDE_BINS;
        const float wPh=nPh>0.f?nPh/((nPh+nPt)*tPh):0.f, wPt=nPt>0.f?nPt/((nPh+nPt)*tPt):0.f;
        for (int b=0;b<GUIDE_BINS;++b) p[b]=(1.f-GUIDE_FLOOR)*(ph[b]*wPh+pt[b]*wPt)+GUIDE_FLOOR/GUIDE_BINS;
        BI.guideAlphaC[s]=.5f;
    }
    if (im[64]>=GUIDE_MIN_RECORDS && tIm>0.f && isfinite(tIm)) {
        float* p=BI.guideProbL+size_t(s)*GUIDE_BINS;
        for (int b=0;b<GUIDE_BINS;++b) p[b]=(1.f-GUIDE_FLOOR)*im[b]/tIm+GUIDE_FLOOR/GUIDE_BINS;
        BI.guideAlphaL[s]=.5f;
    }
}

// ---- VCM / PPM: light pass (all light vertices of the iteration stored, chained per path and per grid cell)
SG unsigned cellHash(int x,int y,int z,int lane=0) { return (unsigned(x*73856093)^unsigned(y*19349663)^unsigned(z*83492791)^unsigned(lane)*0x9e3779b1u)&BI.gridMask; }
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
        if (i>=BI.vertexCapacity) { if (BI.overflow) atomicAdd(BI.overflow+1,1u); return; }
        static_cast<bidir::Vertex*>(BI.vertices)[i]=v;
        BI.pathNext[i]=head; head=i;
        if (v.mergeable && BI.bidirMode!=0 && BI.bidirMode!=3 && BI.bidirMode!=4) {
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
                if (dot3(d,d)>cfg.radius2) continue;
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
// Film positions for the reconnection (recon.cuh): the pixels whose filter covers (x, y) and the normalised filter value
// there (the density pixelSample draws camera rays with); unlike filteredSplat nothing is clamped onto the border.
template<class F> SG void reconFilm(float x,float y,F&& add) {
    const float R=BI.filterRadius;
    if (!(R>.5f)) {
        const int i=int(floorf(x-BI.filmShift[0])), j=int(floorf(y-BI.filmShift[1]));
        if (i>=0 && j>=0 && i<params.width && j<params.height) add(i,j,1.f);
        return;
    }
    bidir::filteredSplat(x,y,params.width,params.height,add);
}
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
    bool recon=false;                    // camera-chain wavelength reconnection (recon.cuh)
    ReconMem* mem=nullptr;               // its per-sample state (memory, not registers: see ReconMem)
    mutable int recOn=0;                 // the sample produced reconnected lanes to splat
    bool reconnect() const { return RC && recon; }
    // film sampling density of this iteration's path-traced pixels at a film point: their samples per pixel x the
    // normalised pixel filter (the camera-ray density every hero choice of the reconnection is weighted with)
    float filmDensity(float px,float py) const {
        float q=0.f;
        reconFilm(px,py,[&](int i,int j,float wgt) { if (reconPixel(i,j)) q+=wgt*tileSamples(i,j); });
        return q;
    }
    // everything the photon estimators added to this sample (Adaptive: the part of the iteration variance that more light
    // paths per pass reduce, adaptiveDecide's light-path count). RGB: the statistics weigh each channel's variance by its
    // luminance weight (a luminance-only photon variance under-counted coloured caustics against the colour-aware rest:
    // the aquarium got half the light paths)
    mutable float photonR=0.f, photonG=0.f, photonB=0.f;
    void note(V c) const { photonR+=c.x; photonG+=c.y; photonB+=c.z; }
    bool fixedWavelengths() const { return active; }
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
        const int bx=int(floorf((p.x-BI.gridLo[0])*s-.5f)), by=int(floorf((p.y-BI.gridLo[1])*s-.5f)), bz=int(floorf((p.z-BI.gridLo[2])*s-.5f));
        for (int dz=0;dz<2;++dz) for (int dy=0;dy<2;++dy) for (int dx=0;dx<2;++dx) {
            const int cx=bx+dx, cy=by+dy, cz=bz+dz;
            for (int lane=0;lane<=NW;++lane) if (laneMeets(camLane,lane))
            for (unsigned i=head[cellHash(cx,cy,cz,lane)]; i!=0xffffffffu && i<count; i=next[i]) {
                const bidir::Vertex& lv=vs[i];
                const int vx=int(floorf((lv.p.x-BI.gridLo[0])*s)), vy=int(floorf((lv.p.y-BI.gridLo[1])*s)), vz=int(floorf((lv.p.z-BI.gridLo[2])*s));
                if (vx!=cx || vy!=cy || vz!=cz) continue;
                const V d=lv.p-p;
                if (dot3(d,d)>r2) continue;
                if (OFF.maxDepth>0 && depth+1+lv.len>OFF.maxDepth+1) continue;
                float wgt=1.f;
                if (!lv.caustic && (OFF.ptcOff&2)) continue;          // diagnostics: those paths back to the path tracer
                if (!lv.caustic && !alone) {                        // once scattered in a medium: MIS with connect()
                    const float R=mis2/fmaxf(lv.dVCM,1e-30f);         // 1/dVCM = area pdf from the medium vertex
                    wgt=R/(1.f+R);
                }
                const V wl=lv.sc.wo;
                const SpecEval e=lw?evalLanes(v,*lw,wl,sw,lane?1u<<(lane-1):0xfu):evalScatterSpectral(v,wl,sw);   // a band photon: its lane only
                if (spMax(e.value)<=0.f) continue;
                const float c=fabsf(dot3(v.bsdf.ng,wl));
                if (c<1e-5f) continue;
                const SP f=e.value*(wgt/c)*lv.beta;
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
        const float rad=radiusAt(foot), mis2=PI*rad*rad*float(nc)/float(M);   // the merging partner's radius here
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
    // Camera beam x photon point. Each collision already includes sigma_s. Integrate
    // the whole visible segment using transmittance, without dividing by sigma_s
    // or sampling a second collision. The disk is perpendicular to the camera ray.
    V beam(V o,V d,float end,const SP& beta,const MediumSpec& ms,unsigned seed) const {
        if (!(end>0.f) || !mediumCount()) return gray(0.f);
        const auto* vs=static_cast<const bidir::Vertex*>(BI.vertices);
        const unsigned count=min(*BI.vertexCount,BI.vertexCapacity);
        const float R=BI.mediumRadius, r2=.75f*R*R, scale=1.f/BI.mediumCell;
        // Each cylinder (height <= R, radius sqrt(3)/2 R) fits inside the
        // midpoint's radius-R sphere, hence in the eight neighbouring buckets.
        // Systematic sampling caps long rays at four queries. Each half-open
        // slice has inclusion probability queries/slices, independent of photons.
        const int slices=max(1,int(ceilf(end/R))), queries=min(4,slices);
        const float stride=float(slices)/float(queries), step=end/float(slices);
        const float u=random01(seed);
        SP sum=sp(0.f), hero=sp(0.f);
        for (int j=0;j<queries;++j) {
            const int m=queries==slices?j:min(slices-1,int((float(j)+u)*stride));
            const V p=o+d*((float(m)+.5f)*step);
            const int bx=int(floorf((p.x-BI.gridLo[0])*scale-.5f)), by=int(floorf((p.y-BI.gridLo[1])*scale-.5f)), bz=int(floorf((p.z-BI.gridLo[2])*scale-.5f));
            for (int cell=0;cell<8;++cell) {
                const int x=bx+(cell&1), y=by+((cell>>1)&1), z=bz+(cell>>2);
                for (unsigned i=BI.mediumHead[cellHash(x,y,z)]; i<count; i=BI.causticNext[i]) {
                    const bidir::Vertex& v=vs[i];
                    const V q=v.p-o;
                    const float t=dot3(q,d);
                    if (t<0.f || t>=end || min(slices-1,int(t/step))!=m) continue;
                    const V off=q-d*t;
                    if (dot3(off,off)>r2) continue;
                    // A hash match alone is insufficient, especially on small maps.
                    if (int(floorf((v.p.x-BI.gridLo[0])*scale))!=x || int(floorf((v.p.y-BI.gridLo[1])*scale))!=y ||
                        int(floorf((v.p.z-BI.gridLo[2])*scale))!=z) continue;
                    const float phase=henyeyGreenstein(dot3(d,v.sc.wo),ms.g);
                    SP f;
                    for (int l=0;l<NW;++l) f.v[l]=v.beta.v[l]*phase*expf(-t*(ms.sigmaA.v[l]+ms.sigmaS.v[l]));
                    if (v.single) hero=hero+bidir::heroOnly(f); else sum=sum+f;
                }
            }
        }
        const float norm=stride/(PI*r2*float(BI.lightPaths));
        V rgb=bidir::toRgb(beta*sum*norm,w);
        if (spMax(hero)>0.f) rgb=rgb+bidir::toRgb(beta*hero*norm,bidir::combined(w,true));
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
        const int camLane=singleWavelength(sw)?1:laneOf(beta);
        SP sum=sp(0.f), sumHero=sp(0.f);
        const int bx=int(floorf((p.x-BI.gridLo[0])*s-.5f)), by=int(floorf((p.y-BI.gridLo[1])*s-.5f)), bz=int(floorf((p.z-BI.gridLo[2])*s-.5f));
        for (int dz=0;dz<2;++dz) for (int dy=0;dy<2;++dy) for (int dx=0;dx<2;++dx) {
            const int cx=bx+dx, cy=by+dy, cz=bz+dz;
            for (unsigned i=BI.mediumHead[cellHash(cx,cy,cz)]; i!=0xffffffffu && i<count; i=BI.causticNext[i]) {
                const bidir::Vertex& lv=vs[i];
                const int lane=lv.band;
                if (!laneMeets(camLane,lane)) continue;
                if (int(floorf((lv.p.x-BI.gridLo[0])*s))!=cx || int(floorf((lv.p.y-BI.gridLo[1])*s))!=cy || int(floorf((lv.p.z-BI.gridLo[2])*s))!=cz) continue;
                const V d=lv.p-p;
                if (dot3(d,d)>R2) continue;
                const SpecEval e=lw?evalLanes(v,*lw,lv.sc.wo,sw,lane?1u<<(lane-1):0xfu):evalScatterSpectral(v,lv.sc.wo,sw);   // phase between the path and the photon
                if (spMax(e.value)<=0.f) continue;
                const SP f=e.value*lv.beta;
                if (lv.single) sumHero=sumHero+bidir::heroOnly(f); else sum=sum+f;
            }
        }
        const MediumSpec ms=mediumSpectral(media.current,sw);
        SP inv; for (int k=0;k<NW;++k) inv.v[k]=ms.sigmaS.v[k]>1e-12f?1.f/ms.sigmaS.v[k]:0.f;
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
}SG void vcmCameraPixel(int x,int y);
extern "C" __global__ void __raygen__vcmCamera() {
    const uint3 id=optixGetLaunchIndex();
    const int x=BI.tileX+int(id.x), y=BI.tileY+int(id.y);
    if (x>=params.width || y>=params.height) return;
    vcmCameraPixel(x,y);
}
// ---- tile-local Adaptive: launches over a list of 16x16 tiles (x, y within the tile, z = list index)
SG bool tilePixel(int& x,int& y,int& tile) {
    const uint3 id=optixGetLaunchIndex();
    tile=int(BI.tileList[id.z]);
    x=(tile%BI.tilesX)*ADAPT_TILE+int(id.x); y=(tile/BI.tilesX)*ADAPT_TILE+int(id.y);
    return x<params.width && y<params.height;
}
extern "C" __global__ void __raygen__tileBidir() {
    int x,y,tile;
    if (tilePixel(x,y,tile)) vcmCameraPixel(x,y);
}
// Reconnected lanes of one sample (recon.cuh): each lane's contribution spread over the path-traced pixels whose filter
// covers its film point, with the normalised filter value (its weight already holds 1 / film density). Even and odd
// sample indices splat into separate images (img = reconImage + parity x pixels): the fold compares the two halves.
SG void reconSplat(const ReconMem& r,F4* img) {
#pragma unroll
    for (int m=0;m<NW;++m) {
        if (r.acc.v[m]==0.f) continue;
        const V c=finite3(laneRgb(r.acc.v[m],r.l[m]));
        reconFilm(r.px[m],r.py[m],[&](int i,int j,float wgt) { if (reconPixel(i,j)) addImage(img,float(i),float(j),c*wgt); });
    }
}
// After the path-traced tiles of an iteration: the reconnection splats join each path-traced pixel's iteration estimate
// (its own k-sample mean, reconOwn) - the image sums, and the Adaptive statistics of that estimate (luminance moments,
// largest value, tile mean, within-iteration variance). One thread per pixel.
// Within-iteration variance with splats: a pixel's estimate averages the lanes of every nearby sample whose film point
// its filter covers, so the spread of its own k samples (each with its whole splat total) overstated what more samples
// leave (the coast: within > 2 x the whole iteration variance at k = 2, the shared part came out ~0 and k went to 3-5
// although k = 1 was better). Here the even and odd samples form two half-estimates E, O (own parts + their splat
// images, each scaled to the full density): Var(E - O) = V_e (1/ke + 1/ko) with V_e the per-sample variance of the
// estimate as reconstructed, one degree of freedom per iteration.
extern "C" __global__ void __raygen__reconFold() {
    const uint3 id=optixGetLaunchIndex();
    const int x=int(id.x), y=int(id.y);
    if (x>=params.width || y>=params.height) return;
    const int at=y*params.width+x, pixels=params.width*params.height;
    F4& re=BI.reconImage[at]; F4& ro=BI.reconImage[size_t(at)+size_t(pixels)]; F4& o=BI.reconOwn[at];
    const V se=finite3(vec(re.x,re.y,re.z)), so=finite3(vec(ro.x,ro.y,ro.z)), own=vec(o.x,o.y,o.z);
    re=F4{0.f,0.f,0.f,0.f}; ro=F4{0.f,0.f,0.f,0.f}; o=F4{0.f,0.f,0.f,0.f};
    if (!reconPixel(x,y)) return;          // (plain path-traced tiles completed their statistics themselves)
    const V s=se+so, est=own+s;
    const bool any=s.x!=0.f || s.y!=0.f || s.z!=0.f;
    if (any && !BI.measureOnly) {
        F4& a=BI.sum[at]; a.x+=s.x; a.y+=s.y; a.z+=s.z;
        F4& q=BI.sumSq[at]; q.x+=est.x*est.x-own.x*own.x; q.y+=est.y*est.y-own.y*own.y; q.z+=est.z*est.z-own.z*own.z;
    }
    if (BI.candStats) {
        float* m=BI.candStats+CAND_STRIDE*size_t(at);
        if (any) {                                      // tilePT entered the own part: complete it to the estimate
            m[CS_R]+=s.x; m[CS_G]+=s.y; m[CS_B]+=s.z; m[CS_Q]+=lumSq(est)-lumSq(own); m[CS_MAX]=fmaxf(m[CS_MAX],fabsf(luminance(est)));
            if (BI.tileMoments) atomicAdd(BI.tileMoments+ADAPT_MOMENTS*(2*size_t(tileOfPixel(x,y))),luminance(s));
        }
        const int k=int(tileSamples(x,y));
        if (k>=2) {
            const F4 he=BI.ptScratch[4*size_t(at)+1], ho=BI.ptScratch[4*size_t(at)+2];   // own sums of the even / odd samples
            const float ke=float((k+1)/2), ko=float(k/2);
            const V E=vec(he.x,he.y,he.z)*(1.f/ke)+se*(float(k)/ke), O=vec(ho.x,ho.y,ho.z)*(1.f/ko)+so*(float(k)/ko);
            m[CS_W]+=lumSq(E-O)/(1.f/ke+1.f/ko); m[CS_DOF]+=1.f;
        }
    }
}
// Path-traced tile: k guided samples per pixel (k from the tile's allocation). Their MEAN is the pixel's estimate of
// this iteration, added to the image sums as one sample (one thread per pixel, nothing else writes these pixels in
// this iteration): every pixel then gets exactly one estimate per image iteration, whatever its tile's mode and k, and
// the image is the plain average of conditionally unbiased iteration estimates - unbiased for a fixed number of
// iterations although modes, k and guides are chosen from earlier iterations' samples (averaging all samples instead
// let samples already in the sum change the later sample counts: E[sum/n] != mean, e.g. Bernoulli(.5) + 1 or 4 more
// samples depending on the first gives .425). The k samples share the iteration's wavelengths, photons and splats; the
// spread of iteration estimates (sumSq) includes that, the noise statistics stay honest.
// One launch per sample index j = BI.ptSample over the tiles with k > j (host: tiles sorted by k), ONE sample per thread:
// running sums in ptScratch (4 per pixel, below), finished by the launch of the pixel's last sample. (All k samples in one thread's loop let threads race into their next sample
// while others were still deep in the previous one: per-sample cost x1.5-2 with the reconnection.)
template<bool RC> SG void tilePT() {
    int x,y,tile;
    if (!tilePixel(x,y,tile)) return;
    const int at=y*params.width+x, k=min(ADAPT_MAX_K,max(1,int(BI.tileK[tile]))), j=BI.ptSample;
    if (j>=k) return;
    PtCausticsT<RC> cm;
    cm.active=BI.ptCaustics!=0 && BI.causticHead!=nullptr;
    cm.rel=BI.tileRel?BI.tileRel[tile]:1.f;
    cm.k=float(k);
    cm.recon=RC && BI.reconnect!=0 && BI.reconImage!=nullptr;
    cm.recOn=0;
    // the reconnection state in local memory: indexed at run time, the compiler cannot keep it in registers
    ReconMem store[2];
    if (RC) cm.mem=&store[BI.iteration<0?1:0];
    if (cm.active) cm.w=iterationWavelengths();
    // this iteration's light-tracing splats for the pixel (pure caustic medium photons seen straight by the camera):
    // one estimate per iteration, added to each of the k samples (their mean = PT mean + splats)
    const V traced=cm.active?finite3(vec(BI.image[at].x,BI.image[at].y,BI.image[at].z)):gray(0.f);
    unsigned seed=hash32(unsigned(at)*0x9e3779b9u^hash32(BI.seed*0x85ebca6bu+unsigned(BI.iteration)*0x2c1b3c6du+unsigned(j)*0x297a2d39u));
    const bidir::PixelPos pp=[&]{ SeedRng sr{seed}; return bidir::pixelSample(sr,x,y); }();
    const V dir=rayDirection(params.camera,pp.x,pp.y);
    const Media medium={cameraMediumOf(),0u};
    V c=finite3(offlineSample(OptixTracer{},cameraOrigin(),dir,medium,seed,nullptr,&cm))+traced;
    // reconnected lanes: visibility, then at their own film points. For the statistics the sample counts as its own
    // part plus its splats' total x the hero's film density (each splat carries 1 / film density ~ 1 / k): the
    // per-sample value whose spread more samples per iteration reduce (the own part alone is ~0 behind water)
    float lanesL=0.f;
    if (RC && cm.recOn) {
        reconValidate(OptixTracer{},*cm.mem,cameraOrigin());
        if (!(BI.reconnect&32)) reconSplat(*cm.mem,BI.reconImage+size_t(j&1)*size_t(params.width*params.height));
        V lt=gray(0.f);
        #pragma unroll
        for (int q=0;q<NW;++q) if (cm.mem->acc.v[q]!=0.f) lt=lt+laneRgb(cm.mem->acc.v[q],cm.mem->l[q]);
        lanesL=cm.mem->qHero*luminance(finite3(lt));
        cm.recOn=0;
        if (BI.reconTileCount) atomicAdd(BI.reconTileCount+tile,1u);
    }
    if (BI.clampRadiance>0.f && !BI.strict) { const float m=maximum(c); if (m>BI.clampRadiance) c=c*(BI.clampRadiance/m); }
    const float l=luminance(c)+lanesL;
    // running sums (4 per pixel): [0] samples; [1] / [2] without reconnection: the first sample (+ largest |l|) / sums of
    // the deviations d from it and of their luminance-weighted squares (no cancellation); with it: the even / odd
    // samples' own parts (reconFold forms the two half-estimates); [3] the photon estimators' parts (RGB)
    F4* run=BI.ptScratch+4*size_t(at);
    const F4 zero{0.f,0.f,0.f,0.f};
    F4 a=j==0?zero:run[0], b=j==0?zero:run[1], e=j==0?zero:run[2], ph=j==0?zero:run[3];
    a.x+=c.x; a.y+=c.y; a.z+=c.z;
    ph.x+=cm.photonR; ph.y+=cm.photonG; ph.z+=cm.photonB;
    b.w=fmaxf(b.w,fabsf(l));
    if (RC) { F4& h=(j&1)?e:b; h.x+=c.x; h.y+=c.y; h.z+=c.z; }
    else {
        if (j==0) { b.x=c.x; b.y=c.y; b.z=c.z; }
        const V d=c-vec(b.x,b.y,b.z);
        e.x+=d.x; e.y+=d.y; e.z+=d.z; e.w+=lumSq(d);
    }
    if (j+1<k) { run[0]=a; run[1]=b; run[2]=e; run[3]=ph; return; }
    // the pixel's last sample: its iteration estimate = the mean of the k samples
    const V mean=vec(a.x,a.y,a.z)*(1.f/float(k));
    if (RC) { BI.reconOwn[at]=F4{mean.x,mean.y,mean.z,1.f}; run[1]=b; run[2]=e; }
    if (!BI.measureOnly) {
        F4& s=BI.sum[at]; s.x+=mean.x; s.y+=mean.y; s.z+=mean.z; s.w+=1.f;
        F4& q=BI.sumSq[at]; q.x+=mean.x*mean.x; q.y+=mean.y*mean.y; q.z+=mean.z*mean.z; q.w+=1.f;
    }
    if (BI.candStats) {
        // iteration estimate (moments), largest single sample, and the spread of the k samples around their mean
        // (within-iteration variance: the part of the error more samples per iteration reduce)
        const float lm=luminance(mean);
        float* m=BI.candStats+CAND_STRIDE*size_t(at);
        candAdd(m,mean); m[CS_MAX]=fmaxf(m[CS_MAX],b.w);
        // sum over the samples of sum_c Y_c (c - their mean)^2 (with RC: reconFold, from the two half-estimates)
        if (!RC) { m[CS_W]+=fmaxf(0.f,e.w-lumSq(vec(e.x,e.y,e.z))*(1.f/float(k))); m[CS_DOF]+=float(k-1); }
        if (BI.tileMoments) { float* t=BI.tileMoments+ADAPT_MOMENTS*(2*size_t(tile)); atomicAdd(t,lm); atomicAdd(t+1,1.f); }
        // the photon estimators' part of this iteration estimate, with the light paths N it was made with: its variance
        // ~ A / N (moments of P weighted by N: E[N (P - mean)^2] = A whatever N each iteration used)
        if (BI.photonStats && cm.active) {
            const V P=finite3(vec(ph.x,ph.y,ph.z)*(1.f/float(k))+traced);
            const float N=float(BI.lightPaths)*(1.f/65536.f);   // N in units of 65536
            float* ps=BI.photonStats+PHOTON_STATS*size_t(at);
            ps[0]+=P.x; ps[1]+=P.y; ps[2]+=P.z; ps[3]+=N*lumSq(P); ps[4]+=N*P.x; ps[5]+=N*P.y; ps[6]+=N*P.z; ps[7]+=N; ps[8]+=1.f;
        }
    }
}
extern "C" __global__ void __raygen__tilePT() { tilePT<false>(); }
extern "C" __global__ void __raygen__tilePTRecon() { tilePT<true>(); }
// Per tile, for each mode: the mean squared error of ONE sample around the per-pixel reference (the two modes' means
// with equal weight, so the mode with more samples does not define the truth), relative to (mean^2 + (5% of the tile's
// mean)^2), averaged over the tile; plus each mode's tile mean and its squared standard error. Both modes estimate the
// same image, so their means must agree within the errors: a mode significantly darker is missing rare large
// contributions (heavy tails: its sample variance cannot be trusted) - the host disqualifies it (adaptiveDecide).
// Per tile (ADAPT_STATS floats): [0] / [1] the relative MSE of ONE iteration estimate of each mode (PT: the mean of its
// k samples), summed over the tile's pixels; [2] / [3] iterations measured per pixel; [4] tile brightness; [5] / [6]
// tile means and [7] / [8] their squared standard errors from the spread of per-iteration tile means (correlations
// between the pixels included); [9] / [10] dominance of the largest sample; [11] caustic share of the bidirectional
// light; [12] the path tracer's within-iteration relative variance PER SAMPLE (summed over pixels: the part of [0]
// that more samples per iteration reduce); [13] path-traced samples per pixel; [14] pixels.
extern "C" __global__ void __raygen__tileStats() {
    const int tile=int(optixGetLaunchIndex().x);
    if (tile>=BI.tilesX*BI.tilesY) return;
    const int x0=(tile%BI.tilesX)*ADAPT_TILE, y0=(tile/BI.tilesX)*ADAPT_TILE, pixels=params.width*params.height;
    double mean[2]={0,0}, dom[2]={0,0}, caustic=0, bdLight=0; int count=0, domN[2]={0,0};
    const double Y[3]={.2126,.7152,.0722};
    auto lumOf=[&](const float* m) { return Y[0]*m[CS_R]+Y[1]*m[CS_G]+Y[2]*m[CS_B]; };
    for (int y=y0;y<min(params.height,y0+ADAPT_TILE);++y) for (int x=x0;x<min(params.width,x0+ADAPT_TILE);++x) {
        const float* m[2]={BI.candStats+CAND_STRIDE*size_t(y*params.width+x),BI.candStats+CAND_STRIDE*(size_t(pixels)+size_t(y*params.width+x))};
        for (int c=0;c<2;++c) {
            const double n=m[c][CS_N];
            if (n>=4. && m[c][CS_Q]>0.f) { dom[c]+=double(m[c][CS_MAX])*m[c][CS_MAX]/m[c][CS_Q]; ++domN[c]; }
            if (c==1) { caustic+=m[1][CS_W]; bdLight+=fmax(0.,lumOf(m[1])); }
            if (n>0.) mean[c]+=lumOf(m[c])/n;
        }
        ++count;
    }
    const double P=fmax(1.,double(count));
    for (int c=0;c<2;++c) mean[c]/=P;
    const double tileMean=.5*(mean[0]+mean[1]);
    const double floor2=(.05*tileMean)*(.05*tileMean)+1e-12;
    double rel[2]={0,0}, n[2]={0,0}, within=0, samples=0, photonA=0;
    for (int y=y0;y<min(params.height,y0+ADAPT_TILE);++y) for (int x=x0;x<min(params.width,x0+ADAPT_TILE);++x) {
        const float* m[2]={BI.candStats+CAND_STRIDE*size_t(y*params.width+x),BI.candStats+CAND_STRIDE*(size_t(pixels)+size_t(y*params.width+x))};
        // reference per channel: the two modes' means with equal weight
        double ref[3]={0,0,0}; int modes=0;
        for (int c=0;c<2;++c) if (m[c][CS_N]>0.f) { for (int ch=0;ch<3;++ch) ref[ch]+=m[c][CS_R+ch]/m[c][CS_N]; ++modes; }
        if (!modes) continue;
        for (double& r : ref) r/=modes;
        const double refL=Y[0]*ref[0]+Y[1]*ref[1]+Y[2]*ref[2];
        const double scale=1./(refL*refL+floor2);
        for (int c=0;c<2;++c) {
            const double nc=m[c][CS_N];
            if (!(nc>0.)) continue;
            // sum_c Y_c E[(x_c - ref_c)^2] = E[sum_c Y_c x_c^2] - 2 sum_c Y_c ref_c E[x_c] + sum_c Y_c ref_c^2
            double mse=m[c][CS_Q]/nc;
            for (int ch=0;ch<3;++ch) mse+=Y[ch]*(ref[ch]*ref[ch]-2.*ref[ch]*m[c][CS_R+ch]/nc);
            rel[c]+=fmax(0.,mse)*scale; n[c]+=nc;
        }
        if (m[0][CS_DOF]>0.f) within+=double(m[0][CS_W])/m[0][CS_DOF]*scale;
        samples+=m[0][CS_N]+m[0][CS_DOF];
        if (BI.photonStats) {        // photon part: N x its per-iteration variance (relative), see __raygen__tilePT
            const float* ps=BI.photonStats+PHOTON_STATS*size_t(y*params.width+x);
            const double cnt=ps[8];
            if (cnt>1.) {
                // sum_c Y_c E[N (P_c - mu_c)^2] = E[N sum_c Y_c P_c^2] - 2 sum_c Y_c mu_c E[N P_c] + sum_c Y_c mu_c^2 E[N]
                double a=ps[3];
                for (int ch=0;ch<3;++ch) { const double mu=ps[ch]/cnt; a+=Y[ch]*(mu*mu*ps[7]-2.*mu*ps[4+ch]); }
                photonA+=fmax(0.,a/(cnt-1.))*scale;
            }
        }
    }
    // tile means and their standard errors from the per-iteration tile means (__raygen__tileFold)
    double tm[2]={mean[0],mean[1]}, se2[2]={0,0};
    if (BI.tileMoments) for (int c=0;c<2;++c) {
        const float* t=BI.tileMoments+ADAPT_MOMENTS*(2*size_t(tile)+c);
        const double k=t[4];
        if (!(k>0.)) continue;
        tm[c]=t[2]/k;
        if (k>1.) se2[c]=fmax(0.,(t[3]/k-tm[c]*tm[c]))/(k-1.);
    }
    float* out=BI.tileStats+ADAPT_STATS*size_t(tile);
    out[0]=float(rel[0]); out[1]=float(rel[1]); out[2]=float(n[0]/P); out[3]=float(n[1]/P); out[4]=float(tileMean);
    out[5]=float(tm[0]); out[6]=float(tm[1]); out[7]=float(se2[0]); out[8]=float(se2[1]);
    // dominance of the largest sample in the second moment (mean over pixels): light tails ~ a few / n, heavy tails -> 1
    out[9]=float(domN[0]?dom[0]/domN[0]:0.); out[10]=float(domN[1]?dom[1]/domN[1]:0.);
    out[11]=float(bdLight>0.?caustic/bdLight:0.);      // share of the bidirectional light merged from caustic photons
    out[12]=float(within); out[13]=float(samples/P); out[14]=float(count);
    out[15]=float(photonA);      // N (units of 65536 light paths) x the photon part's relative iteration variance, summed over pixels
}SG void vcmCameraPixel(int x,int y) {
    const int at=y*params.width+x;
    bidir::Camera cam; cam.init();
    const bidir::Lights L=gpuLights();
    bidir::Rng rng{hash32(BI.seed*0x632be5abu^unsigned(BI.iteration)*0x68e31da4u^unsigned(at)*0x27d4eb2fu)};
    const Wavelengths w=iterationWavelengths();
    bidir::Config cfg=vcmConfig();
    if (BI.tileRel && BI.tileMode) cfg.rel=BI.tileRel[tileOfPixel(x,y)];
    // connections: the light path with this pixel's index (one light path per camera path), as a reservoir
    bidir::LocalVertices<bidir::LOCAL_VERTICES> own;
    own.salt=rng.seed();
    if (cfg.useVC) {
        const bidir::Vertex* vs=static_cast<const bidir::Vertex*>(BI.vertices);
        const unsigned count=min(*BI.vertexCount,BI.vertexCapacity);
        for (unsigned i=BI.pathHead[at%BI.lightPaths]; i!=0xffffffffu && i<count; i=BI.pathNext[i]) own.vertex(vs[i]);
        if (own.subsampled() && BI.overflow) atomicAdd(BI.overflow+3,unsigned(own.subsampled()));
    }
    GridMerger merger;
    const bidir::PixelPos pp=bidir::pixelSample(rng,x,y);
    const V c=bidir::cameraSubpath(OptixTracer{},L,cam,rng,w,pp.x,pp.y,cfg,own,merger);
    addImage(BI.image,float(x),float(y),finite3(c));
    if (BI.candStats && BI.tileMode) BI.candStats[CAND_STRIDE*(size_t(params.width*params.height)+size_t(at))+CS_W]+=fmaxf(0.f,luminance(finite3(merger.caustic)));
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
    BI.sppmNow[at]=four(direct,0.f);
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
    // this iteration's own estimate per channel (noise statistics only)
    const V now=color3(BI.sppmNow[at])+flux*(tau.w>0.f?1.f/(float(BI.photons)*PI*tau.w):0.f);
    F4& i1=BI.sppmInst[at]; F4& i2=BI.sppmInst2[at];
    i1.x+=now.x; i1.y+=now.y; i1.z+=now.z; i2.x+=now.x*now.x; i2.y+=now.y*now.y; i2.z+=now.z*now.z;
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
    // Noise: variance of the mean of the per-iteration estimates, published as the moments the queue expects
    // (Q = n (mean^2 + (n-1) V) gives V back for the published mean).
    const float n=iters;
    auto moment=[&](float s1,float s2,float mean) {
        const float v=n>1.f?fmaxf(0.f,s2/n-(s1/n)*(s1/n))/(n-1.f):0.f;
        return n*(mean*mean+(n-1.f)*v);
    };
    BI.sumSq[at]=F4{moment(i1.x,i2.x,est.x),moment(i1.y,i2.y,est.y),moment(i1.z,i2.z,est.z),n};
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
        fc=bidir::mltTarget(bidir::mltEvaluate(OptixTracer{},L,cam,ps,cur));
        ps.accept();
        ps.rng.s=hash32(BI.seed*0x27d4eb2fu+unsigned(c));
    }
    bidir::SplatList<bidir::MLT_SPLATS> prop;
    for (int k=0;k<BI.mutations;++k) {
        const bool large=ps.rng.next()<BI.largeStep;
        ps.start(large);
        const float fp=bidir::mltTarget(bidir::mltEvaluate(OptixTracer{},L,cam,ps,prop));
        if ((prop.subsampled || prop.subsampledVertices) && BI.overflow) { atomicAdd(BI.overflow+2,unsigned(prop.subsampled)); atomicAdd(BI.overflow+0,unsigned(prop.subsampledVertices)); }
        if (large) { const float v=isfinite(fp)?fmaxf(fp,0.f):0.f; BI.mltLarge[3*c]+=v; BI.mltLarge[3*c+1]+=v*v; BI.mltLarge[3*c+2]+=1.f; }
        const float a=fc>0.f?fminf(1.f,fp/fc):1.f;
        if (fp>0.f) splatList(prop,a/fp,image);
        if (fc>0.f) splatList(cur,(1.f-a)/fc,image);
        if (ps.rng.next()<a) { fc=fp; cur=prop; ps.accept(); } else ps.reject();
    }
    BI.mltFc[c]=fc; BI.mltIter[c]=ps.iteration; BI.mltLastLarge[c]=ps.lastLarge; BI.mltRng[c]=ps.rng.s;
}
// Image = film area * b * splats / mutations; noise statistics from the independent chain groups (equal mutation
// counts) plus the relative variance of the shared normalisation b, published as the moments the queue expects.
extern "C" __global__ void __raygen__mltPublish() {
    const uint3 id=optixGetLaunchIndex();
    const int at=int(id.y)*params.width+int(id.x), pixels=params.width*params.height;
    if (!(BI.mltTotal>0.f)) return;
    const float scale=BI.filmArea*BI.mltB/BI.mltTotal, groupScale=scale*BI.groups;
    V est=gray(0.f), s1=gray(0.f), s2=gray(0.f);
    for (int g=0;g<BI.groups;++g) {
        const F4 v=BI.image[size_t(g)*pixels+at];
        const V c=finite3(vec(v.x,v.y,v.z));
        est=est+c*scale;
        const V e=c*groupScale;
        s1=s1+e; s2=s2+e*e;
    }
    // weight = mutations per pixel, the same unit as the CPU chains (GPU + CPU merge by sample count)
    const float wgt=fmaxf(1.f,BI.mltTotal/float(pixels));
    BI.sum[at]=F4{est.x*wgt,est.y*wgt,est.z*wgt,wgt};
    const float G=float(BI.groups);
    auto moment=[&](float a1,float a2,float mean) {
        const float v=fmaxf(0.f,a2/G-(a1/G)*(a1/G))/fmaxf(G-1.f,1.f)+mean*mean*BI.mltBRelVar;
        return G*(mean*mean+(G-1.f)*v);
    };
    BI.sumSq[at]=F4{moment(s1.x,s2.x,est.x),moment(s1.y,s2.y,est.y),moment(s1.z,s2.z,est.z),G};
}

// Medium at OFF.probe (cinema cameras on a keyframe track, see mediumAt).
extern "C" __global__ void __raygen__mediumAt() {
    if (BI.probeResult) *BI.probeResult=mediumAt(OptixTracer{},vec(BI.probe[0],BI.probe[1],BI.probe[2]));
}
