// Bidirectional walks, progressive merging and adaptive tiles.
#include "offline_device.cuh"
#include "bdpt.cuh"
#include "transport/key_images.cuh"
#include "transport/hero_strata.h"
#include "transport/hero_control.h"
#include "recon_batch.h"

SG bidir::Lights gpuLights() { return bidir::makeLights(vec(BI.sceneCenter[0],BI.sceneCenter[1],BI.sceneCenter[2]),BI.sceneRadius); }
SG void addImage(F4* img,float x,float y,V c) {
    const int ix=min(params.width-1,max(0,int(x))), iy=min(params.height-1,max(0,int(y)));
    F4* p=img+iy*params.width+ix;
    atomicAdd(&p->x,c.x); atomicAdd(&p->y,c.y); atomicAdd(&p->z,c.z);
}
// Light-tracing splats reach a pixel only where the pixel's technique set contains light tracing (bidirectional tiles):
// for a path ending in a path-traced pixel the light-tracing weight is 0 and that pixel's own BSDF / light-sampling
// weights sum to 1 without it, so every (path, pixel) pair keeps a partition of unity.
SG void addFiltered(F4* img,float x,float y,V c) {
    bidir::filteredSplat(x,y,params.width,params.height,[&](int i,int j,float w) { if (pixelMode(i,j)==1) addImage(img,float(i),float(j),c*w); });
}
struct ImageSplats { void splat(const bidir::Splat& s) { addFiltered(BI.image,s.x,s.y,finite3(s.rgb)); } };
SG Wavelengths iterationWavelengths(unsigned lightPath=0) {
    return pathWavelengths(bidir::packetSample(BI,lightPath));
}

// BPT: one light subpath (a reservoir of 16 connectable vertices) and one camera subpath per pixel; splats go to the image.
#if !defined(SG_SPLIT) || defined(SG_BDPT)
// Store the light vertices in 16-byte planes across the tile. A warp
// usually visits the same bounce, so adjacent pixels read adjacent words.
// The first plane holds the random stream and reservoir counters. Both
// programs run in one stream. No vertex or float is quantized.
struct TilePath : bidir::Reservoir<bidir::LOCAL_VERTICES> {
    static constexpr unsigned Stripes=sizeof(bidir::Vertex)/sizeof(uint4);
    static_assert(Stripes*sizeof(uint4)==sizeof(bidir::Vertex),"Expected four-word strips");
    uint4* word(unsigned i) const {
        const auto id=optixGetLaunchIndex(),dim=optixGetLaunchDimensions();
        return static_cast<uint4*>(BI.vertices)+(i*dim.y+id.y)*dim.x+id.x;
    }
    void vertex(const bidir::Vertex& x) {
        int slot=retain();
        if(slot<0) return;
        #pragma unroll
        for(unsigned k=0;k<Stripes;++k) {
            uint4 v;
            memcpy(&v,reinterpret_cast<const char*>(&x)+sizeof(v)*k,sizeof(v));
            *word(1+slot*Stripes+k)=v;
        }
    }
    bidir::Vertex at(int slot) const {
        bidir::Vertex x;
        #pragma unroll
        for(unsigned k=0;k<Stripes;++k) {
            const uint4 v=*word(1+slot*Stripes+k);
            memcpy(reinterpret_cast<char*>(&x)+sizeof(v)*k,&v,sizeof(v));
        }
        return x;
    }
};

