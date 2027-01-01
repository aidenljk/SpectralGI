// Live frame submission. GPU allocations and denoisers live in realtime.cpp.
#include "renderer.h"
#include "live/frame_policy.h"
#include "live/history_log.h"
#include "live/raster.h"
#include "live/lamp_image.h"
#include "live/lamp_depth.h"

namespace sgi {

float Renderer::historyLength() {
    // Reference resolve increments every pixel in lockstep, even with a
    // manual gain and no meter readback. An empty frame has no history.
    if (reconstructionSource==LiveSource::None) return 0.f;
    if (lastFlags&live::Reference) return float(staticFrames)+1.f;
    collectReadbacks();
    return lastDlss ? -1.f : exposureCache[2];
}

// This frame owns no persistent resources. The mapped GL buffer stays in
// render() until all launches have been submitted, including the sky plate.
struct Renderer::LiveFrame {
    live::Settings settings;
    const CameraBlock& camera;
    unsigned next;
    CUdeviceptr out;
    size_t outputBytes;
    bool depthPlane, plate, volume;
    CUdeviceptr glow;
    Params params{};
    float frameMs{};
    bool useNrc{}, usePhotons{}, useRestir{}, useGi{};
};

double Renderer::render(GLuint pbo,int w,int h,const CameraBlock& inputCamera,int flags,int bounces,int grid,unsigned medium) {
    lastStandalone=false;
    reconstructionSource=LiveSource::None;
    LiveSource completed=LiveSource::None;
    CameraBlock camera=inputCamera;
    // Reuse the previous frame's timing fence before submitting another trace. Letting
    // three frames queue up delayed the budget signal and bunched GL presentation.
    static const int inFlight=hostOption::value("SPECTRALGI_INFLIGHT")?
        std::clamp(std::atoi(hostOption::value("SPECTRALGI_INFLIGHT")),1,3):1;
    Timer& timer=timers[rendered%inFlight];
    if (timer.submitted) {
        // Also bounds frames in flight. Never report an estimate derived from CPU submission time.
        CU(cuEventSynchronize(timer.end));
        float ms=0;
        CU(cuEventElapsedTime(&ms,timer.start,timer.end));
        lastMs=ms;
        timer.submitted=false;
    }
    flags=live::canonicalFlags(flags,shaders.mask);
    const bool spectral=(flags&SPECTRAL_WALK)!=0;
    // Older native bundles also support the spectral camera queue through
    // their full live program. Keep that fallback for both shader banks.
    selectLive(chooseLive(spectral,shaders.mask));
    if(spectral) prepareSpectralWalk(camera);
    spectralActive=spectral;
    CU(cuEventRecord(timer.start,gpu.stream));
    // DLSS replaces the OptiX denoiser in real-time frames at its configured render size.
    const bool useDlss=dlss.active && (flags&live::Denoise) && !(flags&live::Reference) && w>=dlss.minW && h>=dlss.minH && w<=dlss.maxW && h<=dlss.maxH;
    sizeFrame(w,h,!useDlss);
    flashReadback=-1.f;
    prepareStrike(camera);
    profile.mark(gpu.stream,"start");
    prepareSurface(camera);
    profile.mark(gpu.stream,"surface");
    prepareWater(camera);
    profile.mark(gpu.stream,"mesh");
    rebuildScene();
    medium=waterAtEye(camera,medium);
    selectLights(camera);
    profile.mark(gpu.stream,"scene");
    const size_t outputBytes=useDlss ? size_t(dlss.outW)*dlss.outH*4 : size_t(w)*h*4;
    MappedPbo mapping;
    CUdeviceptr out{};
    if (pbo) {
        auto pos=pbos.find(pbo);
        if (pos == pbos.end()) {
            CUgraphicsResource res{};
            CU(cuGraphicsGLRegisterBuffer(&res,pbo,CU_GRAPHICS_REGISTER_FLAGS_WRITE_DISCARD));
            try { pos=pbos.emplace(pbo,res).first; }
            catch (...) { cuGraphicsUnregisterResource(res); throw; }
        }
        out=mapping.map(pos->second,gpu.stream,outputBytes);
    } else {
        standalone.reserve(gpu,2*outputBytes+PLATE_BYTES+(raster::needsVolume(camera.data())?raster::bytes:0)
                           +(raster::needsGlow(camera.data())?raster::glowBytes:0));
        out=standalone.get();
    }
    // The depth plane follows the colour image when the PBO has room for it (Java allocates 8 B/pixel).
    const bool depthPlane=!pbo || mapping.capacity>=2*outputBytes;
    const bool plate=(int(camera[C_FEATURES])&SKY_MODEL) && (!pbo || mapping.capacity>=2*outputBytes+PLATE_BYTES);
    const bool volume=plate && raster::needsVolume(camera.data()) &&
                      (!pbo || mapping.capacity>=2*outputBytes+PLATE_BYTES+raster::bytes);
    const auto afterSky=2*outputBytes+PLATE_BYTES+(volume?raster::bytes:0);
    const CUdeviceptr glow=plate && raster::needsGlow(camera.data()) &&
            (!pbo || mapping.capacity>=2*outputBytes+PLATE_BYTES+raster::bytes+raster::glowBytes)
            ? out+afterSky : 0;
    // The fallback raygen, a rejected NGX frame and a dark pyramid all
    // produce zero glare. Never carry a highlight over from another frame.
    if (glow) CU(cuMemsetD8Async(glow,0,raster::glowBytes,gpu.stream));
    if (scene || (int(camera[C_FEATURES])&SKY_MODEL) || hdriWidth>0 || (shaders.mask&(1u<<graphics::Illuminant))) {
        LiveFrame frame{{w,h,flags,bounces,grid,medium,useDlss},camera,unsigned(rendered&1),
                        out,outputBytes,depthPlane,plate,volume,glow};
        prepareLiveView(frame,pbo!=0);
        prepareLiveInputs(frame);
        traceLiveFrame(frame);
        reconstructLiveFrame(frame);
        finishLiveFrame(frame);
        if(edgePending) {
            previousEdge^=1u;
            edgePending=false;
        }
        if(!useDlss || dlss.active) {
            completed=useDlss?LiveSource::Dlss:
                flags&live::Denoise?LiveSource::Denoised:LiveSource::Resolved;
            reconstructionGain=frame.params.dlssPreExposure;
            reconstructionStages=frame.params.shaders.mask;
        }
        historyValid=true;
    } else {
        CU(cuMemsetD8Async(out,0,depthPlane?2*outputBytes:outputBytes,gpu.stream));
        if (plate) CU(cuMemsetD8Async(out+2*outputBytes,0,PLATE_BYTES,gpu.stream));
        if (!pbo && resolved.size()>=size_t(w)*h*sizeof(F4)) { CU(cuMemsetD8Async(resolved.get(),0,size_t(w)*h*sizeof(F4),gpu.stream)); linearFrame=rendered; }
        historyValid=false;
    }
    mapping.unmap();
    CU(cuEventRecord(timer.end,gpu.stream));
    timer.submitted=true;
    if (!pbo || rendered==0) {
        CU(cuEventSynchronize(timer.end));
        float ms=0;
        CU(cuEventElapsedTime(&ms,timer.start,timer.end));
        lastMs=ms;
        timer.submitted=false;
    }
    ++rendered;
    lastFlags=flags; lastBounces=bounces; lastGrid=grid; lastMedium=medium;
    previous=camera;
    lastStandalone=!pbo;
    outputWidth=useDlss ? dlss.outW : w; outputHeight=useDlss ? dlss.outH : h;
    reconstructionSource=completed;
    return lastMs;
}

static int lampFilter() {
    static const int mode=[] {
        const char* s=hostOption::value("SPECTRALGI_LAMP_FILTER");
        return s && *s=='0'?0:s && *s=='1'?1:2;
    }();
    return mode;
}

void Renderer::prepareLiveView(LiveFrame& frame,bool interactive) {
    const auto& [w,h,flags,bounces,grid,medium,useDlss]=frame.settings;
    Params& p=frame.params;
    const auto& camera=frame.camera;
    const bool flash=live::pulse(camera);
    const live::Settings last{prevWidth,prevHeight,lastFlags,lastBounces,lastGrid,lastMedium,lastDlss};
    const bool validBeforeView=historyValid;
    historyValid=historyValid && live::canReuse(frame.settings,last,camera,previous);
    lastDlss=useDlss;
    // Wall time between completed frame submissions, including the
    // game. Headless histograms use a repeatable virtual 60 Hz clock.
    const auto meterClock=std::chrono::steady_clock::now();
    const float elapsed=lastFrameClock.time_since_epoch().count()
        ? std::chrono::duration<float,std::milli>(meterClock-lastFrameClock).count() : 1000.f/60.f;
    lastFrameClock=meterClock;
    frame.frameMs=std::clamp(elapsed,1.f,200.f);
    p.meterMs=interactive?frame.frameMs:1000.f/60.f;
    prepareSky(camera,(flags&live::Reference)!=0,useDlss?dlss.outW:w,useDlss?dlss.outH:h);
    profile.mark(gpu.stream,"sky");
    fillShared(p);
    // waterAtEye has resolved the moving surface. No program reinstall,
    // frame-history reset or change to the offline film when crossing it.
    postVariants.select(p.shaders,camera[C_UNDERWATER]>=.5f);
    // Reuse the grid's incident-light estimate for live RGB lamp
    // proposals. Fill it even in reference mode, so changing modes
    // cannot expose uninitialized or stale cell values.
    if (emitterCount) {
        lightPower.reserve(gpu,sizeof(LightPower)*LIGHT_CELLS);
        p.lightPower=lightPower.as<LightPower>();
    }
    // Only deterministic, unobstructed sky in the two interactive
    // budgets. A sensor or custom illuminant owns the full spectrum.
    p.sky.displayGlow=p.sky.glow && glowResolved && (flags&(SPECTRAL_BALANCED|SPECTRAL_FAST)) &&
                      !(p.shaders.mask&((1u<<graphics::Illuminant)|(1u<<graphics::Sensor)));
    p.entityInstance=~0u;
    for (const auto& [key, section] : sections) if (tracedEntities(key) && section.previousQuads) {
        p.entityPrevious=section.previous.as<const float>(); p.entityInstance=section.instance;
    }

    static const char* setting=hostOption::value("SPECTRALGI_STILL");
    static const bool settle=!setting || *setting!='0';
    const auto motionState=live::classify(frame.settings,last,camera,previous,historyValid,
                                          sceneChanged,terrainChanged,dlss.reset,settle);
    if(!motionState.still && (flags&live::Reference) && historyLog::enabled())
        historyLog::reset(rendered,live::Reference&last.flags && last.flags>=0?staticFrames+1:0,frame.settings,last,
                          camera,previous,validBeforeView,live::canReuse(frame.settings,last,camera,previous),
                          sceneChanged,terrainChanged);
    staticFrames=motionState.still?staticFrames+1:0;
    turnFrames=motionState.turn?turnFrames+1:0;
    sceneChanged=terrainChanged=false;
    p.staticFrames=staticFrames;
    p.photonCell=.24f;
    p.historyCap=recentChange>0 ? 8.f : 1e9f;
    if (recentChange>0) --recentChange;
    p.histogram=histogram.as<unsigned>(); p.exposure=exposureState.as<float>();
    if(flash) {
        // Do not let night gain clip the input of the reconstruction.
        // This slot starts at the default gain for the first ray and
        // receives a one-frame estimate before the display pass.
        p.exposure+=FLASH_OFFSET;
        CU(cuMemsetD32Async(exposureState.get()+FLASH_OFFSET*sizeof(float),0u,3,gpu.stream));
        flashReadback=0.f;
    }
    p.width=w; p.height=h; p.frame=int(rendered&0x7fffffffULL);
    // RGB play only. 4 keeps the old counts, 3 adjusts only the
    // counts, 2 and 1 use compensated gates with 20% and 6.5% floors.
    static const int candidates=std::clamp(hostOption::integer("SPECTRALGI_LIVE_RIS",2),1,4);
    static const bool waterSky=hostOption::integer("SPECTRALGI_WATER_SKY",0)!=0;
    static const int importance=std::clamp(hostOption::integer("SPECTRALGI_BRANCH_IMPORTANCE",7),0,7);
    p.flags=flags&~(lampImage::enabled|FORWARD_WATER|FORWARD_WATER_GI|FLAT_WATER_ONLY|(7<<21)|(7<<28));
    if (!spectralActive && !(flags&live::Reference)) {
        p.flags|=(4-candidates)<<22;
        p.flags|=importance<<28;
        if (!waterSky) p.flags|=1<<21;
    }
    if(!waterSides && !water.count) p.flags|=FLAT_WATER_ONLY;
    p.bounces=bounces; p.photonGrid=grid;
    static const bool groupGuides=hostOption::integer("SPECTRALGI_START_ORDER",1)!=0;
    p.startOrder=groupGuides;
    if(lampFilter() && p.emitterCount && !medium && !spectralActive && !(flags&live::Reference))
        p.flags|=lampImage::enabled;
    static const int guide=std::clamp(hostOption::integer("SPECTRALGI_FORWARD_WATER",2),0,2);
    if(guide && !spectralActive && !(flags&live::Reference) &&
       (unsigned(camera[C_FEATURES])&NATURAL_WATER)) {
        p.flags|=FORWARD_WATER;
        if(guide==2) p.flags|=FORWARD_WATER_GI;
    }
    if (spectralActive) {
        p.offline=offlineBlock.as<OfflineParams>();
    }
    p.tierDistance=display.tierDistance; p.tierBounces=display.tierBounces; p.coverageBand=display.coverageBand;
    p.photonMask=photonCapacity-1;
    p.historyValid=historyValid ? 1 : 0;
    p.liveMedium=medium;
    std::copy(camera.begin(),camera.end(),p.camera);
    std::copy(previous.begin(),previous.end(),p.previous);
}

void Renderer::prepareLiveInputs(LiveFrame& frame) {
    const auto& [w,h,flags,bounces,grid,medium,useDlss]=frame.settings;
    Params& p=frame.params;
    const auto& camera=frame.camera;
    const bool flash=live::pulse(camera);
    // Same condition as the device (photonCoverage / __raygen__photons): sun above the horizon.
    const float sunLength=std::sqrt(camera[14]*camera[14]+camera[15]*camera[15]+camera[16]*camera[16]);
    frame.usePhotons=(flags&live::Photons) && !(flags&live::Reference) && grid>0 && camera[17]>0.001f &&
                          sunLength>0 && camera[15]/sunLength>.025f;
    if (frame.usePhotons) {
        photons.reserve(gpu,photonCapacity*sizeof(PhotonCell));
        CU(cuMemsetD8Async(photons.get(),0,photonCapacity*sizeof(PhotonCell),gpu.stream));
        p.photons=photons.as<PhotonCell>();
    } else {
        p.flags&=~live::Photons;
    }
    p.sample=sample.as<F4>();
    if ((flags&live::Denoise) && !useDlss) {
        prepareDenoiser();
        p.albedo=albedo.as<F4>();
    }
    frame.useNrc=!flash && (flags&live::Cache) && !(flags&live::Reference) && (flags&live::Indirect) && bounces>=3 && nrcTrain;
    if (frame.useNrc) {
        if (nrcResetPending || !nrcRecords.get()) { initNrc(); nrcResetPending=false; }
        CU(cuMemsetD8Async(nrcCount.get(),0,sizeof(unsigned),gpu.stream));
        CU(cuMemsetD8Async(nrcQueryCount.get(),0,sizeof(unsigned),gpu.stream));
        p.nrcParams=nrcParams.as<float>(); p.nrcRecords=nrcRecords.as<NrcRecord>(); p.nrcCount=nrcCount.as<unsigned>();
        p.nrcQueries=nrcQueries.as<NrcQuery>(); p.nrcQueryCount=nrcQueryCount.as<unsigned>();
        // Ready after enough Adam steps (host) and enough validated training records, counted on
        // the GPU by the training kernel (looking at the sky gives none); no CPU readback involved.
        p.nrcReady=nrcSteps>=32 ? 1 : 0;
        p.nrcValid=nrcValid.as<unsigned>();
    }

    prepareLiveGuides(frame);
    if (p.shaders.mask&graphics::PostWater) {
        const size_t count=useDlss?size_t(p.outWidth)*p.outHeight:size_t(w)*h;
        postWaterPath.reserve(gpu,count*sizeof(float));
        p.waterPath=postWaterPath.as<float>();
    } else postWaterPath.clear();
    const bool spectral=spectralActive;
    // One guaranteed primary slot and an adaptive pool for deterministic
    // interface splits. The spectral estimator branches inside its walk.
    const size_t pixelsWH=size_t(w)*h;
    const size_t extras=std::min(5*pixelsWH,std::max(pixelsWH*3/2,size_t(startDemand)*5/4));
    const unsigned startCapacity=unsigned(pixelsWH+(spectral?0:extras));
    startCounter.reserve(gpu,3*sizeof(unsigned));
    accum.reserve(gpu,size_t(w)*h*sizeof(F4));
    pixelInfo.reserve(gpu,size_t(w)*h*sizeof(PixelInfo));
    CU(cuMemsetD8Async(startCounter.get(),0,3*sizeof(unsigned),gpu.stream));
    CU(cuMemsetD8Async(accum.get(),0,size_t(w)*h*sizeof(F4),gpu.stream));
    p.accum=accum.as<F4>(); p.pixelInfo=pixelInfo.as<PixelInfo>();
    if (!useDlss) {
        accumDiffuse.reserve(gpu,size_t(w)*h*sizeof(F4));
        CU(cuMemsetD8Async(accumDiffuse.get(),0,size_t(w)*h*sizeof(F4),gpu.stream));
        p.accumDiffuse=accumDiffuse.as<F4>();
    }
    if(frame.plate) p.skyPlate=reinterpret_cast<unsigned*>(frame.out+2*frame.outputBytes);
    if(frame.depthPlane) p.outputDepth=reinterpret_cast<float*>(frame.out+frame.outputBytes);
    prepareLiveReservoirs(frame);
    preparePrecipitation(p,useDlss?dlss.outW:w,useDlss?dlss.outH:h);
    // Allocate optional continuations after the required frame buffers.
    preparePathStarts(pixelsWH,startCapacity,spectral,flags);
    p.starts=startQueue.as<PathStart>(); p.startCount=startCounter.as<unsigned>(); p.startCapacity=startCapacity;
    p.lamps={};
    if(useDlss && postDisplay && (p.flags&lampImage::enabled) && lampFilter()==2 &&
       (p.hdri || p.sky.map) && (p.fog.invRange<=0.f || p.fog.alpha>=.999f)) {
        const unsigned n=lampImage::capacity(p.emitterCount,1ull*p.outWidth*p.outHeight);
        const size_t bytes=size_t(n)*sizeof(lampImage::Pixel);
        if(n && visibleLamps.reserve(gpu,bytes,true)) {
            CU(cuMemsetD8Async(visibleLamps.get(),0,bytes,gpu.stream));
            p.lamps={visibleLamps.as<lampImage::Pixel>(),n-1};
        }
    }
    upload(launchParams,&p,sizeof(p));
    profile.mark(gpu.stream,"inputs");
}

void Renderer::prepareLiveGuides(LiveFrame& frame) {
    const auto& [w,h,flags,bounces,grid,medium,useDlss]=frame.settings;
    Params& p=frame.params;
    const auto& camera=frame.camera;
    const bool flash=live::pulse(camera);
    const unsigned next=frame.next, prev=1-next;
    // The displaced interface (or a hull) can change the medium after
    // the game has supplied its fog. The eye segment already scatters in water.
    if ((flags&live::Denoise) && !(flags&live::Reference) && camera[C_UNDERWATER]<.5f) {
        p.fog=display.fog;
        if(camera[C_HORIZON]>0.f) {
            p.terrain=edges[previousEdge^unsigned(edgePending)].view(originX,originZ);
            if(!useDlss && edgePending && historyValid) {
                p.edgeChanged=1;
                p.previousTerrain=edges[previousEdge].view(originX,originZ);
            }
        }
    }
    if (useDlss) {
        // Jitter phases: 8 x (upscale factor)^2 (NVIDIA's recommendation), so every display pixel
        // receives samples at enough sub-pixel positions in every mode.
        const double scale=double(dlss.outW)/double(std::max(w,1));
        const unsigned phases=std::max(8u,unsigned(std::ceil(8.0*scale*scale)));
        const unsigned k=unsigned(rendered%phases)+1;
        const unsigned phase=unsigned(p.staticFrames)%phases;
        p.depthCycle=phase==0?-1:phase+1==phases?1:0;
        p.jitter[0]=halton(k,2); p.jitter[1]=halton(k,3);
        p.dlssOn=1; p.meterOnly=1;
        const TexArray* in[6]={&dlss.color,&dlss.diffuse,&dlss.specular,&dlss.normals,&dlss.depth,&dlss.motion};
        for (int i=0;i<6;++i) p.dlssSurface[i]=in[i]->surf;
        p.dlssOutput=dlss.output.tex; p.outWidth=dlss.outW; p.outHeight=dlss.outH;
        p.dlssPreExposure=flash && camera[C_MANUAL]<=0.f?.83f:displayScale(camera);
    } else p.dlssPreExposure=1.f;
    p.guide=guides[next].as<F4>(); p.prevGuide=guides[prev].as<F4>();
    static const char* flowSetting=hostOption::value("SPECTRALGI_WATER_MOTION");
    // Underwater, the smooth in-scattering on the eye segment and the
    // TIR image have incompatible velocities. Moving both blurred the
    // entire ceiling. Keep virtual-depth motion for a submerged camera.
    if (useDlss && postWaterMotion && water.count && camera[C_UNDERWATER]<.5f &&
        (!flowSetting || *flowSetting!='0')) {
        opticalRays[next].reserve(gpu,size_t(w)*h*sizeof(F4));
        p.guide=opticalRays[next].as<F4>();
        p.prevGuide=opticalRays[prev].as<F4>();
    } else {
        opticalRays[0].clear(); opticalRays[1].clear();
        opticalValid=false;
    }
    p.motion=motion.as<F4>();
    // Flow and world normals are only consumed by the temporal denoiser model.
    if ((flags&live::Denoise) && temporalDenoiser) { p.flow=flow.as<float>(); p.normalGuide=normalGuide.as<F4>(); }
    p.prevWidth=prevWidth; p.prevHeight=prevHeight;
    if ((flags&live::Denoise) && !useDlss) p.denoised=denoised[next].as<F4>();
    p.history=histories[next].as<F4>(); p.prevHistory=histories[prev].as<F4>();
    p.lighting=lighting.as<F4>(); p.reflectance=reflectance.as<F4>();
    p.lightingHistory=lightingHistories[next].as<F4>(); p.prevLightingHistory=lightingHistories[prev].as<F4>();
    p.resolved=resolved.as<F4>();
    p.output=reinterpret_cast<unsigned*>(frame.out);
    compositeDepth.reserve(gpu,size_t(w)*h*sizeof(float)*(useDlss?2:1));
    p.compositeDepth=compositeDepth.as<float>();
}

void Renderer::prepareLiveReservoirs(LiveFrame& frame) {
    const auto& [w,h,flags,bounces,grid,medium,useDlss]=frame.settings;
    Params& p=frame.params;
    const unsigned next=frame.next, prev=1-next;
    // ReSTIR DI buffers (real time only); the previous frame's reservoirs count if they were written at this size,
    // for this emitter table, with a valid history
    frame.useRestir=(flags&live::DirectReuse) && !(flags&live::Reference);
    // ReSTIR GI needs GI with at least two scattering vertices (x2 does light sampling)
    // A plugin may couple both directions of the scattering event. Its diffuse
    // term then has no reusable outgoing factor. The ordinary GI walk evaluates
    // it for this camera path. Proposal-only edits still use the reservoirs.
    const bool reusable=!(shaders.mask&graphics::ScatteringStages);
    frame.useGi=(flags&live::IndirectReuse) && !(flags&live::Reference) && (flags&live::Indirect) && bounces>=2 && reusable;
    if (!frame.useGi) p.flags&=~live::IndirectReuse;
    if (frame.useRestir || frame.useGi) {
        const size_t px=size_t(w)*h;
        restirHit.reserve(gpu,px*16);
        for (int i=0;i<2;++i) { restirGeom[i].reserve(gpu,px*sizeof(F4)); restirNormal[i].reserve(gpu,px*sizeof(F4)); }
        p.restirHit=restirHit.as<unsigned>();
        p.restirGeom=restirGeom[next].as<F4>(); p.restirPrevGeom=restirGeom[prev].as<F4>();
        p.restirNormal=restirNormal[next].as<F4>(); p.restirPrevNormal=restirNormal[prev].as<F4>();
    }
    if (frame.useGi) {
        const size_t px=size_t(w)*h;
        giCandidate.reserve(gpu,px*sizeof(ReservoirGI));
        for (int i=0;i<2;++i) giReservoir[i].reserve(gpu,px*sizeof(ReservoirGI));
        giThroughput.reserve(gpu,px*sizeof(F4));
        CU(cuMemsetD8Async(giThroughput.get(),0,px*sizeof(F4),gpu.stream));
        p.giCandidate=giCandidate.as<ReservoirGI>(); p.giThroughput=giThroughput.as<F4>();
        p.giCurrent=giReservoir[next].as<ReservoirGI>(); p.giPrev=giReservoir[prev].as<ReservoirGI>();
        // a changed bounce count changes x2's radiance: the previous reservoirs do not carry over
        p.giPrevValid=giPrevOk && historyValid && prevWidth==w && prevHeight==h && giBounces==bounces ? 1 : 0;
        auto envf=[](const char* n,double d) { return hostOption::real(n,d); };
        // default 3: temporal + spatial reuse of previous-frame reservoirs (pairwise MIS), 1 neighbour within 16 px,
        // confidence cap 20. GPU at 853x533 (gallery): GI pass .38 ms without reuse, .89 temporal, 1.28 + 1 neighbour,
        // 1.70 + 2, 2.18 + 3; the walk +.1 ms. Per-frame error (GiCheck room) .82 temporal, .51 + 1, .45 + 2, .43 + 3.
        static const int giMode=int(envf("SPECTRALGI_GI_MODE",3));
        static const float giCap=float(envf("SPECTRALGI_GI_CAP",20)), giRadius=float(envf("SPECTRALGI_GI_RADIUS",16));
        static const int giNeigh=int(envf("SPECTRALGI_GI_NEIGH",1));
        p.giMode=giMode; p.giCap=giCap; p.giRadius=giRadius; p.giNeighbours=std::clamp(giNeigh,0,8);
        giBounces=bounces;
    }
    if (frame.useRestir) {
        const size_t px=size_t(w)*h;
        // A single-frame estimator benefits most from a long temporal chain. Under Ray
        // Reconstruction, repeatedly shading the same occluded point leaves persistent specks.
        // Use bounded history, permuted reprojection and stratified CDFs on that path only.
        static const char* setting=hostOption::value("SPECTRALGI_RESTIR_MODE");
        const int restirMode=setting?std::atoi(setting):(useDlss?(12|64|128|256):12);
        restirSpatial=(restirMode&16)!=0;
        for (int i=0;i<2;++i) {
            restirTemporal[i].reserve(gpu,px*sizeof(ReservoirDI));
            if (restirSpatial) restirFinal[i].reserve(gpu,px*sizeof(ReservoirDI));
        }
        p.restirTemporal=restirTemporal[next].as<ReservoirDI>();
        p.restirFinal=(restirSpatial?restirFinal[next]:restirTemporal[next]).as<ReservoirDI>();
        // the next frame's temporal reuse reads this frame's temporal reservoirs (mode 32) or its final ones
        p.restirPrev=((restirMode&32) || !restirSpatial?restirTemporal[prev]:restirFinal[prev]).as<ReservoirDI>();
        p.restirPrevValid=restirPrevOk && historyValid && prevWidth==w && prevHeight==h ? 1 : 0;
        p.restirMode=restirMode;
        auto envf=[](const char* n,double d) { return hostOption::real(n,d); };
        static const int cand=int(envf("SPECTRALGI_RESTIR_CAND",4)), neigh=int(envf("SPECTRALGI_RESTIR_NEIGH",4));
        static const float radius=float(envf("SPECTRALGI_RESTIR_RADIUS",24)), cap=float(envf("SPECTRALGI_RESTIR_CAP",20));
        p.restirCandidates=std::clamp(cand,1,32); p.restirNeighbours=std::clamp(neigh,0,8);
        static const bool explicitCap=hostOption::value("SPECTRALGI_RESTIR_CAP")!=nullptr;
        p.restirRadius=radius; p.restirCap=explicitCap || !(restirMode&64)?cap:4.f;
    } else p.flags&=~live::DirectReuse;
}

void Renderer::traceLiveFrame(LiveFrame& frame) {
    const auto& [w,h,flags,bounces,grid,medium,useDlss]=frame.settings;
    Params& p=frame.params;
    const auto& camera=frame.camera;
    const auto startCapacity=p.startCapacity;
    const bool spectral=spectralActive;
    // The environment (8K texels) and its sampling CDF are rebaked only when the sun,
    // moon, weather, sky colour or HDRI changed.
    // The table only steers sampling (radiance is evaluated exactly), so small sun motion keeps it.
    const auto q=[](float v,float step) { return std::round(v/step)*step; };
    const std::array<float,12> key{q(camera[14],.004f),q(camera[15],.004f),q(camera[16],.004f),q(camera[17],.01f),
                                   q(camera[20],.01f),q(camera[21],.01f),q(camera[22],.01f),q(camera[24],.01f),
                                   q(camera[25],.01f),camera[29],camera[30],float(hdriWidth)};
    if (!envBaked || key!=envKey) {
        launch(EnvBake,ENV_W,ENV_H);
        launch(EnvRows,ENV_H,1);
        launch(EnvMarginal,ENV_H,1);
        envKey=key; envBaked=true;
    }
    profile.mark(gpu.stream,"env");
    if (lightGridDirty) {
        launch(LightGrid,LIGHT_GRID,LIGHT_GRID*LIGHT_GRID*LIGHT_LEVELS);
        lightGridDirty=false;
    }
    if (frame.usePhotons) launch(Photons,grid,grid);
    profile.mark(gpu.stream,"lights+photons");
    if (p.waterPath) {
        launch(WaterPath,useDlss?p.outWidth:w,useDlss?p.outHeight:h);
        profile.mark(gpu.stream,"post water guide");
    }
    launch(Camera,w,h);
    if (p.flags&lampImage::enabled) launch(LampImage,lampImage::samples*p.emitterCount,1);
    profile.mark(gpu.stream,"camera");
    if (frame.useRestir) { if (restirSpatial) launch(Restir,w,h); restirPrevOk=true; profile.mark(gpu.stream,"restir"); }
    else restirPrevOk=false;
    // Two builds of the walk: the ReSTIR GI bookkeeping in every path cost 0.8 ms (water view, 853x533) with GI off.
    if (spectral) {
        launchOffline(OSpectral,startCapacity,1);
        auto& split=offline.transmission;
        if(split.capacity) {
            profile.mark(gpu.stream,"walk.packet");
            launchOffline(OTransmit,4*split.capacity,1);
            profile.mark(gpu.stream,"walk.transmit");
            split.phase=TransmissionQueue::Pool;
            launchOffline(OTransmit,4*split.capacity,1);
            profile.mark(gpu.stream,"walk.pool");
            split.phase=TransmissionQueue::Reflect;
            launchOffline(OSpectral,split.capacity,1);
        }
    } else launch(frame.useGi?WalkGi:Walk,startCapacity,1);
    profile.mark(gpu.stream,spectral && offline.transmission.capacity?"walk.reflect":"walk");
    if (frame.useGi) { launch(RestirGi,w,h); giPrevOk=true; profile.mark(gpu.stream,"restir-gi"); }
    else giPrevOk=false;
    // The cache learns and predicts radiance in display units (x the current exposure): its relative loss has an
    // absolute floor (.01), so in raw units every night scene (radiance ~1e-6) sat far below it - the cache could not
    // tell moonlight from no light, and the dark-adapted eye showed its error as light in a sealed room.
    float nrcScale=displayScale(camera);
    if (frame.useNrc && nrcInfer) {
        // Complete radiance before the finish pass applies the terrain fade and DLSS pre-exposure.
        CUdeviceptr P=nrcParams.get(), Q=nrcQueries.get(), QC=nrcQueryCount.get(), S=accum.get();
        void* args[]={&P,&Q,&QC,&S,&nrcScale};
        const unsigned queries=std::min<unsigned>(unsigned(w)*unsigned(h),NRC_QUERY_CAPACITY);
        CU(cuLaunchKernel(nrcInfer,(queries+127)/128,1,1,128,1,1,0,gpu.stream,args,nullptr));
        profile.mark(gpu.stream,"nrc-infer");
    }
    launch(Finish,w,h);
    profile.mark(gpu.stream,"finish");
    if (p.rain.pixels) {
        launchPrecipitation(p);
        profile.mark(gpu.stream,"precipitation");
    }
    if (frame.useNrc) {
        // Train on this frame's records, then one Adam step (bias-corrected).
        CUdeviceptr P=nrcParams.get(), G=nrcGrads.get(), M=nrcMoment.get(), Vv=nrcVariance.get();
        CUdeviceptr R=nrcRecords.get(), C=nrcCount.get(), Vd=nrcValid.get();
        void* train[]={&P,&G,&R,&C,&Vd,&nrcScale};
        CU(cuLaunchKernel(nrcTrain,NRC_CAPACITY/128,1,1,128,1,1,0,gpu.stream,train,nullptr));
        ++nrcSteps;
        float rate=.005f, bias1=1-std::pow(.9f,float(nrcSteps)), bias2=1-std::pow(.99f,float(nrcSteps));
        void* adam[]={&P,&G,&M,&Vv,&rate,&bias1,&bias2};
        CU(cuLaunchKernel(nrcAdam,(NRC_PARAMS+255)/256,1,1,256,1,1,0,gpu.stream,adam,nullptr));
        profile.mark(gpu.stream,"nrc-train");
    }
}

void Renderer::reconstructLiveFrame(LiveFrame& frame) {
    const auto& [w,h,flags,bounces,grid,medium,useDlss]=frame.settings;
    Params& p=frame.params;
    const auto& camera=frame.camera;
    if (!useDlss) { launch(Resolve,w,h); linearFrame=rendered; }   // DLSS meters exposure in Display
    profile.mark(gpu.stream,"resolve");
    if (useDlss) {
        if (p.guide) waterMotionPass(p);
        NgxbInputs in{};
        in.color=dlss.color.tex; in.output=dlss.output.surf; in.depth=dlss.depth.tex; in.motion=dlss.motion.tex;
        in.diffuseAlbedo=dlss.diffuse.tex; in.specularAlbedo=dlss.specular.tex;
        in.normals=dlss.normals.tex; in.roughness=dlss.normals.tex;
        // NGX wants the projection jitter: rays start at pixel + j, so the image content moves by
        // -(j - 0.5) relative to the pixel grid (NVIDIA's CUDA RR sample converts it the same way).
        // (Measured: static-image frame-to-frame change 0.70 vs 11.5 with the opposite sign.)
        // Inputs are stored top down (NGX convention), so the vertical jitter changes sign.
        in.jitterX=.5f-p.jitter[0]; in.jitterY=p.jitter[1]-.5f;
        static const int jitterFlip=hostOption::integer("SPECTRALGI_JITTER_FLIP",0);   // tests
        if (jitterFlip&1) in.jitterX=-in.jitterX;
        if (jitterFlip&2) in.jitterY=-in.jitterY;
        in.frameMs=frame.frameMs; in.preExposure=p.dlssPreExposure;
        in.reset=(dlss.reset || !historyValid) ? 1 : 0;
        in.renderWidth=unsigned(w); in.renderHeight=unsigned(h);
        cameraMatrices(camera,in.worldToView,in.viewToClip);
        static const bool dlssLog=std::getenv("SPECTRALGI_DLSS_LOG")!=nullptr;   // tests: per-frame DLSS inputs
        if (dlssLog) {
            int at=-1; float most=0.f;
            for (int i=0;i<CAMERA_FLOATS;++i) if (i!=18 && std::abs(camera[i]-previous[i])>most) { most=std::abs(camera[i]-previous[i]); at=i; }
            std::fprintf(stderr,"[dlss] frame %llu %dx%d jitter %.3f %.3f reset %d ms %.1f camera delta %g at %d pos %.5f %.5f %.5f still %d\n",
                         (unsigned long long)rendered,w,h,in.jitterX,in.jitterY,in.reset,in.frameMs,most,at,camera[0],camera[1],camera[2],p.staticFrames);
        }
        // NGX evaluates on the legacy default stream, which does not wait for our non-blocking stream: without this
        // it read the colour / guides while the camera and finish passes of this frame were still writing them, i.e.
        // partly the previous frame's samples with this frame's jitter. Preset F (RR2) then followed the jitter in
        // a still view (in game, under load: walls shifted ~1 px back and forth, correlation -0.97 with the jitter;
        // headless, with an idle GPU, the race rarely hit). SPECTRALGI_NGX_PRE=0 turns the wait off (tests).
        static const bool ngxPre=hostOption::integer("SPECTRALGI_NGX_PRE",1)!=0;
        if (ngxPre) {
            if (!ngxInputs) CU(cuEventCreate(&ngxInputs,CU_EVENT_DISABLE_TIMING));
            CU(cuEventRecord(ngxInputs,gpu.stream));
            CU(cuStreamWaitEvent(CU_STREAM_LEGACY,ngxInputs,0));
        }
        const bool evaluated=dlss.evaluate(&in)!=0;
        dlss.reset=false;
        // NGX's CUDA evaluation is not ordered with our (non-blocking) stream: the display pass read its output
        // while it was still being written - in a pan, one frame in ~6 showed one half of the image from the
        // previous frame (a tear across the middle; measured per band, never with the OptiX denoiser). Our
        // stream now waits for the work NGX queued on the legacy default stream (SPECTRALGI_NGX_SYNC: 1 that,
        // 2 a full context synchronisation, 0 none - tests).
        static const int ngxSync=hostOption::integer("SPECTRALGI_NGX_SYNC",1);
        if (evaluated && ngxSync==1) {
            if (!ngxDone) CU(cuEventCreate(&ngxDone,CU_EVENT_DISABLE_TIMING));
            CU(cuEventRecord(ngxDone,CU_STREAM_LEGACY));
            CU(cuStreamWaitEvent(gpu.stream,ngxDone,0));
        } else if (evaluated && ngxSync==2) CU(cuCtxSynchronize());
        profile.mark(gpu.stream,"dlss-eval");
        if (evaluated) {
            runDisplay(p,dlss.outW,dlss.outH,true,frame.glow);
            // Correct the GL plane only. No depth feedback into guide
            // reconstruction, the jitter cycle, or the light transport.
            static const bool depthTest=hostOption::integer("SPECTRALGI_LAMP_DEPTH",1)!=0;
            if (depthTest && p.lamps.cells && p.outputDepth && p.compositeDepth) {
                const auto n=p.lamps.mask+1;
                launch(LampImage,n/lampImage::depthRows,lampImage::depthRows);
            }
        } else {
            // This frame has no defined DLSS output: show the vanilla frame (alpha 0), then the
            // next frames use the OptiX denoiser.
            dlss.status=dlss.message();
            dlss.active=false;
            std::fprintf(stderr,"[SpectralGI] %s; falling back to the OptiX denoiser\n",dlss.status.c_str());
            CU(cuMemsetD8Async(frame.out,0,frame.depthPlane?2*frame.outputBytes:frame.outputBytes,gpu.stream));
        }
        profile.mark(gpu.stream,"display");
    } else if (flags&live::Denoise) {
        denoise(resolved,frame.next,historyValid);
        runDisplay(p,w,h,false,frame.glow);
        profile.mark(gpu.stream,"optix-denoise+display");
    } else if(p.shaders.mask&graphics::PostReads) {
        launch(Display,w,h);
    }
    if (frame.plate) launch(SkyPlate,PLATE_W,frame.volume?2*PLATE_H:PLATE_H);
}

void Renderer::finishLiveFrame(LiveFrame& frame) {
    auto& p=frame.params;
    const auto& camera=frame.camera;
    const bool flash=live::pulse(camera);
    static const bool exposureLog=std::getenv("SPECTRALGI_EXPOSURE_LOG")!=nullptr;   // measurement only (synchronises)
    if (exposureLog && rendered%60==0) {
        unsigned votes[EXPOSURE_BINS];
        CU(cuStreamSynchronize(gpu.stream));
        CU(cuMemcpyDtoH(votes,histogram.get(),sizeof votes));
        std::fprintf(stderr,"[SpectralGI] meter votes");
        for (unsigned v:votes) std::fprintf(stderr," %u",v);
        std::fprintf(stderr,"\n");
    }
    if (flash) {
        // Manual gain and raw/debug views may still cast histogram votes.
        CU(cuMemsetD8Async(histogram.get(),0,histogram.size(),gpu.stream));
    } else if (postExposure) {
        CUdeviceptr bins=histogram.get(), state=exposureState.get();
        float ev=camera[C_EV];
        void* args[]={&bins,&state,&ev,&p.meterMs};
        CU(cuLaunchKernel(postExposure,1,1,1,32,1,1,0,gpu.stream,args,nullptr));
    } else launch(Exposure,1,1);
    if (exposureLog && rendered%60==0) {
        float s[3];
        CU(cuStreamSynchronize(gpu.stream));
        CU(cuMemcpyDtoH(s,exposureState.get(),sizeof s));
        std::fprintf(stderr,"[SpectralGI] exposure %.4g metered mean %.4g\n",s[0],s[1]);
    }
    collectReadbacks();
    Readback& slot=exposureSlots[rendered&1];
    if (!slot.pending) {
        CU(cuMemcpyDtoHAsync(slot.host,exposureState.get(),sizeof(float)*3,gpu.stream));
        CU(cuMemcpyDtoHAsync(slot.host+3,startCounter.get()+sizeof(unsigned),sizeof(unsigned),gpu.stream));   // walk-queue demand
        CU(cuEventRecord(slot.done,gpu.stream));
        slot.frame=rendered; slot.pending=true; slot.spectral=spectralActive;
        slot.capacity=offline.transmission.capacity;
    }
    profile.mark(gpu.stream,"exposure");
    profile.finish();
}

} // namespace sgi
