// Live resources, denoisers, display passes and asynchronous readbacks.
#include "renderer.h"
#include "runtime_library.h"
#include "display.h"
#include "live/water_motion.cuh"
#include "live/raster.h"
#include "host_option.h"

namespace sgi {

// Only DLSS with an active wave mesh needs the optical ray history. A
// change of dimensions, media, scene origin or DLSS feature invalidates
// it. At frozen time only translation can change optical parallax.
void Renderer::waterMotionPass(const Params& p) {
    // Curvature resolves broad swells even when the first surface is far
    // behind a pane. Mode 1 retains the earlier footprint-only cutoff.
    static const int mode=hostOption::integer("SPECTRALGI_WATER_MOTION",2);
    const float dt=p.camera[C_TIME]-p.previous[C_TIME];
    const bool translation=mode>1 && dt==0.f &&
        (p.camera[0]!=p.previous[0] || p.camera[1]!=p.previous[1] || p.camera[2]!=p.previous[2]);
    if (opticalValid && p.historyValid && !dlss.reset && p.prevWidth==p.width && p.prevHeight==p.height &&
        ((dt>0.f && dt<.13f) || translation)) {
        waterMotion::Map a{p.guide,p.prevGuide,p.pixelInfo,p.dlssSurface[4],p.dlssSurface[5],p.width,p.height,{},{}};
        a.mode=mode;
        std::copy_n(p.camera,14,a.cur.c);
        std::copy_n(p.previous,14,a.prev.c);
        a.cur.jx=p.jitter[0]; a.cur.jy=p.jitter[1];
        a.prev.jx=opticalJitter[0]; a.prev.jy=opticalJitter[1];
        void* args[]={&a};
        CU(cuLaunchKernel(postWaterMotion,(p.width+15)/16,(p.height+15)/16,1,16,16,1,0,gpu.stream,args,nullptr));
        profile.mark(gpu.stream,"water-motion");
    }
    opticalJitter[0]=p.jitter[0]; opticalJitter[1]=p.jitter[1];
    opticalValid=true;
}

void Renderer::sizeFrame(int w,int h,bool classic) {
    prevWidth=width; prevHeight=height;
    if (!classic) {
        // DLSS keeps its own history: the classic buffers (~200 B per render pixel) are released.
        for (Buffer* b : {&sample,&lighting,&reflectance,&resolved,&motion,&normalGuide,&flow,&albedo,
                          &guides[0],&guides[1],&histories[0],&histories[1],&lightingHistories[0],&lightingHistories[1],
                          &denoised[0],&denoised[1],&internalGuide[0],&internalGuide[1],&denoiseState,&denoiseScratch}) b->clear();
        denoiseWidth=denoiseHeight=0;    // the OptiX denoiser is set up again if it is used later
        width=w; height=h;
        return;
    }
    if (w==width && h==height && sample.size()>=size_t(w)*h*sizeof(F4)) return;
    displayHistory.clear();
    size_t bytes=size_t(w)*h*sizeof(F4);
    // Guides and histories keep their contents across dynamic-resolution steps (the
    // resolve reprojects with the previous frame's size); only a reallocation loses them.
    for (int i=0;i<2;++i)
        if (bytes>guides[i].size() || bytes>histories[i].size() || bytes>lightingHistories[i].size()) historyValid=false;
    sample.reserve(gpu,bytes);
    lighting.reserve(gpu,bytes);
    reflectance.reserve(gpu,bytes);
    resolved.reserve(gpu,bytes);
    motion.reserve(gpu,bytes);
    normalGuide.reserve(gpu,bytes);
    flow.reserve(gpu,size_t(w)*h*2*sizeof(float));
    for (int i=0;i<2;++i) {
        guides[i].reserve(gpu,bytes);
        histories[i].reserve(gpu,bytes);
        lightingHistories[i].reserve(gpu,bytes);
    }
    width=w; height=h;
}
void Renderer::prepareDenoiser() {
    if (denoiseWidth==width && denoiseHeight==height) return;
    if (!denoiser) {
        // Temporal model with albedo + world normal + flow guides; HDR model only as a
        // fallback for drivers without it.
        // Default: HDR model with albedo guide (best in motion in QA). The temporal model
        // (world normal + flow guides) is opt-in via SPECTRALGI_DENOISER=temporal.
        OptixDenoiserOptions options{};
        options.guideAlbedo=1;
        options.denoiseAlpha=OPTIX_DENOISER_ALPHA_MODE_COPY;
        char mode[16]{};
        const bool wantTemporal=GetEnvironmentVariableA("SPECTRALGI_DENOISER",mode,sizeof(mode))>0 && std::strcmp(mode,"temporal")==0;
        options.guideNormal=wantTemporal ? 1u : 0u;
        temporalDenoiser=wantTemporal &&
            optixDenoiserCreate(optix,OPTIX_DENOISER_MODEL_KIND_TEMPORAL,&options,&denoiser)==OPTIX_SUCCESS;
        if (!temporalDenoiser) {
            options.guideNormal=0;
            OX(optixDenoiserCreate(optix,OPTIX_DENOISER_MODEL_KIND_HDR,&options,&denoiser));
        }
    }
    OptixDenoiserSizes sizes{};
    OX(optixDenoiserComputeMemoryResources(denoiser,width,height,&sizes));
    denoiseState.reserve(gpu,sizes.stateSizeInBytes);
    denoiseScratch.reserve(gpu,sizes.withoutOverlapScratchSizeInBytes);
    albedo.reserve(gpu,size_t(width)*height*sizeof(F4));
    for (auto& d : denoised) d.reserve(gpu,size_t(width)*height*sizeof(F4));
    guidePixelBytes=sizes.internalGuideLayerPixelSizeInBytes;
    if (guidePixelBytes) for (auto& g : internalGuide) {
        g.reserve(gpu,size_t(width)*height*guidePixelBytes);
        CU(cuMemsetD8Async(g.get(),0,g.size(),gpu.stream));
    }
    denoiseValid=false;
    OX(optixDenoiserSetup(denoiser,gpu.stream,width,height,denoiseState.get(),denoiseState.size(),
                          denoiseScratch.get(),denoiseScratch.size()));
    denoiseWidth=width; denoiseHeight=height;
}
void Renderer::denoise(const Buffer& color,unsigned next,bool temporal) {
    const auto image=[this](const Buffer& target,unsigned pixel,OptixPixelFormat format) {
        return OptixImage2D{target.get(),unsigned(width),unsigned(height),unsigned(width*pixel),pixel,format};
    };
    const auto rgba=[&](const Buffer& target) { return image(target,sizeof(F4),OPTIX_PIXEL_FORMAT_FLOAT4); };
    temporal=temporal && temporalDenoiser && denoiseValid;
    OptixDenoiserParams settings{};
    settings.blendFactor=.02f;
    settings.temporalModeUsePreviousLayers=temporal ? 1u : 0u;
    OptixDenoiserGuideLayer aux{};
    aux.albedo=rgba(albedo);
    if (temporalDenoiser) {
        aux.normal=rgba(normalGuide);
        aux.flow=image(flow,2*sizeof(float),OPTIX_PIXEL_FORMAT_FLOAT2);
    }
    if (guidePixelBytes) {
        aux.previousOutputInternalGuideLayer=image(internalGuide[1-next],unsigned(guidePixelBytes),OPTIX_PIXEL_FORMAT_INTERNAL_GUIDE_LAYER);
        aux.outputInternalGuideLayer=image(internalGuide[next],unsigned(guidePixelBytes),OPTIX_PIXEL_FORMAT_INTERNAL_GUIDE_LAYER);
    }
    OptixDenoiserLayer layer{};
    layer.input=rgba(color);
    // First frame of a sequence: the noisy input stands in for the previous output.
    layer.previousOutput=temporal ? rgba(denoised[1-next]) : rgba(color);
    layer.output=rgba(denoised[next]);
    OX(optixDenoiserInvoke(denoiser,gpu.stream,&settings,denoiseState.get(),denoiseState.size(),
                           &aux,&layer,1,0,0,denoiseScratch.get(),denoiseScratch.size()));
    denoiseValid=true;
}
void Renderer::launch(Program program,unsigned w,unsigned h) {
    require(live->groups[program]!=nullptr,"requested a live-only pass on the offline renderer");
    OX(optixLaunch(live->handle,gpu.stream,launchParams.get(),sizeof(Params),&live->tables[program],w,h,1));
}
// Linear RGB, top row = zenith. Normalized so the clamped upper hemisphere averages
// like the procedural noon sky; the HDRI's own sun is clamped because Minecraft's
// time-of-day sun provides direct light and shadows.
void Renderer::loadNrc(const char* ptx) {
    CU(cuModuleLoadDataEx(&nrcModule,ptx,0,nullptr,nullptr));
    CU(cuModuleGetFunction(&nrcTrain,nrcModule,"nrcTrain"));
    CU(cuModuleGetFunction(&nrcAdam,nrcModule,"nrcAdam"));
    CU(cuModuleGetFunction(&nrcInfer,nrcModule,"nrcInfer"));
}
// Hash features near zero, MLP weights Glorot-uniform, Adam state cleared.
void Renderer::initNrc() {
    std::vector<float> init(NRC_PARAMS);
    std::mt19937 rng(1234);
    std::uniform_real_distribution<float> unit(-1.f,1.f);
    for (int i=0;i<NRC_HASH_PARAMS;++i) init[i]=1e-4f*unit(rng);
    const auto layer=[&](int w,int b,int in,int out) {
        const float limit=std::sqrt(6.f/(in+out));
        for (int i=0;i<in*out;++i) init[w+i]=limit*unit(rng);
        for (int i=0;i<out;++i) init[b+i]=0;
    };
    layer(NRC_W1,NRC_B1,NRC_INPUTS,NRC_HIDDEN);
    layer(NRC_W2,NRC_B2,NRC_HIDDEN,NRC_HIDDEN);
    layer(NRC_W3,NRC_B3,NRC_HIDDEN,NRC_OUTPUTS);
    upload(nrcParams,init.data(),init.size()*sizeof(float));
    for (Buffer* b : {&nrcGrads,&nrcMoment,&nrcVariance}) {
        b->reserve(gpu,NRC_PARAMS*sizeof(float));
        CU(cuMemsetD8Async(b->get(),0,NRC_PARAMS*sizeof(float),gpu.stream));
    }
    nrcRecords.reserve(gpu,NRC_CAPACITY*sizeof(NrcRecord));
    nrcCount.reserve(gpu,sizeof(unsigned));
    nrcQueries.reserve(gpu,NRC_QUERY_CAPACITY*sizeof(NrcQuery));
    nrcQueryCount.reserve(gpu,sizeof(unsigned));
    nrcValid.reserve(gpu,sizeof(unsigned));
    CU(cuMemsetD8Async(nrcValid.get(),0,sizeof(unsigned),gpu.stream));
    nrcSteps=0;
}
bool Renderer::configureDlss(int outW,int outH,int quality,int* sizes) {
    if(reconstructionSource==LiveSource::Dlss &&
       (outW!=dlss.outW || outH!=dlss.outH || quality!=dlss.quality || !dlss.active))
        reconstructionSource=LiveSource::None;
    if(outW<=0 || outH<=0) {
        if(dlss.session) {
            CU(cuStreamSynchronize(gpu.stream));
            dlss.release();
        } else if(dlss.tried) dlss.shutdown();
        dlss.status="DLSS off";
        return false;
    }
    require(outW<=32768 && outH<=32768 && quality>=0 && quality<=5,"Invalid DLSS resolution or quality");
    if (!dlss.tried) {
        dlss.tried=true;
        std::wstring folder;
        try {
            folder=LibraryLoad::folder();
            LibraryLoad get("ngxbridge.dll");
            NgxbQuery query{};
            get(query,"ngxb_query");
            if(!query(NgxbApi::Revision,sizeof(dlss.api),&dlss.api))
                throw std::runtime_error("Incompatible DLSS bridge. Rebuild with --ngx.");
            dlss.dll=get.commit();
        } catch (const std::exception& e) {
            dlss.status=e.what();
            return false;
        }
        const std::wstring logs=folder+L"\\ngx";
        CreateDirectoryW(logs.c_str(),nullptr);
        char error[512]{};
        dlss.session=dlss.api.open(gpu.context,gpu.stream,folder.c_str(),logs.c_str(),error,sizeof(error));
        dlss.status=dlss.session?dlss.message():error;
    }
    if(!dlss.session) return false;
    const auto report=[&] {
        const int v[6]={dlss.renderW,dlss.renderH,dlss.minW,dlss.minH,dlss.maxW,dlss.maxH};
        std::copy(v,v+6,sizes);
    };
    if (dlss.active && outW==dlss.outW && outH==dlss.outH && quality==dlss.quality) { report(); return true; }
    unsigned optW=0,optH=0,minW=0,minH=0,maxW=0,maxH=0;
    CU(cuStreamSynchronize(gpu.stream));
    dlss.release();
    if (!dlss.api.optimal(dlss.session,unsigned(outW),unsigned(outH),quality,&optW,&optH,&minW,&minH,&maxW,&maxH) || !optW || !optH) {
        dlss.status=dlss.message();
        return false;
    }
    // Ray Reconstruction accepts no smaller render size within a mode (Performance spans its optimum
    // up to native, Ultra Performance only its optimum), so frame-time control switches modes
    // (Java side) and every feature renders at its mode's optimum.
    minW=maxW=optW; minH=maxH=optH;
    const unsigned w=optW, h=optH;
    if(!dlss.api.create(dlss.session,w,h,unsigned(outW),unsigned(outH),quality)) {
        dlss.status=dlss.message();
        dlss.release();
        return false;
    }
    // The old feature was released before allocating the replacement.
    // Free partially created arrays as well if resizing runs out of memory.
    try {
        dlss.color.create(w,h,4,true); dlss.diffuse.create(w,h,4,true); dlss.specular.create(w,h,4,true);
        dlss.normals.create(w,h,4,true); dlss.depth.create(w,h,1,true); dlss.motion.create(w,h,2,true);
        dlss.output.create(outW,outH,4,true);
    } catch(...) {
        dlss.release();
        throw;
    }
    dlss.active=true; dlss.reset=true;
    dlss.outW=outW; dlss.outH=outH; dlss.quality=quality; dlss.renderW=int(optW); dlss.renderH=int(optH);
    dlss.minW=int(minW); dlss.minH=int(minH); dlss.maxW=int(maxW); dlss.maxH=int(maxH);
    dlss.status="DLSS Ray Reconstruction "+std::to_string(optW)+"x"+std::to_string(optH)+" -> "+
                std::to_string(outW)+"x"+std::to_string(outH);
    report();
    return true;
}
// RGB extra starts and complete spectral splits are mutually exclusive.
// Share one allocation. Reuse the delayed demand read with the exposure,
// including packets that had to be traced inline. No host wait per frame.
size_t Renderer::transmissionLimit() {
    static const size_t limit=[] {
        const int mib=hostOption::integer("SPECTRALGI_TRANSMISSION_MIB",384);
        return (size_t(std::clamp(mib,0,4096))<<20)/sizeof(TransmissionPacket);
    }();
    return limit;
}

int Renderer::cameraSplits() {
    static const int value=hostOption::integer("SPECTRALGI_CAMERA_SPLIT",2);
    return value;
}

void Renderer::preparePathStarts(size_t pixels,unsigned starts,bool spectral,int flags) {
    const size_t base=(size_t(starts)*sizeof(PathStart)+15)&~size_t(15);
    const size_t limit=transmissionLimit();
    auto& split=offline.transmission;
    split={};
    if(spectral && (flags&4) && offline.cameraSplit>=2 && limit && !bank->familyPtx[SingleSpectrum].empty()) {
        split.phase=TransmissionQueue::Split;
        // Count on the first frame. With very little refraction even a
        // small launch costs more than the inline continuation saves.
        if(transmissionDemand>pixels/40 && transmissionReady()) {
            const size_t count=std::min({pixels,limit,(size_t(transmissionDemand)*5/4+2047)&~size_t(2047)});
            if(startQueue.size()<base+count*sizeof(TransmissionPacket) && rendered>=transmissionRetry) {
                // No data survives from the previous frame. Free before
                // growing, including on a resolution change at 4K.
                startQueue.clear();
                for(size_t k=count;k;k/=2) {
                    if(startQueue.reserve(gpu,base+k*sizeof(TransmissionPacket),true)) break;
                    transmissionRetry=rendered+120;
                }
            }
            if(startQueue.size()>base) {
                split.capacity=unsigned(std::min(count,(startQueue.size()-base)/sizeof(TransmissionPacket)));
                if(split.capacity) {
                    split.packets=reinterpret_cast<TransmissionPacket*>(startQueue.get()+base);
                }
            }
        }
    }
    startQueue.scratch(gpu,base);
}

void Renderer::prepareSpectralWalk(const CameraBlock& camera) {
    // Only the mask from the verified camera can select a specialised
    // program. A prepareLive hint may belong to an entirely different frame.
    bank=&spectrumBank(shaders.mask,false);
    compileFamily(LiveSpectrum);
    if (!rgbTable.get()) {
        const auto& table=offline::rgbCoefficients();
        upload(rgbTable,table.data(),table.size()*sizeof(float));
    }
    offlineBlock.reserve(gpu,sizeof(OfflineParams));
    offline.rgbTable=rgbTable.as<float>();
    offline.cameraSplit=cameraSplits();
    static const int solar=hostOption::integer("SPECTRALGI_WATER_GUIDE",2);
    offline.waterGuide=solar;
    if (!spectralActive) lightsDirty=true;
    // Keep the atlas still between scene edits or a small solar turn.
    // It changes only sample allocation. Each ray uses today's light.
    const float* sun=camera.data()+C_SUN;
    for(int i=0;i<3;++i) panesDirty|=std::abs(sun[i]-paneSun[i])>.001f;
    if(panesDirty && windowSun::enabled()) {
        windowSun::Builder windows(sun);
        for(const auto& [key,s]:sections) if(!s.panes.empty()) {
            const double offset[]={key[0]*16.0-originX,keyY(key)*16.0,key[2]*16.0-originZ};
            for(const auto& pane:s.panes) windows.add(pane,offset);
        }
        windows.finish(offline.windows);
        std::copy_n(sun,3,paneSun.begin());
        panesDirty=false;
    }
}

// Keep the common path asynchronous. A snapshot of a discharge needs
// *this* frame's gain, not the night exposure from the last completed PBO.
float Renderer::exposure() {
    collectReadbacks();
    if(previous[C_MANUAL]>0.f) return previous[C_MANUAL];
    if(flashReadback<0.f) return exposureCache[0];
    if(flashReadback==0.f) {
        CU(cuStreamSynchronize(gpu.stream));
        CU(cuMemcpyDtoH(&flashReadback,exposureState.get()+FLASH_OFFSET*sizeof(float),sizeof(float)));
        if(!(flashReadback>0.f)) flashReadback=.83f;
    }
    return flashReadback;
}

// Match the far terrain to the display pass. exposure() already collected
// the most recent complete readback. Do not synchronize the CUDA stream.
std::array<float,2> Renderer::nightResponse() const {
    const float scene=lookNightScene(exposureCache[1],display.night);
    if(!(scene>0.f)) return {};
    const float* c=previous.data();
    return {scene,darkAdaptation(c)?nightFoot(c):0.f};
}

void Renderer::readback(void* out,size_t capacity,bool depth) {
    require(lastStandalone,"readback requires a completed render with glPbo=0");
    const size_t bytes=size_t(outputWidth)*outputHeight*(depth?8:4);
    require(capacity>=bytes,"readback buffer is too small");
    const bool plate=depth && (int(previous[C_FEATURES])&SKY_MODEL) && capacity>=bytes+PLATE_BYTES;
    const bool volume=plate && raster::needsVolume(previous.data()) && capacity>=bytes+PLATE_BYTES+raster::bytes;
    const bool glow=plate && raster::needsGlow(previous.data()) &&
                    capacity>=bytes+PLATE_BYTES+raster::bytes+raster::glowBytes;
    CU(cuMemcpyDtoH(out,standalone.get(),bytes+(plate?PLATE_BYTES:0)+(volume?raster::bytes:0)
                    +(glow?raster::glowBytes:0)));
}

// The display-size pass as a plain CUDA kernel (16x16 blocks); falls back to the OptiX raygen.
// SPECTRALGI_METER=reflected: the old metering of reflected luminance (tests).
static bool meterReflected() {
    static const bool v=[]{ const char* e=std::getenv("SPECTRALGI_METER"); return e && std::string(e)=="reflected"; }();
    return v;
}
void Renderer::runDisplay(const Params& p,int outW,int outH,bool dlssPath,CUdeviceptr rasterGlow) {
    if (!postDisplay) { launch(Display,unsigned(outW),unsigned(outH)); return; }
    const auto space=dlssPath?reconstruction::space(p.flags,p.shaders.mask):reconstruction::Space::Rgb;
    // Keep the primary-miss predicate in step with live/primary.cuh. A stochastic
    // medium, sensor or illuminant is a transport sample even against open sky.
    static const bool direct=hostOption::integer("SPECTRALGI_DIRECT_SKY",1)!=0;
    const unsigned detector=(1u<<graphics::Illuminant)|(1u<<graphics::Sensor)|
                            (p.sky.displayGlow?0u:(1u<<graphics::SkyBands));
    if (direct && dlssPath && p.sky.map && p.compositeDepth && p.camera[C_HAZE]<=0.f && p.camera[C_FOG]<=0.f &&
        p.camera[C_UNDERWATER]<.5f && !(p.shaders.mask&detector)) {
        DomeDisplay d{p.sky,p.compositeDepth,p.width,p.height,
                      outW,outH,p.dlssPreExposure,p.camera[C_MANUAL],p.exposure,dlss.output.surf,{},p.waves.mist,space};
        std::copy_n(p.camera,17,d.camera);
        void* args[]={&d};
        CU(cuLaunchKernel(postDome,(outW+15)/16,(outH+15)/16,1,16,16,1,0,gpu.stream,args,nullptr));
        profile.mark(gpu.stream,"backdrop");
    }
    if(dlssPath && p.lamps.cells) {
        auto layer=p.lamps;
        float gain=p.dlssPreExposure;
        void* args[]={&layer,&dlss.output.surf,&outW,&outH,&gain};
        CU(cuLaunchKernel(postLamps,(layer.mask+256)/256,1,1,256,1,1,0,gpu.stream,args,nullptr));
        profile.mark(gpu.stream,"lamp-film");
    }
    DisplayArgs a{dlssPath ? p.dlssOutput : 0ull,p.denoised,p.albedo,p.histogram,p.exposure,p.camera[27],
                  p.output,p.outputDepth,p.compositeDepth,p.width,p.height,outW,outH,{},dlssPath ? p.dlssPreExposure : 1.f,
                  dlssPath ? (unsigned long long)dlss.diffuse.tex : 0ull,dlssPath ? (unsigned long long)dlss.specular.tex : 0ull,
                  meterReflected() ? 1 : 0,0,p.pixelInfo,nullptr,{},p.fog,p.sky.map!=nullptr,std::clamp(p.camera[C_ROLLOFF],0.f,1.f),
                  (int(p.camera[C_FEATURES])&PERCEPTUAL_DISPLAY)!=0,p.rain.pixels,p.shaders,space,
                  graphics::postView(p.camera),p.waterPath,{}};
    if(p.sky.map && p.sky.moon.values && p.compositeDepth) {
        auto& m=a.moon;
        m.region=lunar::frame(p.camera,outW,outH,p.shaders.mask);
        if(!(p.flags&SPECTRAL_WALK)) {
            m.reflected=lunar::frame(p.camera,outW,outH,p.shaders.mask,0.f,true);
            if(m.reflected.reference>0.f) m.returns=p.accum;
        }
        if(m.region.x1) {
            std::copy_n(p.camera,14,m.camera);
            m.disc=p.sky.moon;
            m.shadow=p.sky.shadow;
            m.key=p.sky.map+p.sky.width*p.sky.height;
        }
    }
    if (p.exposure!=exposureState.as<float>()) {
        if (a.manual<=0.f) {
            void* votes[]={&a};
            CU(cuLaunchKernel(postFlashVotes,(outW+63)/64,(outH+63)/64,1,16,16,1,0,gpu.stream,votes,nullptr));
            CUdeviceptr bins=histogram.get(), base=exposureState.get(), gain=base+FLASH_OFFSET*sizeof(float);
            float ev=p.camera[C_EV];
            void* meter[]={&bins,&gain,&ev,&base};
            CU(cuLaunchKernel(postFlashExposure,1,1,1,32,1,1,0,gpu.stream,meter,nullptr));
        }
        a.histogram=nullptr;
    }
    if ((dlssPath && p.staticFrames>0) || turnFrames) {
        // One RGBA16 history for stills OR two disjoint raw RGBA8 frames during a pan.
        const size_t pixels=size_t(outW)*outH, bytes=pixels*8;
        const bool fresh=displayHistory.size()<bytes;
        displayHistory.reserve(gpu,bytes);
        if (turnFrames) {
            unsigned* data=displayHistory.as<unsigned>();
            a.turn.current=data+(turnFrames&1u)*pixels;
            if (!fresh && turnFrames>1) a.turn.previous=data+((turnFrames+1)&1u)*pixels;
            if (dlssPath) a.turn.motion=dlss.motion.tex;
            else a.turn.classic=p.motion;
        } else {
            a.staticFrames=fresh ? 1 : p.staticFrames;
            a.still=displayHistory.as<unsigned long long>();
        }
    }
    const float lookBloom=display.bloom;
    a.look.bloom=lookBloom; a.look.night=display.night;
    a.look.foot=nightFoot(p.camera);
    a.look.adapt=darkAdaptation(p.camera);
    a.look.balance=four(daylightGains(p.camera,p.shaders.mask),0.f);
    if (lookBloom>0 && postBloomSource) {
        // Bloom of the light above the threshold: pyramid down from half display size, then the weighted sum of the
        // levels back up (optics.cuh lookBloomWeights).
        int dw[LOOK_LEVELS], dh[LOOK_LEVELS];
        for (int k=0;k<LOOK_LEVELS;++k) {
            dw[k]=std::max(1,((k ? dw[k-1] : outW)+1)/2); dh[k]=std::max(1,((k ? dh[k-1] : outH)+1)/2);
            bloomLevel[k].reserve(gpu,sizeof(float)*4*size_t(dw[k])*dh[k]);
            bloomSum[k].reserve(gpu,sizeof(float)*4*size_t(dw[k])*dh[k]);
        }
        auto grid=[](int n) { return unsigned(n+15)/16; };
        // Frames with nothing above the threshold skip the rest of the pyramid and the display pass reads no bloom (the
        // kernels test the flag the source pass sets).
        bloomFlag.reserve(gpu,sizeof(unsigned));
        CUdeviceptr any=bloomFlag.get();
        CU(cuMemsetD32Async(any,0u,1,gpu.stream));
        {
            CUdeviceptr dst=bloomLevel[0].get(); int w0=dw[0], h0=dh[0];
            void* args[]={&a,&dst,&w0,&h0,&any};
            CU(cuLaunchKernel(postBloomSource,grid(w0),grid(h0),1,16,16,1,0,gpu.stream,args,nullptr));
        }
        for (int k=1;k<LOOK_LEVELS;++k) {
            CUdeviceptr src=bloomLevel[k-1].get(), dst=bloomLevel[k].get();
            int sw=dw[k-1], sh=dh[k-1], w1=dw[k], h1=dh[k];
            void* args[]={&src,&sw,&sh,&dst,&w1,&h1,&any};
            CU(cuLaunchKernel(postBloomDown,grid(w1),grid(h1),1,16,16,1,0,gpu.stream,args,nullptr));
        }
        float eta[LOOK_LEVELS];
        offline::lookBloomWeightsHost(lookBloom,eta);
        for (int k=LOOK_LEVELS-1;k>=0;--k) {
            CUdeviceptr level=bloomLevel[k].get(), coarse=k+1<LOOK_LEVELS ? bloomSum[k+1].get() : 0, dst=bloomSum[k].get();
            int cw=k+1<LOOK_LEVELS ? dw[k+1] : 1, ch=k+1<LOOK_LEVELS ? dh[k+1] : 1, w1=dw[k], h1=dh[k];
            float e=eta[k];
            void* args[]={&level,&coarse,&cw,&ch,&e,&dst,&w1,&h1,&any};
            CU(cuLaunchKernel(postBloomUp,grid(w1),grid(h1),1,16,16,1,0,gpu.stream,args,nullptr));
        }
        a.look.bloomSum=bloomSum[0].as<BloomPixel>(); a.look.gw=dw[0]; a.look.gh=dh[0]; a.look.bloomAny=bloomFlag.as<unsigned>();
        if (rasterGlow && postRasterGlow) {
            void* args[]={&a,&rasterGlow};
            CU(cuLaunchKernel(postRasterGlow,grid(raster::glowWidth),grid(raster::glowHeight),1,
                              16,16,1,0,gpu.stream,args,nullptr));
        }
        profile.mark(gpu.stream,"bloom");
    }
    void* args[]={&a};
    const CUfunction kernel=a.shaders.mask&(1u<<graphics::Post)?postGraded:postDisplay;
    CU(cuLaunchKernel(kernel,unsigned(outW+15)/16,unsigned(outH+15)/16,1,16,16,1,0,gpu.stream,args,nullptr));
}
void Renderer::collectReadbacks() {
    for (Readback& slot : exposureSlots) {
        if (!slot.pending || cuEventQuery(slot.done)!=CUDA_SUCCESS) continue;
        if (slot.frame>=exposureCacheFrame) {
            std::memcpy(exposureCache,slot.host,sizeof(exposureCache)); exposureCacheFrame=slot.frame;
            std::memcpy(slot.spectral?&transmissionDemand:&startDemand,slot.host+3,sizeof(unsigned));
            static const bool report=hostOption::value("SPECTRALGI_TRANSMISSION_LOG")!=nullptr;
            if(report && slot.spectral)
                std::fprintf(stderr,"[SpectralGI] transmission frame %llu demand %u capacity %u\n",
                             (unsigned long long)slot.frame,transmissionDemand,slot.capacity);
        }
        slot.pending=false;
    }
}
void Renderer::readLinear(void* out,size_t capacity) {
    require(lastStandalone,"readLinear requires a completed render with glPbo=0");
    // DLSS frames are reconstructed inside NGX: there is no linear image of the current frame.
    require(rendered>0 && linearFrame==rendered-1,"readLinear: the last frame produced no linear image (DLSS path)");
    const size_t bytes=size_t(width)*height*sizeof(F4);
    require(capacity>=bytes,"linear readback buffer is too small");
    // tests: SPECTRALGI_READ_SAMPLE=1 returns this frame's raw radiance (the walk's per-pixel sum, before any history)
    static const bool rawSample=hostOption::value("SPECTRALGI_READ_SAMPLE")!=nullptr;
    CU(cuMemcpyDtoH(out,(rawSample?accum:resolved).get(),bytes));
}

// Pull only on request. On a successful GL frame the display kernels
// may still be in flight on a non-blocking stream. A failure, world
// reset or DLSS resize revokes the source before any storage changes.
void Renderer::readReconstructed(void* output,int w,int h) {
    require(reconstructionSource!=LiveSource::None,"no completed reconstruction");
    require(w==outputWidth && h==outputHeight,"reconstructed image size mismatch");
    const bool ngx=reconstructionSource==LiveSource::Dlss;
    const Buffer& linear=reconstructionSource==LiveSource::Denoised?denoised[(rendered-1)&1]:resolved;
    const size_t pitch=size_t(w)*sizeof(F4);
    if(ngx) {
        require(dlss.output.array && dlss.output.w==w && dlss.output.h==h &&
                dlss.output.pixel==sizeof(F4) && reconstructionGain>0.f,"missing NGX reconstruction");
    } else require(linear.size()>=pitch*h,"missing linear reconstruction");
    const auto space=reconstruction::space(lastFlags,reconstructionStages);
    auto* bytes=static_cast<unsigned char*>(output);
    CU(cuStreamSynchronize(gpu.stream));
    // Keep staging storage below four MiB even for a large capture.
    const int rows=std::clamp(int((4u<<20)/pitch),1,h);
    std::vector<F4> stripe(size_t(w)*rows);
    for(int y=0;y<h;y+=rows) {
        const int count=std::min(rows,h-y);
        if(ngx) {
            CUDA_MEMCPY2D c{};
            c.srcMemoryType=CU_MEMORYTYPE_ARRAY;
            c.srcArray=dlss.output.array;
            c.srcY=y;
            c.dstMemoryType=CU_MEMORYTYPE_HOST;
            c.dstHost=stripe.data();
            c.dstPitch=c.WidthInBytes=pitch;
            c.Height=count;
            CU(cuMemcpy2D(&c));
        } else CU(cuMemcpyDtoH(stripe.data(),linear.get()+y*pitch,count*pitch));
        for(int j=0;j<count;++j) {
            const int row=ngx?h-1-y-j:y+j;
            auto* dst=bytes+size_t(row)*w*3*sizeof(float);
            for(int x=0;x<w;++x) {
                const auto pixel=stripe[j*w+x];
                V rgb=vec(pixel.x,pixel.y,pixel.z);
                if(ngx) rgb=reconstruction::decode(space,rgb)*(1.f/reconstructionGain);
                const float value[]={rgb.x,rgb.y,rgb.z};
                // A direct Java slice need not begin at a float boundary.
                std::memcpy(dst+x*sizeof(value),value,sizeof(value));
            }
        }
    }
}

void Renderer::releasePbo(GLuint pbo) {
    const auto it=pbos.find(pbo);
    if (it==pbos.end()) return;
    CU(cuStreamSynchronize(gpu.stream));
    CU(cuGraphicsUnregisterResource(it->second));
    pbos.erase(it);
}

} // namespace sgi