// Replaying only the initial deterministic packet draw on the camera side
// preserves the wavelength correlation. Restore the exact post-light RNG
// before sampling the lens, the pixel filter or any scattering direction.
template<bool Light> SG void bdptPass() {
    const uint3 id=optixGetLaunchIndex();
    const int x=BI.tileX+int(id.x), y=BI.tileY+int(id.y);
    if (x>=params.width || y>=params.height) return;
    const int at=y*params.width+x;
    bidir::Camera cam; cam.init();
    const bidir::Lights L=gpuLights();
    bidir::Rng rng{hash32(BI.seed*0x632be5abu^unsigned(BI.iteration)*0x9e3779b9u^unsigned(at)*0x27d4eb2fu)};
    const Wavelengths w=pathWavelengths(rng.next());
    bidir::Config cfg; cfg.useVC=true; cfg.useVM=false; cfg.lightPaths=params.width*params.height;
    TilePath own;
    if constexpr (Light) {
        own.salt=rng.seed();
        ImageSplats splats;
        bidir::PairSink<TilePath,ImageSplats> sink{&own,&splats};
        bidir::lightSubpath(OptixTracer{},L,cam,rng,w,cfg,sink);
        *own.word(0)=make_uint4(rng.s,unsigned(own.n),unsigned(own.seen),0);
    } else {
        const uint4 header=*own.word(0);
        rng.s=header.x; own.n=header.y; own.seen=header.z;
        bidir::NoMerger nm;
        const bidir::PixelPos pp=bidir::pixelSample(rng,x,y);
        const V c=bidir::cameraSubpath(OptixTracer{},L,cam,rng,w,pp.x,pp.y,cfg,own,nm);
        addImage(BI.image,float(x),float(y),finite3(c));
        if (own.subsampled() && BI.overflow) atomicAdd(BI.overflow,unsigned(own.subsampled()));
    }
}
extern "C" __global__ void __raygen__bdptLight() { bdptPass<true>(); }
extern "C" __global__ void __raygen__bdpt() { bdptPass<false>(); }
#endif

// Adaptive: per tile and mode, this iteration's tile mean -> the moments of the per-iteration tile means (one thread per
// tile, after every iteration). Pixels of a tile share the iteration's wavelengths, photons and splats, so their errors
// are correlated: the standard error of a tile mean has to come from its spread over iterations, not from per-pixel
// variances added up as if independent.
#if !defined(SG_SPLIT) || defined(SG_ADAPTIVE)
extern "C" __global__ void __raygen__tileFold() {
    const int tile=int(optixGetLaunchIndex().x);
    if (tile>=BI.tilesX*BI.tilesY || !BI.tileMoments) return;
    for (int c=0;c<2;++c) {
        float* t=BI.tileMoments+ADAPT_MOMENTS*(2*size_t(tile)+c);
        foldTileMean(t);
    }
}
#endif

// Adaptive: guide tables from the training sums (one thread per slot), between iterations.
#if !defined(SG_SPLIT) || defined(SG_ADAPTIVE) || defined(SG_CAMERA_TILES)
extern "C" __global__ void __raygen__guideBuild() {
    const unsigned s=unsigned(BI.tileX)+optixGetLaunchIndex().x;
    if (s>BI.guideMask || BI.guideKeys[s]==0u) return;
    // radiance guide: photons (mean flux per bin) and path-traced estimates (square root of the second moment per bin:
    // variance-aware), each normalised, weighted by their record counts
    const float* pt2=BI.guideAccP+size_t(s)*GUIDE_STRIDE;
    const bool light=BI.guideAccC!=nullptr;
    const float* ph=light?BI.guideAccC+size_t(s)*GUIDE_STRIDE:nullptr;
    const float* im=light?BI.guideAccL+size_t(s)*GUIDE_STRIDE:nullptr;
    float pt[GUIDE_BINS];
    for (int b=0;b<GUIDE_BINS;++b) pt[b]=pt2[b]>0.f && isfinite(pt2[b])?(BI.guideSecondMoment?sqrtf(pt2[b]):pt2[b]):0.f;
    float tPh=0.f, tPt=0.f, tIm=0.f;
    for (int b=0;b<GUIDE_BINS;++b) {
        tPt+=pt[b];
        if(light) { tPh+=ph[b]; tIm+=im[b]; }
    }
    if(light) {
        const float size=ph[65],imp=tIm+im[65];
        BI.guideImp[s]=size>0.f && isfinite(imp)?imp/(size*size):0.f;
    }
    const float nPh=light && tPh>0.f && isfinite(tPh)?ph[64]:0.f, nPt=tPt>0.f && isfinite(tPt)?pt2[64]:0.f;
    if (nPh+nPt>=GUIDE_MIN_RECORDS) {
        float* p=BI.guideProbC+size_t(s)*GUIDE_BINS;
        const float wPh=nPh>0.f?nPh/((nPh+nPt)*tPh):0.f, wPt=nPt>0.f?nPt/((nPh+nPt)*tPt):0.f;
        for (int b=0;b<GUIDE_BINS;++b) p[b]=(1.f-GUIDE_FLOOR)*((light?ph[b]*wPh:0.f)+pt[b]*wPt)+GUIDE_FLOOR/GUIDE_BINS;
        BI.guideAlphaC[s]=.5f;
    }
    if (light && im[64]>=GUIDE_MIN_RECORDS && tIm>0.f && isfinite(tIm)) {
        float* p=BI.guideProbL+size_t(s)*GUIDE_BINS;
        for (int b=0;b<GUIDE_BINS;++b) p[b]=(1.f-GUIDE_FLOOR)*im[b]/tIm+GUIDE_FLOOR/GUIDE_BINS;
        BI.guideAlphaL[s]=.5f;
    }
}
#endif

