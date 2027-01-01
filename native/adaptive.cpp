// Adaptive tile scheduling, estimator selection, timing and error statistics.
#include "renderer.h"
#include "adaptive_probes.h"
#include "sun_guide.h"
#include "recon_batch.h"
#include "recon_storage.h"

namespace sgi {

// ---------------------------------------------------------------- Adaptive integrator (offline mode 7), tile-local
// Every 16x16 tile runs, per iteration, one of two technique sets: guided path tracing (BSDF + light sampling, k
// samples per pixel) or the guided bidirectional estimator (VCM: connections, light tracing, merging; or connections
// and light tracing only for the unbiased setting), all bidirectional tiles sharing one light pass. Correctness:
//  - a pixel's technique set is fixed before the iteration (from finished iterations only); MIS weights are computed
//    over that set - path-tracing weights in PT tiles, the VCM weights in bidirectional tiles - and light-tracing
//    splats reach only bidirectional pixels, so for every (path, pixel) pair the weights sum to 1: each pixel gets an
//    unbiased (bidirectional with merging: consistent) estimate in every iteration it runs;
//  - average the k samples first, then give every image iteration equal weight. Only k for the current iteration
//    is fixed in advance. Measuring iterations never enter the image. Time and error stops are not fixed counts.
// adaptiveDecide jointly allocates tile modes, k (1..ADAPT_MAX_K) and the shared photon budget. Increasing k
// reduces the within-iteration variance, not the part shared by samples using the same light pass.
// Schedule (iterations relative to the start): 0-3 all bidirectional, 4-19 all path traced (measuring, also trains the
// guides), then image iterations with a measuring iteration every `period` (8, doubling to 64 while decisions change
// nothing) in which half of the tiles (alternating checkerboard) run their other mode; decisions after every second
// measuring iteration. In the consistent setting path-traced tiles also own the caustic paths through photon
// estimators of the shared light pass (offline.cu PtCaustics, offline.cuh NoPtMerge): a partition by the path's last
// non-delta vertex, so no MIS between the two tile types is needed.
static constexpr unsigned Slots=1u<<17;

int Renderer::cameraTileSamples() {
    static const int samples=std::clamp(hostOption::integer("SPECTRALGI_ADAPT_KFORCE",1),1,ADAPT_MAX_K);
    return samples;
}

bool Renderer::cameraSequence(int samples) const {
    static const bool enabled=hostOption::integer("SPECTRALGI_CAMERA_NET",1)!=0;
    return enabled && offline.adaptiveMerging==5 && !offline.reconnect && offline.strict &&
           !offline.heroControl && !(offline.adaptiveImages&2) && samples==1;
}
void Renderer::startAdaptive() {
    const int W=offlineW, H=offlineH, pixels=W*H, it=bidirIterations;
    const size_t f4=size_t(pixels)*sizeof(F4);
    AdaptiveState& A=adaptive;
    // Warm start (cinema frames after the first, NativeBridge.offlineWarmAdaptive): the world-space guides and sun-disc
    // table, the tile decisions, costs and relMSE weights of the previous frame carry over; per-pixel statistics and the
    // iteration counters start over and there is no measuring warm-up (it cost ~15% of a 45 s frame). All of it was
    // fixed from earlier frames' random numbers, so every frame is still an unbiased (consistent) estimate on its own.
    // Mode 1 keeps the tile decisions as well and measures nothing (consecutive video frames see nearly the same image:
    // re-deciding from a frame's first few measuring samples flipped hundreds of tiles at random); mode 2 keeps only the
    // guides and decides again from a full measuring warm-up (the cinema does that every 24 frames to follow the shot).
    // (Starting mode 2 from the previous tile map with checkerboard measuring instead was tried: inconclusive, the frame
    // after it 10% worse in MAPE - PT->bidirectional switches on 4 samples are noisy. Restarting costs a 75 s frame of a
    // 1280x800 clip +4..7% high-frequency energy at the re-deciding frames.)
    // The same tile grid can cover different pixel counts. Only a fresh
    // frame of the same shape and estimator may inherit the decisions.
    // A restored film must keep its accumulated image count and radius.
    const bool compatible=it==0 && !offline.pass && A.decisions>0 && A.forced<0 && gKeys.get() &&
                          A.width==W && A.height==H && A.merging==offline.adaptiveMerging;
    const bool warm=compatible && adaptiveWarm==1, keepGuides=compatible && adaptiveWarm==2;
    if (warm) {
        AdaptiveState keep=std::move(A);
        A=AdaptiveState{};
        A.warm=true; A.start=it; A.nextBuild=it+1; A.imageIterations=0;
        A.tilesX=keep.tilesX; A.tilesY=keep.tilesY; A.mode=std::move(keep.mode); A.k=std::move(keep.k);
        A.cPT=keep.cPT; A.cBD=keep.cBD; A.caustics=keep.caustics; A.causticPhotons=keep.causticPhotons;
        A.cCausticPath=keep.cCausticPath; A.msFullPass=keep.msFullPass; A.fullPaths=keep.fullPaths; A.cBDcam=keep.cBDcam;
        A.decisions=keep.decisions; A.discAlpha=keep.discAlpha; A.period=8; A.nextMeasure=8; A.log=keep.log;
        A.cOverhead=keep.cOverhead;
    } else {
        const int resumedImage=it>0?int(offline.pass):0;      // a resumed job keeps counting its image iterations
        const float keptDisc=A.discAlpha;
        A=AdaptiveState{};
        A.start=it; A.nextBuild=it+1; A.imageIterations=resumedImage;
        // A resumed job continues the merging radius schedule (one merging pass per iteration, near enough: the radius
        // keeps shrinking across pauses, so the estimate stays consistent; restarting it put large-radius blur into
        // every resumed segment).
        A.vcmIterations=it;
        // Four BD iterations plus eight PT pairs give every pixel the 16 measured PT
        // samples needed by the heavy-tail guard. Keep matched studies at 20.
        if (!hostOption::integer("SPECTRALGI_RECON_PILOT",0)) {
            A.trials=std::clamp(hostOption::integer("SPECTRALGI_ADAPT_TRIALS",20),12,20);
            A.nextMeasure=A.trials+A.period;
        }
        // tests: 2 all PT (with caustic merging), 5 all PT without it, 3 / 4 all bidirectional (BPT-style / VCM)
        if (offline.adaptiveMerging>=2) A.forced=offline.adaptiveMerging==2 || offline.adaptiveMerging==5?0:1;
        A.tilesX=(W+15)/16; A.tilesY=(H+15)/16;
        const int T=A.tilesX*A.tilesY;
        const int forcedSamples=A.forced==0?cameraTileSamples():1;
        A.mode.assign(size_t(T),A.forced==0?0:1);
        A.k.assign(size_t(T),static_cast<unsigned char>(forcedSamples));
        // Camera-only path tracing never emits photons or importons.
        // Allocate the directional radiance histogram and its proposal
        // alone. Switching technique re-enters this allocation path.
        const bool cameraOnly=offline.adaptiveMerging==5;
        if (!keepGuides) {
            auto initialize=[&](Buffer& b,size_t count,unsigned value=0u) {
                b.reserve(gpu,count*4);
                CU(cuMemsetD32Async(b.get(),value,count,gpu.stream));
            };
            const float one=1.f; unsigned oneBits; std::memcpy(&oneBits,&one,4);
            initialize(gKeys,Slots);
            initialize(gAccP,size_t(Slots)*GUIDE_STRIDE);
            initialize(gProbC,size_t(Slots)*GUIDE_BINS);
            initialize(gAlphaC,Slots,oneBits);
            if(cameraOnly) {
                for(Buffer* b:{&gAccC,&gAccL,&gProbL,&gAlphaL,&gImp,&gDiscAcc,&gDiscProb}) b->clear();
            } else {
                initialize(gAccC,size_t(Slots)*GUIDE_STRIDE);
                initialize(gAccL,size_t(Slots)*GUIDE_STRIDE);
                initialize(gProbL,size_t(Slots)*GUIDE_BINS);
                initialize(gAlphaL,Slots,oneBits);
                initialize(gImp,Slots);
                initialize(gDiscAcc,GUIDE_DISC*GUIDE_DISC);
            }
        }
        A.discAlpha=keepGuides?keptDisc:1.f;
    }

    A.width=W; A.height=H; A.merging=offline.adaptiveMerging;
    const size_t tiles=size_t(A.tilesX)*A.tilesY;
    A.ptIters.assign(tiles,0.); A.ptInvK.assign(tiles,0.);
    auto reset=[&](Buffer& b,size_t floats) {
        b.reserve(gpu,floats*sizeof(float));
        CU(cuMemsetD32Async(b.get(),0,floats,gpu.stream));
    };
    // A frozen map never participates in another decision. In particular
    // warm cinema frames still need their guides, not a pair of full
    // candidate images. A later cold start zeros fresh counters here.
    const bool learning=!A.warm && A.forced<0;
    if(learning) {
        // A reconnected lane deposits on neighbours. It needs the dense
        // set of source pixels in every measuring iteration.
        if(!offline.reconnect && !hostOption::integer("SPECTRALGI_RECON_PILOT",0)) {
            const int rows=hostOption::integer("SPECTRALGI_PILOT_ROWS",1);
            A.probeShift=rows==4?2:rows==2?1:0;
        }
        const size_t slots=size_t(W)*adaptiveProbes::rows(H,A.probeShift);
        reset(gCand,2*slots*CAND_STRIDE);
        if(offline.adaptiveMerging || hostOption::integer("SPECTRALGI_RECON_PILOT",0))
            reset(gPhot,slots*PHOTON_STATS);
        else gPhot.clear();
        reset(gTileMom,tiles*2*ADAPT_MOMENTS);
    } else {
        gCand.clear(); gPhot.clear(); gTileMom.clear();
    }
    // Only the merging and connection techniques write light splats.
    // A pure camera iteration writes both film moments directly, unless
    // a separate key-image integration needs to join that estimate.
    const bool cameraOnly=A.forced==0 && A.merging==5;
    if(cameraOnly && !(offline.adaptiveImages&2)) bImage.clear();
    else reset(bImage,4*size_t(pixels));
    // Independent PT can use the dormant photon sum to hold the signed
    // hero covariance. Start fresh even on a warm cinema frame.
    // k is fixed for the entire job here. A single estimate needs no
    // per-pixel partial sums. Reconnection has its own splat images.
    const bool single=cameraOnly && A.k.front()==1 && offline.heroControl<5;
    if(A.forced==1 || single) gPtScratch.clear();
    else if(offline.heroControl>=5 && offline.waterDispersion &&
       (offline.adaptiveMerging==0 || offline.adaptiveMerging==5))
        reset(gPtScratch,16*size_t(pixels));
    else gPtScratch.scratch(gpu,4*f4);
    if(!cameraOnly) gDiscProb.reserve(gpu,GUIDE_DISC*GUIDE_DISC*sizeof(float));
    gTileMode.reserve(gpu,tiles);
    gTileK.reserve(gpu,tiles);
    gTileList.reserve(gpu,tiles*sizeof(unsigned));
    gTileStats.reserve(gpu,tiles*ADAPT_STATS*sizeof(float));
    gTileRel.reserve(gpu,tiles*sizeof(float));
    A.ready=true;
}

void Renderer::adaptiveIteration() {
    const int W=offlineW, H=offlineH, pixels=W*H, it=bidirIterations;
    const size_t f4=size_t(pixels)*sizeof(F4);
    AdaptiveState& A=adaptive;
    if(!A.ready) startAdaptive();
    offline.discAlpha=A.discAlpha;       // (offlineBegin replaces the whole parameter block)
    const int T=A.tilesX*A.tilesY, local=it-A.start;
    offline.guideKeys=gKeys.as<unsigned>(); offline.guideMask=Slots-1;
    offline.guideAccC=gAccC.as<float>(); offline.guideAccL=gAccL.as<float>(); offline.guideAccP=gAccP.as<float>();
    offline.guideProbC=gProbC.as<float>(); offline.guideProbL=gProbL.as<float>();
    offline.guideAlphaC=gAlphaC.as<float>(); offline.guideAlphaL=gAlphaL.as<float>(); offline.guideImp=gImp.as<float>();
    offline.discAcc=gDiscAcc.as<float>(); offline.discProb=offline.discAlpha<1.f?gDiscProb.as<float>():nullptr;
    offline.candStats=gCand.as<float>(); offline.tileStats=gTileStats.as<float>(); offline.tileMoments=gTileMom.as<float>();
    offline.photonStats=gPhot.as<float>(); offline.ptScratch=gPtScratch.as<F4>();
    offline.probeShift=A.probeShift;
    offline.tileRel=A.decisions>0?gTileRel.as<float>():nullptr;      // relMSE weights once tile brightness is known
    // diagnostics (SPECTRALGI_ADAPT_DIAG): 1 no directional guides, 2 no sun-disc guiding
    static const int adaptDiag=hostOption::integer("SPECTRALGI_ADAPT_DIAG",0);
    // Diagnostic for short fixed-estimator runs without the standard 20
    // pilot iterations. With pilots, prefer the learned density by default.
    static const bool prior=[] {
        const char* setting=hostOption::value("SPECTRALGI_DISC_PRIOR");
        return setting && std::atoi(setting)==1;
    }();
    if(prior && !local && A.discAlpha>=1.f && !(adaptDiag&3) && offline.adaptiveMerging!=5) {
        sunGuide::Grid cdf;
        const float atmosphere=!offline.volumes?0.f:offline.fogDensity>0.f?512.f:offlineCamera[C_HAZE]>0.f?96.f:0.f;
        if(sunGuide::camera(offlineCamera.data(),offline.sceneCenter,offline.sceneRadius,atmosphere,cdf)) {
            upload(gDiscProb,cdf.data(),sizeof(cdf));
            offline.discAlpha=A.discAlpha=.3f;
            offline.discProb=gDiscProb.as<float>();
        }
    }
    offline.guide=(adaptDiag&1)?0:1; offline.guideTrain=local<256?1:0; offline.ptTrainLight=0;   // importons only from bidirectional pixels
    // Path-traced guide training (SPECTRALGI_GUIDE_MODE): 0 mean (default), 1 second moment (variance-aware, Rath et al.
    // 2020), 2 second moment without the throughput factor; all with the relMSE weight. Measured (median per-pixel error,
    // equal time): room mean .029 / second moment .033-.0335, pools equal: with the caustic light owned by the photon
    // estimators the guide only sees smooth indirect light, which the square root flattens.
    static const int guideMode=hostOption::integer("SPECTRALGI_GUIDE_MODE",0);
    offline.guideSecondMoment=guideMode;
    // A reconnection pilot can switch that strategy off mid-film.
    // Keep the sampler selected at the start of the entire schedule.
    const bool fixedCamera=A.reconSetting<=0 && cameraSequence(A.k.front());
    const bool compact=fixedCamera && bank->compiled[CameraTiles] && !bank->compiled[AdaptiveTiles];
    const auto block=AdaptiveDispatch::cameraBlock(unsigned(A.start),unsigned(local));
    offline.cameraBlock=fixedCamera?block.id:0u;
    if(fixedCamera) offline.guideTrain=block.train && offline.guide;
    static const int ptcOff=hostOption::integer("SPECTRALGI_PTC_OFF",0);
    offline.ptcOff=ptcOff;
    offline.image=bImage.as<F4>();
    offline.tilesX=A.tilesX; offline.tilesY=A.tilesY;
    // camera-chain wavelength reconnection: per-pixel splat and own-estimate images (cleared by every fold). Its program
    // costs ~13% per path-traced sample where nothing reconnects (fogged cellar), and the light paths' extra splitting
    // serves nobody there: after 4 path-traced samples per pixel, a job whose samples reconnected less than 0.5% of the
    // time runs without it (water seen from air with water dispersion is all it handles)
    static const bool halo=hostOption::integer("SPECTRALGI_RECON_HALO",0)!=0;
    static const double reconPerTile=hostOption::real("SPECTRALGI_RECON_TILE",halo?0.0:-1.0);
    if (A.reconSetting<0) A.reconSetting=offline.reconnect;
    offline.reconnect=A.reconOff || water.count || reconOutsideFilm || reconSmallView?0:A.reconSetting;
    // Only the initial, non-film PT pilots have the same k=2 on the
    // whole image. Keep forced techniques, tile diagnostics, warm starts
    // and the (consistent) photon estimators on their own schedules.
    static const int usePilot=hostOption::integer("SPECTRALGI_RECON_PILOT",0);
    const bool eligible=offline.reconnect==1 && !A.warm && A.forced<0 &&
                        offline.adaptiveMerging==0 && reconPerTile<0;
    const bool paired=usePilot==RECON_PAIRED && eligible && offline.strict &&
                      ReconPilot::preview(local,A.reconShare);
    const bool crossover=usePilot && usePilot!=RECON_PAIRED && eligible && ReconPilot::active(local,A.reconShare);
    offline.reconPilot=paired?RECON_PAIRED:int(crossover);
    if (crossover && !ReconPilot::connect(local)) offline.reconnect=0;
    if (offline.reconnect) {
        prepareReconStorage(gpu,bReconImage,bReconOwn,f4,!A.reconCounting,
            [&](Buffer& b,size_t bytes) { CU(cuMemsetD8Async(b.get(),0,bytes,gpu.stream)); });
        offline.reconImage=bReconImage.as<F4>(); offline.reconOwn=bReconOwn.as<F4>();
        // counters (recon.cuh reconStat): [1] reconnected samples decides the share; all of them with SPECTRALGI_RECON_STATS
        if (bReconStats.size()<32) bReconStats.reserve(gpu,32);
        if (!A.reconCounting) { CU(cuMemsetD8Async(bReconStats.get(),0,32,gpu.stream)); A.reconCounting=true; }
        static const bool stats=hostOption::value("SPECTRALGI_RECON_STATS")!=nullptr;
        offline.reconStats=A.reconShare<0 || stats?bReconStats.as<unsigned>():nullptr;   // (atomics: only while needed)
        // per tile (opt-in, SPECTRALGI_RECON_TILE): counted while deciding (every path-traced tile runs it then),
        // afterwards only the flagged tiles
        const int Tn=A.tilesX*A.tilesY;
        if (reconPerTile<0) { offline.reconTileCount=nullptr; offline.tileRecon=nullptr; }
        else if (A.reconShare<0) {
            if (bReconTileCount.size()<size_t(Tn)*4) bReconTileCount.reserve(gpu,size_t(Tn)*4);
            if (A.reconTileSamples.size()!=size_t(Tn)) { A.reconTileSamples.assign(size_t(Tn),0.0); CU(cuMemsetD8Async(bReconTileCount.get(),0,size_t(Tn)*4,gpu.stream)); }
            offline.reconTileCount=bReconTileCount.as<unsigned>(); offline.tileRecon=nullptr;
        } else {
            offline.reconTileCount=nullptr;
            offline.tileRecon=A.reconTile.size()==size_t(Tn)?bReconTile.as<unsigned char>():nullptr;
        }
        if (stats && (++reconStatsIter%64)==0) {
            unsigned c[8]{}; CU(cuMemcpyDtoHAsync(c,bReconStats.get(),32,gpu.stream)); CU(cuStreamSynchronize(gpu.stream));
            std::fprintf(stderr,"[SpectralGI] reconnection: %u starts, %u reconnected (%.1f%%); failed: hero root %u, roots %u, closure %u, hero lane %u; lanes rejected %u, invisible %u\n",
                         c[0],c[1],c[0]?100.0*c[1]/c[0]:0.0,c[2],c[3],c[4],c[5],c[6],c[7]);
        }
    } else { offline.reconImage=nullptr; offline.reconOwn=nullptr; offline.reconStats=nullptr; offline.reconTileCount=nullptr; offline.tileRecon=nullptr; }
    // ---- this iteration's modes
    // Overhead per iteration outside the GPU launches (host work, the queue's reads and metrics): a fixed cost that more
    // path-traced samples per iteration amortise (adaptiveDecide)
    {
        const double now=std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now().time_since_epoch()).count();
        if (A.lastStartMs>0 && A.msGpu>0) {
            const double gap=std::max(0.0,(now-A.lastStartMs)-A.msGpu);
            if (gap<2000) A.cOverhead=A.cOverhead>0?.9*A.cOverhead+.1*gap:gap;
        }
        A.lastStartMs=now;
    }
    // Probe iterations inform the model but add no image samples. Keep the
    // selected map intact so the next image iteration can use it directly.
    const bool measuring=A.forced<0 && !A.warm && (local<A.trials || local>=A.nextMeasure);
    bool decideAfter=false;
    if(measuring) {
        A.probeMode.resize(size_t(T));
        A.probeK.resize(size_t(T));
        // Start with four bidirectional trials followed by the PT census.
        // Two PT samples measure the spread within a single iteration.
        for(int t=0;t<T;++t) {
            int m=local<4?1:0;
            if(local>=A.trials) {
                const int parity=((t%A.tilesX)+(t/A.tilesX))&1;
                m=parity==A.parity?1-A.mode[t]:2;
            }
            A.probeMode[t]=static_cast<unsigned char>(m);
            A.probeK[t]=m==0?2:1;
        }
        if(local<A.trials) decideAfter=local==A.trials-1;
        else {
            A.nextMeasure=local+1+A.period;
            decideAfter=A.parity==1;
            A.parity^=1;
        }
    }
    const auto& mode=measuring?A.probeMode:A.mode;
    const auto& k=measuring?A.probeK:A.k;
    auto& plan=A.dispatch;
    if(plan.prepare(W,H,mode,k,offline.reconImage!=nullptr,offline.tileRecon?&A.reconTile:nullptr)) {
        upload(gTileMode,mode.data(),mode.size());
        upload(gTileK,k.data(),k.size());
        if(!plan.ordered.empty()) upload(gTileList,plan.ordered.data(),plan.ordered.size()*sizeof(unsigned));
        plan.commit();
    }
    const size_t ptTiles=plan.ptTiles,bdTiles=plan.bdTiles,nRecon=plan.reconTiles;
    const double ptPixels=plan.ptPixels,bdPixels=plan.bdPixels;
    const int shift=measuring?A.probeShift:0;
    const unsigned launchRows=16u>>shift;
    // The full light pass is shared even by sparse probes. Count its
    // ordinary coverage for the MIS and budget. Charge only the camera
    // samples actually launched when estimating *per-ray* timings.
    double ptSamples=shift?0.:plan.ptSamples, bdRays=shift?0.:bdPixels;
    for(int t=0;t<T;++t) {
        if(shift && mode[t]!=2) {
            const int w=std::min(16,W-16*(t%A.tilesX)), h=std::min(16,H-16*(t/A.tilesX));
            const int rays=w*adaptiveProbes::rows(h,shift);
            if(mode[t]==1) bdRays+=rays;
            else ptSamples+=rays*k[t];
        }
        if(mode[t]==0) {
            A.ptIters[t]+=1.;
            A.ptInvK[t]+=1./k[t];
            if(offline.reconTileCount) A.reconTileSamples[t]+=k[t]*plan.pixels(unsigned(t));
        }
    }
    offline.tileMode=gTileMode.as<unsigned char>(); offline.tileK=gTileK.as<unsigned char>();
    offline.measureOnly=measuring?1:0;
    // ---- caustic merging in path-traced tiles (consistent setting; forced 2 = all PT with it, 5 = all PT without)
    const bool consistent=offline.adaptiveMerging==1 || offline.adaptiveMerging==2 || offline.adaptiveMerging==4;
    const bool causticAllowed=allowsCameraMerging();
    if (causticAllowed && (local==0 || (!A.caustics && local%64==0))) { A.caustics=true; A.causticEmpty=0; }
    const bool ptCaustics=causticAllowed && A.caustics && ptTiles!=0;
    offline.ptCaustics=ptCaustics?1:0;
    offline.causticOwned=consistent?1:0;
    // ---- launches, timed: light pass (shared by bidirectional tiles and the PT tiles' caustic merging), PT, bidirectional
    // Reuse only after the previous iteration's final event completed.
    const auto& ev=iterationEvents.get();
    const CUevent evGroup=ev[5];             // after the path-traced tiles with reconnection
    CU(cuEventRecord(ev[0],gpu.stream));
    const size_t mergePixels=size_t(bdPixels+(ptCaustics?ptPixels:0.0));
    // Light paths per pass: start at the camera-specific floor, until adaptiveDecide chooses a count
    // for the path-traced tiles' photon estimators (bidirectional tiles keep at least the per-pixel count);
    // SPECTRALGI_LIGHT_SCALE scales it (tests), SPECTRALGI_LIGHT_FIXED=1 keeps the per-pixel rule (A/B tests)
    static const double lightScale=hostOption::real("SPECTRALGI_LIGHT_SCALE",1.0);
    const size_t perPixel=adaptiveLightFloor(mergePixels,ptCaustics);
    const size_t chosen=A.lightPaths>0?std::max<size_t>(size_t(A.lightPaths),perPixel):perPixel;
    const int passPaths=int(std::clamp<double>(double(chosen)*lightScale,4096.0,1048576.0));
    if (ptCaustics) { A.invNSum+=65536.0/passPaths; ++A.invNCount; }
    if (bdTiles!=0 || ptCaustics) {
        offline.bidirMode=bdTiles==0?4:offline.adaptiveMerging==0 || offline.adaptiveMerging==3?3:1;
        const float radius=offline.mergeRadius*std::pow(float(A.vcmIterations+1),.5f*(offline.mergeAlpha-1.f));
        // volume merging (water vertices of PT tiles): 3x the surface radius, shrinking as a 3D kernel (r^3 ~ i^(alpha-1))
        // 6 (2026-11-29; was 3): coast view at 60 s, twin relMSE 3: .0365, 4: .0273, 6: .0213, 12: .0161 with the same
        // regional means; larger radii shrink slowly (i^((alpha-1)/3)) and keep shafts of light blurred longer
        // Broaden very small underwater kernels, up to a half-block at iteration one.
        // Preserve already larger user radii and the same decreasing radius schedule.
        static const float overrideScale=hostOption::value("SPECTRALGI_VOL_SCALE")?float(std::atof(hostOption::value("SPECTRALGI_VOL_SCALE"))):0.f;
        const float volScale=overrideScale>0.f?overrideScale:
            useWaterBeam()?std::clamp(.5f/offline.mergeRadius,6.f,10.f):6.f;
        offline.mediumRadius=ptCaustics?std::max(volScale*offline.mergeRadius*std::pow(float(A.vcmIterations+1),(offline.mergeAlpha-1.f)/3.f),1e-4f):0.f;
        const int lightPaths=passPaths;
        lastCausticPhotons=0;
        vcmPass(std::max(radius,1e-5f),lightPaths,false);
        if (offline.bidirMode!=3) ++A.vcmIterations;          // merging iterations: the radius schedule
        if (ptCaustics) {
            A.causticPhotons=A.causticPhotons>0?.9*A.causticPhotons+.1*lastCausticPhotons:double(lastCausticPhotons);
            A.causticEmpty=lastCausticPhotons==0?A.causticEmpty+1:0;
            if (A.causticEmpty>=8) { A.caustics=false; A.lightPaths=0; }            // no caustic light here: PT keeps those paths again
        }
    }
    if(paired) {
        // No light pass on this all-PT, non-merging trial. Time a plain
        // preview in its empty event interval. Use the same seed, guide
        // proposals and pixel list as the regular k=2 launch below.
        // The unused, zeroed photon buffer holds one ordinary candidate
        // per pixel. Do not append to the film, pilots or guide training.
        const OfflineParams keep=offline;
        offline.guideTrain=0;
        offline.reconnect=offline.reconPilot=0;
        offline.reconImage=offline.reconOwn=nullptr;
        offline.reconStats=nullptr;
        offline.tileList=gTileList.as<unsigned>();
        offline.candStats=keep.photonStats;
        offline.photonStats=offline.tileMoments=nullptr;
        for(int j=0;j<2;++j) {
            offline.ptSample=j;
            launchOffline(OTilePT,16,16,unsigned(ptTiles));
        }
        offline=keep;
    }
    CU(cuEventRecord(ev[1],gpu.stream));
    if (ptTiles!=0) {
        // One thread per (pixel,j). Looping over all k paths inside a thread
        // caused severe warp divergence. In group 0 (reconnected PT) the
        // existing fold can instead reduce four disjoint rows of samples.
        // The other estimators need their scratch or their per-j barriers.
        static const bool enableBatch=hostOption::integer("SPECTRALGI_RECON_BATCH",1)!=0;
        const bool connectedCamera=bank->compiled[CameraReconnect] && reconnectFamily()==CameraReconnect;
        const auto connect=connectedCamera?OCameraConnect:OTilePTRecon;
        const auto fold=connectedCamera?OCameraFold:OReconFold;
        const bool batch=enableBatch && plan.launches[0][1] && offline.strict &&
                         !offline.ptCaustics && !offline.heroControl && !offline.reconPilot &&
                         !(offline.adaptiveImages&2) &&
                         (offline.adaptiveMerging==0 || offline.adaptiveMerging==5);
        for (int g=0;g<2;++g) {
            offline.tileList=gTileList.as<unsigned>()+(g?nRecon:0);
            if(!g && batch) {
                const auto& prefix=plan.launches[0];
                for(int j=0;j<ADAPT_MAX_K && prefix[j];j+=reconBatch::slots) {
                    offline.ptSample=-(j+1);
                    launchOffline(connect,16,16u*reconBatch::rows(prefix.data(),j),prefix[j]);
                }
            } else for (size_t j=0;j<ADAPT_MAX_K && plan.launches[g][j];++j) {
                offline.ptSample=int(j);
                launchOffline(g==0?connect:compact?OCameraPT:OTilePT,16,launchRows,plan.launches[g][j]);
            }
            if (g==0) CU(cuEventRecord(evGroup,gpu.stream));
        }
        offline.ptSample=batch?-1:0;
        if (offline.reconImage && nRecon) {
            if(offline.tileRecon) {
                // Both splats and own estimates are written only on this
                // prefix, and all are consumed before the list can change.
                offline.tileList=gTileList.as<unsigned>();
                launchOffline(fold,16,16,unsigned(nRecon));
            } else launchOffline(fold,unsigned(W),unsigned(H));
        }
        offline.ptSample=0;
    }
    CU(cuEventRecord(ev[2],gpu.stream));
    if (bdTiles!=0) {
        offline.tileList=gTileList.as<unsigned>()+ptTiles;
        launchOffline(OTileBidir,16,launchRows,unsigned(bdTiles));
    }
    CU(cuEventRecord(ev[3],gpu.stream));
    if(offline.image) launchOffline(OAccumulate,unsigned(W),unsigned(H));
    if(offline.tileMoments) launchOffline(OTileFold,unsigned(T),1);
    std::vector<float> preview;
    if(paired) {
        launchOffline(OTileStats,unsigned(T),1);
        preview.resize(size_t(T)*ADAPT_STATS);
        CU(cuMemcpyDtoHAsync(preview.data(),gTileStats.get(),preview.size()*sizeof(float),gpu.stream));
    }
    CU(cuEventRecord(ev[4],gpu.stream)); CU(cuEventSynchronize(ev[4]));
    float msLight=0, msPT=0, msBD=0, msAll=0;
    CU(cuEventElapsedTime(&msLight,ev[0],ev[1])); CU(cuEventElapsedTime(&msPT,ev[1],ev[2])); CU(cuEventElapsedTime(&msBD,ev[2],ev[3]));
    CU(cuEventElapsedTime(&msAll,ev[0],ev[4]));
    // the path-traced tiles with the reconnection separately (their launches and samples; the rest is the plain tiles
    // and the fold)
    float msRecon=0;
    const double reconSamples=plan.reconSamples;
    if (ptTiles!=0) {
        CU(cuEventElapsedTime(&msRecon,ev[1],evGroup));
    }
    A.msGpu=msAll;
    if (measuring) { A.sumMeasureGpu+=msAll; ++A.timedMeasure; }
    else { A.sumLight+=msLight; A.sumPT+=msPT; A.sumBD+=msBD; A.sumGpu+=msAll; A.sumRecon+=msRecon; ++A.timedImage; }
    // Decide once from the cost of four BD and four PT iterations. Keep all
    // probes separate from the image, even on a short render. Neither pixel
    // brightness nor an early variance estimate controls this decision.
    if (measuring && local==7 && !usePilot && !hostOption::value("SPECTRALGI_ADAPT_TRIALS")) {
        const double expectedMs=A.sumMeasureGpu*(20./8.);
        if ((adaptiveSeconds>0 && expectedMs>=.15*1000.*adaptiveSeconds) ||
            (adaptiveSamples>0 && adaptiveSamples<=64)) {
            A.trials=12;
            A.nextMeasure=A.trials+A.period;
        }
    }
    A.sumOverhead+=A.cOverhead;
    offline.ptCaustics=0;
    auto ema=[](double& v,double x) { v=v>0?.8*v+.2*x:x; };
    // The light pass is charged to the pixels it serves, each mode at the cost of what it needs: path-traced tiles a
    // caustic-only pass (measured whenever one runs alone, per light path), bidirectional tiles the rest of the full
    // pass. (Charging by pixel share made a measuring iteration's full VCM pass for two bidirectional tiles look like
    // path-tracing cost: PT measured 2.3x its real per-sample cost and lost every decision.)
    if (ptCaustics && bdTiles==0 && msLight>0) ema(A.cCausticPath,msLight/passPaths);
    double ptLight=0;
    if (ptCaustics) ptLight=bdTiles==0?msLight:std::min<double>(msLight,A.cCausticPath*passPaths*ptPixels/double(mergePixels));
    const double bdLight=std::max(0.0,double(msLight)-ptLight);
    const double bdShare=msLight>0?bdLight/msLight:0.0;
    // costs per sample only from launches over enough tiles: a launch over a handful of tiles is dominated by its
    // fixed overhead (6 PT tiles measured 5x the per-sample cost of a full-frame PT launch)
    const size_t minTiles=std::min<size_t>(size_t(T),std::max<size_t>(8,size_t(T)/8));
    // (camera samples only: the caustic light pass is a per-iteration cost of the PT tiles, shared by their k samples)
    if (ptSamples>0 && ptTiles>=minTiles) ema(A.cPT,msPT/ptSamples);
    if (crossover && measuring && ptTiles==size_t(T) && ptSamples>0)
        A.reconPilot.record(offline.reconImage!=nullptr,msPT/ptSamples);
    if(paired && ptSamples>0) {
        // A transient clock drop on the reconnected pass must not alone
        // trigger a switch. Its recent smoothed price limits the saving.
        const double reconCost=std::min(A.cPT,msPT/ptSamples);
        const int choice=A.reconPilot.paired(T,msLight/ptSamples,reconCost,
            [&](int t,int i) { return preview[ADAPT_STATS*size_t(t)+16+i]; });
        if(choice==0) {
            A.reconOff=true;
            A.reconTiles=0;
            A.cPT=A.reconPilot.cost[0];
        }
    }
    if (offline.reconImage && A.reconShare<0) {
        A.reconPT+=ptSamples;
        if (A.reconPT>=4.0*pixels) {
            unsigned c[2]{}; std::vector<unsigned> cnt(size_t(T),0u);
            CU(cuMemcpyDtoHAsync(c,bReconStats.get(),8,gpu.stream));
            if (reconPerTile>=0) CU(cuMemcpyDtoHAsync(cnt.data(),bReconTileCount.get(),size_t(T)*4,gpu.stream));
            CU(cuStreamSynchronize(gpu.stream));
            A.reconShare=double(c[1])/A.reconPT;
            if (reconPerTile<0) {               // default: the whole job, off below 0.5% reconnected samples
                A.reconOff=A.reconShare<.005; A.reconTiles=A.reconOff?0:T;
            } else {
                // per tile (SPECTRALGI_RECON_TILE = the share of a tile's samples that must have reconnected): tiles not
                // measured (bidirectional while counting: warm-started frames) keep it; off when no measured tile
                // qualifies. Not the default: the extra launches over the few reconnecting tiles run the GPU half
                // empty (lake, 130 of 920 tiles: 0.129 vs 0.123 us per sample with every tile reconnecting, error
                // unchanged; coast likewise)
                A.reconTile.assign(size_t(T),(unsigned char)1);
                int qualified=0; A.reconTiles=0;
                for (int t=0;t<T;++t) {
                    const double n=A.reconTileSamples[size_t(t)];
                    if (n>=2.0*plan.pixels(unsigned(t))) { A.reconTile[size_t(t)]=double(cnt[size_t(t)])>=reconPerTile*n && cnt[size_t(t)]>0?1:0; qualified+=A.reconTile[size_t(t)]; }
                    A.reconTiles+=A.reconTile[size_t(t)];
                }
                A.reconOff=qualified==0;
                if (A.reconOff) A.reconTiles=0;
                else {
                    if(halo) A.reconTiles=AdaptiveDispatch::dilate(A.reconTile,A.tilesX);
                    upload(bReconTile,A.reconTile.data(),size_t(T));
                }
            }
            std::fprintf(stderr,"[SpectralGI] adaptive: %.2f%% of the path-traced samples reconnected - wavelength reconnection %s %d of %d tiles\n",
                         100.0*A.reconShare,A.reconOff?"off for this job:":"in",A.reconTiles,T);
        }
    }
    static const bool debugIt=std::getenv("SPECTRALGI_ADAPT_DEBUG")!=nullptr;
    if (debugIt && (measuring || A.imageIterations%32==0))
        std::fprintf(stderr,"[SpectralGI] adaptive it %d%s: light %.2f ms (%d paths), PT %.2f ms (%zu tiles, %.0f samples, %.4g us each; reconnection %.2f ms, %zu tiles, %.0f samples, %.4g us each), BD %.2f ms (%zu tiles), all %.2f ms, cPT %.4g us\n",
                     local,measuring?" (measuring)":"",msLight,passPaths,msPT,ptTiles,ptSamples,ptSamples>0?1e3*msPT/ptSamples:0.0,
                     msRecon,nRecon,reconSamples,reconSamples>0?1e3*msRecon/reconSamples:0.0,msBD,bdTiles,msAll,A.cPT*1e3);
    if (bdTiles>=minTiles) {
        ema(A.cBD,msBD/bdRays+msLight*bdShare/bdPixels);
        ema(A.cBDcam,msBD/bdRays);
    }
    if (bdTiles!=0 && msLight>0) { ema(A.msFullPass,msLight); A.fullPaths=passPaths; }
    offline.measureOnly=0; offline.tileList=nullptr;
    if (!measuring) A.imageIterations++;
    // ---- guides for the next iterations (frozen until then)
    if (offline.guideTrain && (fixedCamera?block.publish:it+1>=A.nextBuild)) {
        A.nextBuild=local<16?it+2:it+9;
        const unsigned chunk=1u<<16;
        for (unsigned base=0;base<Slots;base+=chunk) {
            offline.tileX=int(base);
            launchOffline(compact?OCameraBuild:OGuideBuild,chunk,1);
        }
        // Keep the previous CDF until enough distinct bins have evidence.
        if(offline.guide && A.merging!=5 && !(adaptDiag&2)) {
            sunGuide::Grid acc,cdf;
            CU(cuMemcpyDtoHAsync(acc.data(),gDiscAcc.get(),sizeof(acc),gpu.stream));
            CU(cuStreamSynchronize(gpu.stream));
            if(sunGuide::distribution(acc.data(),cdf)) {
                upload(gDiscProb,cdf.data(),sizeof(cdf));
                offline.discAlpha=A.discAlpha=.3f;
            }
        }
    }
    if (decideAfter) adaptiveDecide();
}
std::string Renderer::adaptiveSummary() const {
    if (offline.integrator!=7 || !adaptive.ready) return std::string();
    const AdaptiveState& A=adaptive;
    int bd=0; double kSum=0; int pt=0;
    for (size_t t=0;t<A.mode.size();++t) {
        const int m=A.mode[t];
        if (m) ++bd; else { ++pt; kSum+=A.k[t]; }
    }
    // SPECTRALGI_ADAPTIVE_TILES=<file>: the final decision as text, for figures. "tiles X Y", then Y rows of X
    // entries: B for a bidirectional tile, or the samples per iteration of a path-traced one.
    if (const char* path=std::getenv("SPECTRALGI_ADAPTIVE_TILES")) {
        if (std::FILE* f=std::fopen(path,"w")) {
            std::fprintf(f,"tiles %d %d\n",A.tilesX,A.tilesY);
            for (int y=0;y<A.tilesY;++y) {
                for (int x=0;x<A.tilesX;++x) {
                    const size_t t=size_t(y)*A.tilesX+x;
                    if (A.mode[t]) std::fprintf(f,"B "); else std::fprintf(f,"%d ",int(A.k[t]));
                }
                std::fprintf(f,"\n");
            }
            std::fclose(f);
        }
    }
    char line[400];
    std::snprintf(line,sizeof(line),"tile-local: %d image iterations (measuring ones excluded); tiles bidirectional %d / path traced %d"
                  " (mean %.2f samples/iteration); cost %.3g us per PT sample, %.3g us per bidirectional pixel; sun disc guided %s;"
                  " PT caustic merging %s (%.0f pure caustic photons per pass); ",
                  A.imageIterations,bd,pt,pt?kSum/pt:0.0,A.cPT*1e3,A.cBD*1e3,offline.discAlpha<1.f?"yes":"no",
                  A.caustics?"on":"off",A.causticPhotons);
    char times[300]="";
    if (A.timedImage>0) {
        const double n=A.timedImage, all=A.timedImage+A.timedMeasure;
        std::snprintf(times,sizeof(times),"; per image iteration GPU %.1f ms (light pass %.1f, PT %.1f of which reconnection tiles %.1f, bidirectional %.1f), host %.1f ms;"
                      " %d measuring iterations, %.1f ms GPU each (%.1f%% of GPU time), %d initial trials",
                      A.sumGpu/n,A.sumLight/n,A.sumPT/n,A.sumRecon/n,A.sumBD/n,all>0?A.sumOverhead/all:0.0,A.timedMeasure,
                      A.timedMeasure?A.sumMeasureGpu/A.timedMeasure:0.0,100.0*A.sumMeasureGpu/std::max(1e-9,A.sumMeasureGpu+A.sumGpu),
                      A.forced>=0 || A.warm?0:A.trials);
    }
    char recon[160]="";
    if (reconOutsideFilm) std::snprintf(recon,sizeof(recon),"; wavelength reconnection skipped (no water in primary cone)");
    else if (reconSmallView) std::snprintf(recon,sizeof(recon),"; wavelength reconnection skipped (%.1f%% air-to-water guide coverage)",100.f*reconWaterShare);
    else if (A.reconSetting>0) {
        if (A.reconShare<0) std::snprintf(recon,sizeof(recon),"; wavelength reconnection on (share not measured yet)");
        else if (A.reconOff) std::snprintf(recon,sizeof(recon),"; wavelength reconnection off (%.1f%% of path-traced samples reconnected)",100.0*A.reconShare);
        else std::snprintf(recon,sizeof(recon),"; wavelength reconnection in %d of %d tiles (%.1f%% of path-traced samples reconnected)",
                           A.reconTiles,A.tilesX*A.tilesY,100.0*A.reconShare);
    }
    char pilot[192]="";
    const auto& p=A.reconPilot;
    if(p.choice>=0)
        std::snprintf(pilot,sizeof(pilot),"; reconnection pilot on/off: variance %.4g, time %.4g, work %.4g",
                      p.loss[1]/p.loss[0],p.cost[1]/p.cost[0],p.loss[1]*p.cost[1]/(p.loss[0]*p.cost[0]));
    char survey[80]="";
    if (reconWaterShare>=0.f && !reconSmallView)
        std::snprintf(survey,sizeof(survey),"; air-to-water guide coverage %.1f%%",100.f*reconWaterShare);
    const size_t bytes=gCand.size()+gPhot.size()+gTileMom.size();
    const size_t lightBytes=gAccC.size()+gAccL.size()+gProbL.size()+gAlphaL.size()+gImp.size();
    char probes[240];
    std::snprintf(probes,sizeof(probes),"; pilot rows 1/%d, %zu decision bytes, %zu path scratch bytes, %zu iteration image bytes,"
                  " %zu light guide bytes%s",1<<A.probeShift,bytes,gPtScratch.size(),bImage.size(),
                  lightBytes,offline.cameraBlock?", scrambled camera blocks":"");
    char policy[120]="";
    if(waterCameraShare>=0.f)
        std::snprintf(policy,sizeof(policy),"camera paths (water guide %.2f%%)",waterCameraShare*100.f);
    else if(canopyCameraShare>=0.f)
        std::snprintf(policy,sizeof(policy),"camera paths (daylit canopy %.2f%%)",canopyCameraShare*100.f);
    else if(A.forced>=0)
        std::snprintf(policy,sizeof(policy),"fixed technique %d",offline.adaptiveMerging);
    return std::string(line)+(*policy?policy:A.log.empty()?"no decision yet":A.log)+times+recon+survey+pilot+probes;
}

} // namespace sgi