#include "photon_merge.cuh"

// ---- tile-local Adaptive: launches over a list of 16x16 tiles (x, y within the tile, z = list index)
SG bool tilePixel(int& x,int& y,int& tile) {
    const uint3 id=optixGetLaunchIndex();
    tile=int(BI.tileList[id.z]);
    const int shift=BI.measureOnly?BI.probeShift:0;
    x=(tile%BI.tilesX)*ADAPT_TILE+int(id.x);
    y=(tile/BI.tilesX)*ADAPT_TILE+((int(id.y)<<shift)%ADAPT_TILE);
    if (x>=params.width || y>=params.height) return false;
    if(shift) y=adaptiveProbes::sample(x,y,params.height,shift,BI.seed);
    return true;
}
#if !defined(SG_SPLIT) || defined(SG_VCM)
extern "C" __global__ void __raygen__tileBidir() {
    int x,y,tile;
    if (tilePixel(x,y,tile)) vcmCameraPixel(x,y);
}
#endif
// Reconnected lanes of one sample (recon.cuh): each lane's contribution spread over the path-traced pixels whose filter
// covers its film point, with the normalised filter value (its weight already holds 1 / film density). Even and odd
// sample indices splat into separate images (img = reconImage + parity x pixels): the fold compares the two halves.
SG void reconSplat(const ReconMem& r,F4* img) {
#pragma unroll
    for (int m=0;m<NW;++m) {
        if (r.acc.v[m]==0.f) continue;
        const V c=finite3(laneRgb(r.acc.v[m],r.l[m]));
        bidir::filteredSplat(r.px[m],r.py[m],params.width,params.height,[&](int i,int j,float wgt) { if (reconPixel(i,j)) addImage(img,float(i),float(j),c*wgt); });
    }
}
SG void addPtEstimate(int at,int tile,V c) {
    if(keyImages::enabled(2) && BI.image[at].w>0.f) {
        // The light pass is over. On a PT pixel only the final fold
        // reads this slot. Include the independent key measurement
        // before recording the image and both of its moments.
        BI.image[at].x=c.x;
        BI.image[at].y=c.y;
        BI.image[at].z=c.z;
    } else recordPtEstimate(at,tile,c);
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
#if !defined(SG_SPLIT) || defined(SG_RECONNECT)
extern "C" __global__ void __raygen__reconFold() {
    int x,y,tile;
    if(BI.tileRecon) {
        if(!tilePixel(x,y,tile)) return;
    } else {
        const uint3 id=optixGetLaunchIndex();
        x=int(id.x); y=int(id.y);
        if (x>=params.width || y>=params.height) return;
    }
    const int at=y*params.width+x, pixels=params.width*params.height;
    F4& re=BI.reconImage[at]; F4& ro=BI.reconImage[size_t(at)+size_t(pixels)]; F4& o=BI.reconOwn[at];
    const V se=finite3(vec(re.x,re.y,re.z)), so=finite3(vec(ro.x,ro.y,ro.z));
    V own=vec(o.x,o.y,o.z);
    re=F4{0.f,0.f,0.f,0.f}; ro=F4{0.f,0.f,0.f,0.f}; o=F4{0.f,0.f,0.f,0.f};
    if (!reconPixel(x,y)) return;          // (plain path-traced tiles completed their statistics themselves)
    // Mode 2 stores ordinary candidate records at CAND_STRIDE in the
    // inactive photon buffer. Keep their CS_W. The old mean precedes
    // both samples of the matched pair, avoiding self-normalization.
    if(BI.reconPilot==RECON_PAIRED) {
        const float* prior=BI.candStats+CAND_STRIDE*size_t(at);
        BI.photonStats[CAND_STRIDE*size_t(at)+CS_MAX]=luminance(vec(prior[CS_R],prior[CS_G],prior[CS_B]));
    }
    const int k=int(tileSamples(x,y));
    const F4* run=BI.ptScratch?BI.ptScratch+4*size_t(at):nullptr;
    F4 he{},ho{};
    if(BI.ptSample<0) {
        const auto sum=reconBatch::finish(run,k);
        own=vec(sum.all.x,sum.all.y,sum.all.z)*(1.f/float(k));
        he=sum.even; ho=sum.odd;
        if(BI.candStats) {
            float& peak=BI.candStats[CAND_STRIDE*size_t(at)+CS_MAX];
            peak=fmaxf(peak,sum.all.w);
        }
    } else if(BI.candStats && k>=2) {
        he=run[1]; ho=run[2];
    }
    addPtEstimate(at,tileOfPixel(x,y),own+(se+so));
    if (BI.candStats) {
        float* m=BI.candStats+CAND_STRIDE*size_t(at);
        if (k>=2) {
            const float ke=float((k+1)/2), ko=float(k/2);
            const V E=vec(he.x,he.y,he.z)*(1.f/ke)+se*(float(k)/ke), O=vec(ho.x,ho.y,ho.z)*(1.f/ko)+so*(float(k)/ko);
            const float spread=lumSq(E-O)/(1.f/ke+1.f/ko);
            m[CS_W]+=spread; m[CS_DOF]+=1.f;
            if(BI.reconPilot==RECON_PAIRED) BI.photonStats[CAND_STRIDE*size_t(at)+CS_M2]=spread;
            else if(BI.reconPilot) BI.photonStats[PHOTON_STATS*size_t(at)+1]+=spread;
        }
    }
}
#endif
// Path-traced tile: k guided samples per pixel (k from the tile's allocation). Their MEAN is the pixel's estimate of
// this iteration, added to the image sums as one sample (one thread per pixel, nothing else writes these pixels in
// this iteration): every pixel then gets exactly one estimate per image iteration, whatever its tile's mode and k, and
// the image is the plain average of iteration estimates. For conditionally unbiased estimates this is unbiased
// at a fixed iteration count, even with adaptive modes, k and guides (averaging all samples instead
// let samples already in the sum change the later sample counts: E[sum/n] != mean, e.g. Bernoulli(.5) + 1 or 4 more
// samples depending on the first gives .425). The k samples share the iteration's wavelengths, photons and splats; the
// spread of iteration estimates (sumSq) includes their variation, not finite-radius bias.
// A serial launch covers the prefix with k > j. A reconnected batch
// covers the prefix for its first sample and uses separate rows for
// the remaining samples. Each row tests the individual tile's k before
// consuming any random numbers. The seed always uses the absolute j.
SG detector::Sampler cameraSequence(int at) {
    const unsigned first=BI.cameraBlock-1u;
    return detector::Sampler(unsigned(at),BI.seed^(BI.cameraBlock*0xa83573fbu),unsigned(BI.iteration)-first);
}

template<bool RC> SG void tilePT() {
    int x,y,tile;
    if (!tilePixel(x,y,tile)) return;
    const int at=y*params.width+x, k=min(ADAPT_MAX_K,max(1,int(BI.tileK[tile])));
    const bool batch=RC && BI.ptSample<0;
    const int j=batch?reconBatch::index(BI.ptSample,int(optixGetLaunchIndex().y)/ADAPT_TILE):BI.ptSample;
    if (j>=k) return;
    PtCausticsT<RC> cm;
#ifdef SG_CAMERA_RECONNECT
    // The host routes only the reconnected prefix here. Folding these
    // predicates before generating PTX removes all photon estimators
    // from this module, including those reached inside a medium.
    cm.active=false;
    cm.recon=RC;
#else
    cm.active=BI.ptCaustics!=0 && BI.causticHead!=nullptr;
    cm.recon=RC && BI.reconnect!=0 && BI.reconImage!=nullptr;
#endif
    cm.rel=BI.tileRel?BI.tileRel[tile]:1.f;
    cm.k=float(k);
    cm.recOn=0;
    // the reconnection state in local memory: indexed at run time, the compiler cannot keep it in registers
    ReconMem store[2];
    if (RC) cm.mem=&store[BI.iteration<0?1:0];
    if (cm.active) cm.w=iterationWavelengths();
    // this iteration's light-tracing splats for the pixel (pure caustic medium photons seen straight by the camera):
    // one estimate per iteration, added to each of the k samples (their mean = PT mean + splats)
    const V traced=cm.active?finite3(vec(BI.image[at].x,BI.image[at].y,BI.image[at].z)):gray(0.f);
#ifdef SG_AUDIT_PATH
    if (!j) pathAudit::report(traced,pathAudit::LightTrace,BI.iteration);
#endif
    unsigned seed=hash32(unsigned(at)*0x9e3779b9u^hash32(BI.seed*0x85ebca6bu+unsigned(BI.iteration)*0x2c1b3c6du+unsigned(j)*0x297a2d39u));
    SeedRng sr{seed};
    // A guide distribution stays frozen inside each independently
    // scrambled block. Keep the other estimators on their IID streams.
    const bool fixedCamera=!RC && BI.cameraBlock!=0u;
    auto net=cameraSequence(at);
    const auto pp=fixedCamera?bidir::pixelSample(net,x,y):bidir::pixelSample(sr,x,y);
    const auto pupil=fixedCamera?bidir::samplePupil(net):bidir::samplePupil(sr);
    const auto ray=bidir::primaryRay(pupil,pp.x,pp.y);
    if(fixedCamera) seed=detector::pathSeed(unsigned(at),BI.seed,unsigned(BI.iteration),BI.lens.invFocus>0.f);
    const Media medium={cameraMediumOf(),0u};
    // Preserve the camera RNG dimension used by pathWavelengths. Only the
    // rank within a packet is shared across j, never its quadrature rule.
    unsigned beforePacket=seed;
    if(!RC && BI.heroControl && (BI.adaptiveMerging==0 || BI.adaptiveMerging==5) &&
       !cm.active && !BI.measureOnly && !BI.stratified &&
       BI.waterDispersion && BI.waveSplit==1 && BI.strict && !BI.reconImage &&
       !graphics::active(params.shaders,graphics::Wavelength))
        cm.primary=0;
    if(!cm.active && k>1 && BI.heroStrata) {
        const unsigned g=heroStrata::group(BI.seed,BI.iteration,unsigned(at),unsigned(j));
        cm.w=pathWavelengths(heroStrata::sample(g,randomWord(seed),unsigned(j)));
        cm.heroStratified=true;
    }
    keyImages::Counts probes{};
    if(keyImages::enabled(2)) {
        if(!j) BI.image[at].w=keyImages::encode(keyImages::choose(x,y,2));
        probes=keyImages::decode(BI.image[at].w);
    }
    V c=finite3(offlineSample(OptixTracer{},ray.origin,ray.direction,medium,seed,nullptr,fixedCamera?&net:nullptr,&cm,
                             probes.direct>0,probes.water>0))+traced;
    F4* run=BI.ptScratch?BI.ptScratch+4*size_t(at):nullptr;
    if(!RC && cm.primary==2) {
        // Do not test for a successful transmission, collapse or nonzero
        // path. Those outcomes depend on the very hero we integrate over.
        const F4 prev=BI.sum[at];
        const auto w=cm.heroStratified?cm.w:balancedPacket(random01(beforePacket));
        const V signal=heroControl::residual(w);
        if(BI.heroControl>=5) {
            if(prev.w>0.f) {
                const F4 state=run[3];
                const V m=color3(prev)*(1.f/prev.w);
                const V a=heroControl::coefficient(color3(state),state.w,m);
                // One observation per iteration. Never expose the result
                // of a correlated hero stratum to any sibling sample.
                if(j+1==k)
                    run[3]=four(heroControl::learn(color3(state),signal,c,m,BI.heroControl==6),state.w+1.f);
                c=c-a*signal;
            }
        } else {
            const V m2=BI.heroControl==4?color3(BI.sumSq[at]):gray(0.f);
            c=c-heroControl::predict(color3(prev),prev.w,m2,BI.heroControl)*signal;
        }
    }
    // reconnected lanes: visibility, then at their own film points. For the statistics the sample counts as its own
    // part plus its splats' total x the hero's film density (each splat carries 1 / film density ~ 1 / k): the
    // per-sample value whose spread more samples per iteration reduce (the own part alone is ~0 behind water)
    float lanesL=0.f;
    if (RC && cm.recOn) {
        reconValidate(OptixTracer{},*cm.mem,ray.origin);
        if (!(BI.reconnect&32)) reconSplat(*cm.mem,BI.reconImage+size_t(j&1)*size_t(params.width*params.height));
        V lt=gray(0.f);
        #pragma unroll
        for (int q=0;q<NW;++q) if (cm.mem->acc.v[q]!=0.f) lt=lt+laneRgb(cm.mem->acc.v[q],cm.mem->l[q]);
        lanesL=cm.mem->qHero*luminance(finite3(lt));
        cm.recOn=0;
        if (BI.reconTileCount) atomicAdd(BI.reconTileCount+tile,1u);
    }
    if (BI.clampRadiance>0.f && !BI.strict) { const float m=maximum(c); if (m>BI.clampRadiance) c=c*(BI.clampRadiance/m); }
    // An independent k=1 camera path has no siblings, variance
    // candidate or hero covariance. Splat validation above and the
    // reconnection fold still own their respective parts of the film.
    if(!run) {
        if(RC) BI.reconOwn[at]=four(c,1.f);
        else addPtEstimate(at,tile,c);
        return;
    }
    const float l=luminance(c)+lanesL;
    if(batch) {
        // Each active row exclusively owns one slot. Candidate moments
        // and the film are updated once, by the subsequent splat fold.
        reconBatch::store(run,j,F4{c.x,c.y,c.z,fabsf(l)});
        return;
    }
    // running sums (4 per pixel): [0] samples; [1] / [2] without reconnection: the first sample (+ largest |l|) / sums of
    // the deviations d from it and of their luminance-weighted squares (no cancellation); with it: the even / odd
    // samples' own parts (reconFold forms the two half-estimates); [3] the photon estimators' parts (RGB)
    const F4 zero{0.f,0.f,0.f,0.f};
    F4 a=j==0?zero:run[0], b=j==0?zero:run[1], e=j==0?zero:run[2], ph=j==0 || !cm.active?zero:run[3];
    a.x+=c.x; a.y+=c.y; a.z+=c.z;
    ph.x+=cm.photonR; ph.y+=cm.photonG; ph.z+=cm.photonB;
    b.w=fmaxf(b.w,fabsf(l));
    if (RC) { F4& h=(j&1)?e:b; h.x+=c.x; h.y+=c.y; h.z+=c.z; }
    else {
        if (j==0) { b.x=c.x; b.y=c.y; b.z=c.z; }
        const V d=c-vec(b.x,b.y,b.z);
        e.x+=d.x; e.y+=d.y; e.z+=d.z; e.w+=lumSq(d);
    }
    if (j+1<k) { run[0]=a; run[1]=b; run[2]=e; if(cm.active) run[3]=ph; return; }
    // the pixel's last sample: its iteration estimate = the mean of the k samples
    const V mean=vec(a.x,a.y,a.z)*(1.f/float(k));
    if (RC) { BI.reconOwn[at]=F4{mean.x,mean.y,mean.z,1.f}; run[1]=b; run[2]=e; }
    else addPtEstimate(at,tile,mean);
    if (BI.candStats) {
        const int slot=candidateSlot(x,y);
        if(slot<0) return;
        float* m=BI.candStats+CAND_STRIDE*size_t(slot);
        m[CS_MAX]=fmaxf(m[CS_MAX],b.w);
        // sum over the samples of sum_c Y_c (c - their mean)^2 (with RC: reconFold, from the two half-estimates)
        if (!RC) {
            const float spread=fmaxf(0.f,e.w-lumSq(vec(e.x,e.y,e.z))*(1.f/float(k)));
            m[CS_W]+=spread; m[CS_DOF]+=float(k-1);
            if(BI.reconPilot) BI.photonStats[PHOTON_STATS*size_t(at)]+=spread;
        }
        // the photon estimators' part of this iteration estimate, with the light paths N it was made with: its variance
        // ~ A / N (moments of P weighted by N: E[N (P - mean)^2] = A whatever N each iteration used)
        if (BI.photonStats && cm.active) {
            const V P=finite3(vec(ph.x,ph.y,ph.z)*(1.f/float(k))+traced);
            const float N=float(BI.lightPaths)*(1.f/65536.f);   // N in units of 65536
            float* ps=BI.photonStats+PHOTON_STATS*size_t(slot);
            photonAdd(ps,P,N);
        }
    }
}
#if !defined(SG_SPLIT) || defined(SG_ADAPTIVE)
extern "C" __global__ void __raygen__tilePT() { tilePT<false>(); }
#elif defined(SG_CAMERA_TILES)
// Single camera estimate with the same sampler, guide lookup, training
// trail and film deposit as tilePT<false>. A non-null NoPtMerge keeps
// the Adaptive lighting proposals and folds out all photon kernels.
extern "C" __global__ void __raygen__tilePT() {
    int x,y,tile;
    if(!tilePixel(x,y,tile)) return;
    const int at=y*params.width+x;
    auto net=cameraSequence(at);
    unsigned seed=detector::pathSeed(unsigned(at),BI.seed,unsigned(BI.iteration),BI.lens.invFocus>0.f);
    const auto pp=bidir::pixelSample(net,x,y);
    const auto ray=bidir::primaryRay(bidir::samplePupil(net),pp.x,pp.y);
    const Media medium={cameraMediumOf(),0u};
    NoPtMerge cm;
    cm.rel=BI.tileRel?BI.tileRel[tile]:1.f;
    const V c=finite3(offlineSample(OptixTracer{},ray.origin,ray.direction,medium,seed,nullptr,&net,&cm));
    addPtEstimate(at,tile,c);
}
#endif
#if !defined(SG_SPLIT) || defined(SG_RECONNECT)
extern "C" __global__ void __raygen__tilePTRecon() { tilePT<true>(); }
#endif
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
#if !defined(SG_SPLIT) || defined(SG_ADAPTIVE)
extern "C" __global__ void __raygen__tileStats() {
    const int tile=int(optixGetLaunchIndex().x);
    if (tile>=BI.tilesX*BI.tilesY) return;
    const int x0=(tile%BI.tilesX)*ADAPT_TILE, y0=(tile/BI.tilesX)*ADAPT_TILE, pixels=candidateSlots();
    const int shift=BI.probeShift;
    double mean[2]={0,0}, dom[2]={0,0}, caustic=0, bdLight=0; int count=0, domN[2]={0,0};
    double priorMean=0.;
    const double Y[3]={.2126,.7152,.0722};
    auto lumOf=[&](const float* m) { return Y[0]*m[CS_R]+Y[1]*m[CS_G]+Y[2]*m[CS_B]; };
    for (int y=y0;y<min(params.height,y0+ADAPT_TILE);y+=1<<shift) for (int x=x0;x<min(params.width,x0+ADAPT_TILE);++x) {
        const int weight=adaptiveProbes::span(y,params.height,shift);
        const size_t slot=size_t((y>>shift)*params.width+x);
        const float* m[2]={BI.candStats+CAND_STRIDE*slot,BI.candStats+CAND_STRIDE*(size_t(pixels)+slot)};
        for (int c=0;c<2;++c) {
            const double n=m[c][CS_N];
            if (!(n>0.)) continue;
            const double mu=lumOf(m[c]);
            mean[c]+=weight*mu;
            if (c==1) { caustic+=weight*m[1][CS_W]; bdLight+=weight*n*fmax(0.,mu); }
            if (n>=4.) {
                double energy=m[c][CS_M2];
                for (int ch=0;ch<3;++ch) energy+=n*Y[ch]*m[c][CS_R+ch]*m[c][CS_R+ch];
                if (energy>0.) { dom[c]+=weight*double(m[c][CS_MAX])*m[c][CS_MAX]/energy; domN[c]+=weight; }
            }
        }
        if(BI.reconPilot==RECON_PAIRED)
            priorMean+=BI.photonStats[CAND_STRIDE*size_t(y*params.width+x)+CS_MAX];
        count+=weight;
    }
    const double P=fmax(1.,double(count));
    priorMean*=.05/P;
    for (int c=0;c<2;++c) mean[c]/=P;
    const double tileMean=.5*(mean[0]+mean[1]);
    const double floor2=(.05*tileMean)*(.05*tileMean)+1e-12;
    double rel[2]={0,0}, n[2]={0,0}, within=0, samples=0, photonA=0, paired[2]={0,0};
    for (int y=y0;y<min(params.height,y0+ADAPT_TILE);y+=1<<shift) for (int x=x0;x<min(params.width,x0+ADAPT_TILE);++x) {
        const int weight=adaptiveProbes::span(y,params.height,shift);
        const size_t slot=size_t((y>>shift)*params.width+x);
        const float* m[2]={BI.candStats+CAND_STRIDE*slot,BI.candStats+CAND_STRIDE*(size_t(pixels)+slot)};
        // reference per channel: the two modes' means with equal weight
        double ref[3]={0,0,0}; int modes=0;
        for (int c=0;c<2;++c) if (m[c][CS_N]>0.f) { for (int ch=0;ch<3;++ch) ref[ch]+=m[c][CS_R+ch]; ++modes; }
        if (!modes) continue;
        for (double& r : ref) r/=modes;
        const double refL=Y[0]*ref[0]+Y[1]*ref[1]+Y[2]*ref[2];
        const double scale=double(weight)/(refL*refL+floor2);
        for (int c=0;c<2;++c) {
            const double nc=m[c][CS_N];
            if (!(nc>0.)) continue;
            rel[c]+=candidateMse(m[c],ref)*scale; n[c]+=weight*nc;
        }
        if (m[0][CS_DOF]>0.f) within+=double(m[0][CS_W])/m[0][CS_DOF]*scale;
        samples+=weight*(m[0][CS_N]+m[0][CS_DOF]);
        if (BI.photonStats) {        // photon part: N x its per-iteration variance (relative), see __raygen__tilePT
            const float* ps=BI.photonStats+PHOTON_STATS*slot;
            if(BI.reconPilot==RECON_PAIRED) {
                const float* trial=BI.photonStats+CAND_STRIDE*size_t(y*params.width+x);
                const double ref=trial[CS_MAX], plain=trial[CS_W], recon=trial[CS_M2];
                const double den=ref*ref+priorMean*priorMean+1.e-12+(plain+recon)/32.;
                paired[0]+=plain/den;
                paired[1]+=recon/den;
            } else if(BI.reconPilot) {
                // Eight pairs per method. Normalize both by the same
                // brightness and pooled noise floor. A single rare
                // highlight cannot dictate the choice for the whole
                // frame. These values never enter the film or MIS.
                const double den=8.*(refL*refL+floor2)+(double(ps[0])+ps[1])/32.;
                paired[0]+=ps[0]/den; paired[1]+=ps[1]/den;
            } else if(BI.adaptiveMerging) photonA+=photonVariation(ps)*scale;
        }
    }
    // tile means and their standard errors from the per-iteration tile means (__raygen__tileFold)
    double tm[2]={mean[0],mean[1]}, se2[2]={0,0};
    if (BI.tileMoments) for (int c=0;c<2;++c) {
        const float* t=BI.tileMoments+ADAPT_MOMENTS*(2*size_t(tile)+c);
        const double k=t[4];
        if (!(k>0.)) continue;
        tm[c]=t[2];
        se2[c]=tileMeanError2(t);
    }
    float* out=BI.tileStats+ADAPT_STATS*size_t(tile);
    out[0]=float(rel[0]); out[1]=float(rel[1]); out[2]=float(n[0]/P); out[3]=float(n[1]/P); out[4]=float(tileMean);
    out[5]=float(tm[0]); out[6]=float(tm[1]); out[7]=float(se2[0]); out[8]=float(se2[1]);
    // dominance of the largest sample in the second moment (mean over pixels): light tails ~ a few / n, heavy tails -> 1
    out[9]=float(domN[0]?dom[0]/domN[0]:0.); out[10]=float(domN[1]?dom[1]/domN[1]:0.);
    out[11]=float(bdLight>0.?caustic/bdLight:0.);      // share of the bidirectional light merged from caustic photons
    out[12]=float(within); out[13]=float(samples/P); out[14]=float(count);
    out[15]=float(photonA);      // N (units of 65536 light paths) x the photon part's relative iteration variance, summed over pixels
    out[16]=float(paired[0]); out[17]=float(paired[1]);
}
#endif

#if !defined(SG_SPLIT) || defined(SG_SPPM)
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
                if (!bidir::onMergeDisk(d,BI.sppmTau[k].w,vp.sc.bsdf.ng,hi.sc.bsdf.ng)) continue;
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

#endif

#if !defined(SG_SPLIT) || defined(SG_MLT)
#include "mlt.cuh"
#endif
