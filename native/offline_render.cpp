// Offline frame preparation, path tracing and bidirectional launches, film transfer and reconstruction.
#include "renderer.h"
#include "atmosphere/grid.h"
#include "transport/photon_packets.h"
#include "transport/recon_support.h"
#include "transport/camera_coverage.h"

namespace sgi {

// A small emitter beside a camera ray can dominate single scattering
// even if all pilot rays miss it. Use the water pilot only if no face
// reaches the 48-block neighbourhood around any aperture point.
static bool hasNearbyLamp(const std::vector<Emitter>& emitters,const CameraBlock& c,const Lens& lens) {
    const float r=48.f+std::max(lens.radiusX,lens.radiusY);
    auto overlap=[r](float a,float u,float v,float w) {
        return a+std::min({0.f,u,v,w})<=r && a+std::max({0.f,u,v,w})>=-r;
    };
    for(const Emitter& e:emitters) {
        if(overlap(e.corner.x-c[0],e.edgeU.x,e.edgeV.x,e.diag.x) &&
           overlap(e.corner.y-c[1],e.edgeU.y,e.edgeV.y,e.diag.y) &&
           overlap(e.corner.z-c[2],e.edgeU.z,e.edgeV.z,e.diag.z)) return true;
    }
    return false;
}

Params Renderer::offlineLaunch(int w,int h,const CameraBlock& camera) const {
    Params p{};
    fillShared(p);
    p.width=w; p.height=h; p.flags=1|(offline.strict?32:0); p.bounces=12;
    std::copy(camera.begin(),camera.end(),p.camera);
    std::copy(camera.begin(),camera.end(),p.previous);
    p.offline=offlineBlock.as<OfflineParams>();
    if(localLighting) p.lightPower=lightPower.as<LightPower>();
    return p;
}
void Renderer::prepareOffline(int w,int h,const OfflineParams& settings,const CameraBlock& inputCamera,const CameraBlock& prev,bool reset,bool cpuOnly,bool queries,
                              WeatherExposure exposure) {
    particleTime=exposure;
    CameraBlock camera=inputCamera;
    const size_t bytes=size_t(w)*h*sizeof(F4);
    if(reset || w!=offlineW || h!=offlineH || offline.integrator!=settings.integrator) {
        cpuParticipated=false;
        for (Buffer* b : {&oSum,&oSumSq,&oAlbedo,&oNormal,&oMotion}) {
            b->reserve(gpu,bytes);
            CU(cuMemsetD8Async(b->get(),0,bytes,gpu.stream));
        }
        offlineW=w; offlineH=h;
        offline.pass=0;
        if (rrGuides) { oSpecular.reserve(gpu,bytes); CU(cuMemsetD8Async(oSpecular.get(),0,bytes,gpu.stream)); }
        bidirIterations=0; mltReady=false; adaptive.ready=false;
        // subsampling counts describe one job (an older bidirectional job must not show up in this one's manifest)
        bOverflow.reserve(gpu,16); CU(cuMemsetD32Async(bOverflow.get(),0,4,gpu.stream));
    }
    const unsigned pass=offline.pass;
    offline=settings;
    // A positive per-job density overrides the snapshot for stills,
    // cinema and ray queries. Legacy cameras have no recorded layer.
    if(offline.fogDensity==0.f && camera[C_FOG]>0.f) {
        offline.fogDensity=camera[C_FOG];
        offline.fogHeight=camera[C_FOG_Y];
        offline.fogFalloff=camera[C_FOG_SCALE];
        offline.fogAnisotropy=camera[C_FOG_G];
    }
    const char* packets=std::getenv("SPECTRALGI_PACKETS");
    offline.stratified=packets && packets[0]=='0';
    photonPackets.reset();
    if((offline.integrator>=3 && offline.integrator<=5) || offline.integrator==7)
        photonPackets=std::make_shared<const offline::PhotonPackets>(
            weightedProgram.empty()?nullptr:weightedProgram.data()+program.words.size(),
            offline.dispersion || offline.waterDispersion);
    offline.pass=pass;
    prepareStrike(camera);
    prepareSurface(camera);
    prepareWater(camera);
    // The analytic root finders assume a planar intersection and Jacobian.
    // Trace the displaced surface normally, retaining the solar proposal.
    if (water.count) offline.manifold=offline.reconnect=0;
    reconOutsideFilm=reconSmallView=false;
    reconWaterShare=-1.f;
    if(offline.reconnect && !queries) {
        // Check geometry before compiling the optional OptiX family. This
        // is deliberately independent of occlusion, colour and visibility
        // samples. Mirror the translations from geometry.cpp exactly.
        static const bool cull=hostOption::integer("SPECTRALGI_RECON_CULL",1)!=0;
        if(cull) {
            const reconSupport::Sensor sensor(camera.data(),w,h,offline);
            reconOutsideFilm=true;
            for(const auto& [key,section]:sections) {
                if(sensor.possible(section.wetBounds,float(key[0]*16.0-originX),keyY(key)*16.f,float(key[2]*16.0-originZ))) {
                    reconOutsideFilm=false;
                    break;
                }
            }
            if(reconOutsideFilm) offline.reconnect=0;
        }
    }
    rebuildScene();
    offline.cameraMedium=waterAtEye(camera,offline.cameraMedium);
    offlineCamera=camera;
    // For automatic queue jobs choose between two complete estimators before
    // linking the expensive optional pipeline. A fixed, pinhole visibility
    // guide never observes radiance, variance or the path sampler's sequence.
    // Include water seen through glass in this estimate. Thin-lens support
    // and beauty rays are always traced with the original lens settings.
    const bool automatic=offline.integrator==7 && !queries && !cpuOnly && offline.adaptiveMerging<2 &&
            (adaptiveSeconds>0 || adaptiveSamples>0);
    const bool daylightCanopy=automatic && adaptiveCanopyCamera && !offline.cameraMedium &&
            live && live==livePipelines[OfflineTables].get() &&
            camera[C_UNDERWATER]<.5f && camera[C_SUN+1]>0.f && camera[C_DAYLIGHT]>.5f;
    cameraCoverage::Survey view;
    float coverage=-1.f;
    auto waterCoverage=[&]() {
        if(coverage<0.f) {
            std::array<float,96*54> distance;
            std::array<unsigned char,96*54> visible;
            offlineWaterPath(distance.data(),96,54,daylightCanopy?visible.data():nullptr);
            if(daylightCanopy) view.read(visible.data(),int(visible.size()));
            const auto wet=std::count_if(distance.begin(),distance.end(),[](float d) {return d>0.f;});
            coverage=float(wet)/distance.size();
        }
        return coverage;
    };
    if (offline.reconnect==1 && automatic && hostOption::integer("SPECTRALGI_RECON_CULL",1) &&
            !hostOption::value("SPECTRALGI_RECONNECT") && !hostOption::integer("SPECTRALGI_RECON_PILOT",0) &&
            !hostOption::value("SPECTRALGI_RECON_TILE") && !hostOption::value("SPECTRALGI_RECON_HALO")) {
        const double threshold=std::clamp(hostOption::real("SPECTRALGI_RECON_COVERAGE",.20),0.,1.);
        if (threshold>0) {
            // Only an unbent primary crossing from air starts reconnection.
            reconWaterShare=offline.cameraMedium==0u?waterCoverage():0.f;
            reconSmallView=reconWaterShare<threshold;
            if(reconSmallView) offline.reconnect=0;
        }
    }
    // A camera-only pass retains the full scattering and spectral model.
    // It has no photon radius, no partition of refracted paths, and never
    // discards image iterations to estimate the cost of merging. Choose
    // once per frame before loading VCM. Leave unbudgeted calls alone.
    waterCameraShare=-1.f;
    if(automatic && adaptiveWaterCamera && hostOption::integer("SPECTRALGI_WATER_CAMERA",1)) {
        const bool inside=offline.cameraMedium?(offline.cameraMedium&255u)==3u:camera[19]>.5f;
        const float share=inside?1.f:waterCoverage();
        if(share>=std::clamp(hostOption::real("SPECTRALGI_WATER_COVERAGE",.02),.0,1.)) {
            waterCameraShare=share;
            offline.adaptiveMerging=5;
        }
    }
    canopyCameraShare=-1.f;
    if(daylightCanopy && waterCameraShare<0.f) {
        const float wet=waterCoverage();
        if(view.canopy(wet)) {
            canopyCameraShare=view.fraction();
            offline.adaptiveMerging=5;
        }
    }
    // A retained film can move across either coverage threshold.
    // Rebuild the estimator's plan and storage, retaining the image
    // moments, completed count and absolute sampler iteration.
    if(offline.integrator==7 && adaptive.ready &&
       (adaptive.merging!=offline.adaptiveMerging || adaptive.reconSetting!=offline.reconnect))
        adaptive.ready=false;
    if (queries) compileFamily(Queries);
    else if(!cpuOnly) preparePrograms(settings.integrator,offline.reconnect!=0);
    selectLights(camera);
    prepareSky(camera,true,w,h);
    std::copy(prev.begin(),prev.end(),offline.prevCamera);
    // Environment table, light grid: the real-time programs on this instance's scene.
    offlineBlock.reserve(gpu,sizeof(OfflineParams));
    localLighting=false;
    Params p=offlineLaunch(w,h,camera);
    p.offline=nullptr;
    upload(launchParams,&p,sizeof(p));
    launch(EnvBake,ENV_W,ENV_H); launch(EnvRows,ENV_H,1); launch(EnvMarginal,ENV_H,1);
    envBaked=false;                       // the real-time key does not describe this bake
    launch(LightGrid,LIGHT_GRID,LIGHT_GRID*LIGHT_GRID*LIGHT_LEVELS);
    lightGridDirty=false;
    // Only the independent camera sampler consumes local family weights.
    // BDPT emission continues to use the global distribution. An explicit
    // lights program owns its source ratios everywhere.
    const char* probes=hostOption::value("SPECTRALGI_LIGHT_PROBES");
    localLighting=!queries && (settings.integrator<=1 || settings.integrator==7) &&
        emitterCount && !liveCode[OfflineTables].empty() && !(shaders.mask&(1u<<graphics::LightMix)) &&
        (!probes || probes[0]!='0');
    if(localLighting) {
        if(offline.equiangular>=2 && ((offline.cameraMedium&255u)==3 || camera[C_UNDERWATER]>.5f) &&
                hasNearbyLamp(emitterHost,camera,offline.lens))
            offline.equiangular=1;
        lightPower.reserve(gpu,sizeof(LightPower)*LIGHT_CELLS);
        p.lightPower=lightPower.as<LightPower>();
        upload(launchParams,&p,sizeof(p));
        launch(LightGrid,LIGHT_GRID,LIGHT_GRID*LIGHT_GRID*LIGHT_LEVELS);
    }
    {   // bounding sphere of the scene's GEOMETRY (infinite lights emit light paths from its disc). From the quads
        // themselves, not the 16^3 section boxes: the entity section packs every entity within 48 blocks into one key
        // (and test scenes put large quads into one section), so geometry outside its box was outside the disc's reach -
        // a low sun's disc then cut through it and light paths started INSIDE a pool, in air (3.9x red, measured).
        windowSun::Builder windows(camera.data()+C_SUN);
        double lo[3]={1e30,1e30,1e30}, hi[3]={-1e30,-1e30,-1e30};
        for (const auto& [key, section] : sections) {
            double o[3];
            for (int a=0;a<3;++a) o[a]=(a==1?keyY(key):key[a])*16.0-(a==0?originX:a==2?originZ:0.0);
            if (section.host.empty()) {
                for (int a=0;a<3;++a) { lo[a]=std::min(lo[a],o[a]); hi[a]=std::max(hi[a],o[a]+16.0); }
                continue;
            }
            for (const Quad& q : section.host) {
                if(windows.air || offline.waterGuide>=4) windows.add(q,o);
                for (int k=0;k<4;++k) {
                    const double p[3]={o[0]+q.v[k].x,o[1]+q.v[k].y,o[2]+q.v[k].z};
                    for (int a=0;a<3;++a) { lo[a]=std::min(lo[a],p[a]); hi[a]=std::max(hi[a],p[a]); }
                }
            }
        }
        windows.finish(offline.windows);
        if (lo[0]>hi[0]) for (int a=0;a<3;++a) { lo[a]=-1; hi[a]=1; }
        double r2=0; for (int a=0;a<3;++a) { offline.sceneCenter[a]=float(.5*(lo[a]+hi[a])); r2+=.25*(hi[a]-lo[a])*(hi[a]-lo[a]); }
        offline.sceneRadius=float(std::sqrt(r2)*1.01+1.0);
    }
    offline.rgbTable=rgbTable.as<float>();
    offline.sum=oSum.as<F4>(); offline.sumSq=oSumSq.as<F4>(); offline.albedo=oAlbedo.as<F4>(); offline.normal=oNormal.as<F4>();
    offline.motion=oMotion.as<F4>();
    offline.filmShift[0]=filmShift[0]; offline.filmShift[1]=filmShift[1];
    if (rrGuides && oSpecular.size()<bytes) { oSpecular.reserve(gpu,bytes); CU(cuMemsetD8Async(oSpecular.get(),0,bytes,gpu.stream)); }
    offline.specular=rrGuides?oSpecular.as<F4>():nullptr;
    CU(cuStreamSynchronize(gpu.stream));
}
// No film readback or per-ray JNI traffic. One copy in either
// direction per batch. Both device arrays survive until the scene closes.
void Renderer::queryRays(const ray::Input* input,ray::Output* output,unsigned count) {
    require(count>0 && count<=ray::batchLimit && offlineW>0,"invalid ray batch");
    const auto isMedium=[](unsigned m) {
        const unsigned kind=m&255;
        return !m || kind==1 || kind==2 || kind==3 || kind==6 || kind==LIQUID_DROP;
    };
    const auto vector=[](F4 v,bool direction) {
        const float length2=v.x*v.x+v.y*v.y+v.z*v.z;
        return length2<=3.e16f && (!direction || length2>1.e-18f);
    };
    // The primary may start anywhere on the entrance pupil. The
    // centre and the lens plane share the captured camera medium.
    const auto primary=[&](const ray::Input& q) {
        if((q.options&3u)!=ray::ScatterStep || q.medium!=~0u || q.outer || q.origin.w!=0.f) return false;
        const float* c=offlineCamera.data();
        const float x=q.origin.x-c[0], y=q.origin.y-c[1], z=q.origin.z-c[2];
        if(x==0.f && y==0.f && z==0.f) return true;
        // Allow for rounding when adding a millimetre-scale offset to
        // a rebased game coordinate. Reject offsets along the view axis.
        const float scale=1.f+std::abs(c[0])+std::abs(c[1])+std::abs(c[2])+std::abs(x)+std::abs(y)+std::abs(z);
        return std::abs(x*c[3]+y*c[4]+z*c[5])<=3.e-7f*scale;
    };
    for(unsigned i=0;i<count;++i) {
        const auto& q=input[i];
        require(vector(q.origin,false) && q.origin.w>=0 && q.origin.w<=1.e8f &&
                vector(q.direction,true) && q.direction.w>=360 && q.direction.w<=830 &&
                (q.medium==~0u || isMedium(q.medium)) && isMedium(q.outer) &&
                (!(q.options&ray::Evaluate) || vector(q.evaluate,true)) && q.options<512 &&
                (!(q.options&ray::Camera) || primary(q)) &&
                (q.options&(ray::Reflect|ray::Transmit))!=(ray::Reflect|ray::Transmit),
                "invalid spectral ray");
    }
    const size_t bytes=count*sizeof(ray::Output);
    upload(queryInput,input,count*sizeof(ray::Input));
    queryOutput.reserve(gpu,bytes);
    offline.queryInput=queryInput.as<ray::Input>();
    offline.queryOutput=queryOutput.as<ray::Output>();
    upload(offlineBlock,&offline,sizeof(offline));
    const Params p=offlineLaunch(offlineW,offlineH,offlineCamera);
    upload(launchParams,&p,sizeof(p));
    launchOffline(OQueries,count,1);
    CU(cuStreamSynchronize(gpu.stream));
    CU(cuMemcpyDtoH(output,queryOutput.get(),bytes));
}

void Renderer::readSpecular(float* out) {
    const size_t bytes=size_t(offlineW)*offlineH*sizeof(F4);
    if (!out) return;
    if (!rrGuides || oSpecular.size()<bytes) { std::fill(out,out+4*size_t(offlineW)*offlineH,0.f); return; }
    CU(cuStreamSynchronize(gpu.stream));
    CU(cuMemcpyDtoH(out,oSpecular.get(),bytes));
}
void Renderer::rrDenoise(int w,int h,int outW,int outH,int quality,const float* color,const float* diffuse,const float* specular,
                         const float* normals,const float* depth,const float* motion,float jitterX,float jitterY,
                         const CameraBlock& camera,float frameMs,float preExposure,bool reset,float* output) {
    int sizes[6]{};
    if (!configureDlss(outW,outH,quality,sizes)) throw std::runtime_error("DLSS Ray Reconstruction: "+dlss.status);
    if (dlss.renderW!=w || dlss.renderH!=h)
        throw std::runtime_error("DLSS Ray Reconstruction renders "+std::to_string(dlss.renderW)+"x"+std::to_string(dlss.renderH)+
                                 " for "+std::to_string(outW)+"x"+std::to_string(outH)+" in this mode, the frames are "+
                                 std::to_string(w)+"x"+std::to_string(h));
    const auto put=[&](const TexArray& t,const float* src) {
        CUDA_MEMCPY2D c{};
        c.srcMemoryType=CU_MEMORYTYPE_HOST; c.srcHost=src; c.srcPitch=size_t(w)*t.pixel;
        c.dstMemoryType=CU_MEMORYTYPE_ARRAY; c.dstArray=t.array;
        c.WidthInBytes=size_t(w)*t.pixel; c.Height=size_t(h);
        CU(cuMemcpy2D(&c));
    };
    put(dlss.color,color); put(dlss.diffuse,diffuse); put(dlss.specular,specular);
    put(dlss.normals,normals); put(dlss.depth,depth); put(dlss.motion,motion);
    NgxbInputs in{};
    in.color=dlss.color.tex; in.output=dlss.output.surf; in.depth=dlss.depth.tex; in.motion=dlss.motion.tex;
    in.diffuseAlbedo=dlss.diffuse.tex; in.specularAlbedo=dlss.specular.tex;
    in.normals=dlss.normals.tex; in.roughness=dlss.normals.tex;
    in.jitterX=jitterX; in.jitterY=jitterY;
    in.frameMs=frameMs; in.preExposure=preExposure;
    in.reset=(reset || dlss.reset) ? 1 : 0;
    in.renderWidth=unsigned(w); in.renderHeight=unsigned(h);
    cameraMatrices(camera,in.worldToView,in.viewToClip);
    CU(cuCtxSynchronize());                 // inputs complete before NGX reads them on the legacy stream
    if (!dlss.evaluate(&in)) throw std::runtime_error(std::string("DLSS Ray Reconstruction: ")+dlss.message());
    dlss.reset=false;
    CU(cuCtxSynchronize());
    CUDA_MEMCPY2D c{};
    c.srcMemoryType=CU_MEMORYTYPE_ARRAY; c.srcArray=dlss.output.array;
    c.dstMemoryType=CU_MEMORYTYPE_HOST; c.dstHost=output; c.dstPitch=size_t(outW)*dlss.output.pixel;
    c.WidthInBytes=size_t(outW)*dlss.output.pixel; c.Height=size_t(outH);
    CU(cuMemcpy2D(&c));
}
double Renderer::renderOffline(int samples,int tileX,int tileY,int tileW,int tileH) {
    require(offlineW>0 && offlineH>0 && offline.sum,"offline renderer is not prepared");
    // Also support standalone clients that change a CPU-only job to GPU rendering.
    preparePrograms(offline.integrator,offline.reconnect!=0);
    // One pair per renderer, reused only after end has completed. Timer also cleans up on exceptions.
    Timer& timer=timers[0];
    const CUevent start=timer.start, end=timer.end;
    if (offline.integrator>=2) {
        CU(cuEventRecord(start,gpu.stream));
        bidirIteration();
        CU(cuEventRecord(end,gpu.stream)); CU(cuEventSynchronize(end));
        float ms=0; CU(cuEventElapsedTime(&ms,start,end));
        // passes: iterations (BPT/VCM/PPM/SPPM); PSSMLT: mutations per pixel (the CPU chains' unit)
        if (offline.integrator==6) offline.pass=int(mltTotal/std::max(1,offlineW*offlineH));
        else if (offline.integrator==7) offline.pass=unsigned(adaptive.imageIterations);   // samples in the image
        else ++offline.pass;
        return ms;
    }
    require(tileX>=0 && tileY>=0 && tileW>0 && tileH>0 &&
            tileX<=offlineW-tileW && tileY<=offlineH-tileH,"tile outside film");
    offline.samplesPerLaunch=std::max(1,samples);
    offline.tileX=tileX; offline.tileY=tileY; offline.tileW=tileW; offline.tileH=tileH;
    upload(offlineBlock,&offline,sizeof(offline));
    const Params p=offlineLaunch(offlineW,offlineH,offlineCamera);
    upload(launchParams,&p,sizeof(p));
    CU(cuEventRecord(start,gpu.stream));
    const auto program=offline.manifold?OManifold:OPath;
    OX(optixLaunch(bank->pipelines[program],gpu.stream,launchParams.get(),sizeof(Params),&bank->tables[program],unsigned(tileW),unsigned(tileH),1));
    CU(cuEventRecord(end,gpu.stream));
    CU(cuEventSynchronize(end));
    float ms=0; CU(cuEventElapsedTime(&ms,start,end));
    if (tileX+tileW>=offlineW && tileY+tileH>=offlineH) offline.pass+=unsigned(std::max(1,samples));
    return ms;
}

void Renderer::launchOffline(OfflineProgram program,unsigned w,unsigned h,unsigned depth) {
    if(bank->boundMask) require((allEmitters || program==OSpectral || program==OTransmit) && bank->boundMask==shaders.mask,
                                "spectral program does not match launch parameters");
    upload(offlineBlock,&offline,sizeof(offline));
    OX(optixLaunch(bank->pipelines[program],gpu.stream,launchParams.get(),sizeof(Params),&bank->tables[program],w,h,depth));
}

void Renderer::launchTiles(OfflineProgram program) {
    int side=512;
    if (program==OBdpt) {
        // Share the vertex arena with VCM and MLT. Smaller tiles are always
        // valid. Under memory pressure retry without dropping any bounces.
        Buffer& storage=photonStorage.vertices;
        if (offline.iteration==0) bdptSide=256;
        for (;;) {
            side=bdptSide;
            const size_t pixels=size_t(std::min(side,offlineW))*std::min(side,offlineH);
            const size_t bytes=pixels*(offline::chainBytes()+sizeof(F4));
            if (storage.size()>=bytes) break;
            storage.clear();
            if (storage.reserve(gpu,bytes,side>32)) break;
            bdptSide/=2;
        }
        offline.vertices=storage.as<void>();
    }
    for(int y=0;y<offlineH;y+=side) for(int x=0;x<offlineW;x+=side) {
        offline.tileX=x;
        offline.tileY=y;
        const auto width=unsigned(std::min(side,offlineW-x)), height=unsigned(std::min(side,offlineH-y));
        if (program==OBdpt) launchOffline(OBdptLight,width,height);
        launchOffline(program,width,height);
    }
}

static constexpr int MltChains=8192;
void Renderer::launchChunks(OfflineProgram program,int count) {
    const int chunk=program==OMltSample?MltChains:262144;
    for(int base=0;base<count;base+=chunk) {
        offline.tileX=base;
        launchOffline(program,unsigned(std::min(chunk,count-base)),1);
    }
}

// One iteration of BPT / VCM / PPM / SPPM, or one round of PSSMLT mutations, on the GPU (tiled launches).
void Renderer::bidirIteration() {
    const int W=offlineW, H=offlineH, pixels=W*H, mode=offline.integrator;
    const size_t f4=size_t(pixels)*sizeof(F4);
    offlineBlock.reserve(gpu,sizeof(OfflineParams));
    const Params p=offlineLaunch(W,H,offlineCamera);
    upload(launchParams,&p,sizeof(p));
    const int it=bidirIterations;
    offline.iteration=it;
    if(photonPackets)
        offline.sharedPacket=photonPackets->sample(offline.seed,unsigned(it),offline.stratified);
    bOverflow.reserve(gpu,16);
    if (it==0) CU(cuMemsetD32Async(bOverflow.get(),0,4,gpu.stream));
    offline.overflow=bOverflow.as<unsigned>();
    // PSSMLT film area: the image grown by the pixel filter's radius (bidir::Camera::filmArea)
    offline.filmArea=(W+2.f*(offline.filterRadius>.5f?offline.filterRadius:0.f))*(H+2.f*(offline.filterRadius>.5f?offline.filterRadius:0.f));
    if (it==0) aovPass(false);
    if (mode!=7) { offline.ptCaustics=0; offline.causticOwned=0; offline.causticHead=nullptr; offline.causticNext=nullptr; offline.causticCount=nullptr; offline.tileRel=nullptr;
                   offline.causticHead2=nullptr; offline.causticNext2=nullptr;
                   offline.mediumHead=nullptr; offline.mediumRadius=0.f;
                   offline.causticMedium=nullptr; offline.causticMediumCount=nullptr; offline.causticMediumCapacity=0; }
    if (mode==2 || mode==3 || mode==4) {
        bImage.reserve(gpu,f4);
        if (it==0) CU(cuMemsetD8Async(bImage.get(),0,f4,gpu.stream));
        offline.image=bImage.as<F4>();
        offline.bidirMode=mode-2;
        // The diagnostic buffer must follow this GPU context across renderer restarts.
        static const bool debug=std::getenv("SPECTRALGI_BIDIR_DEBUG")!=nullptr;
        if (debug) {
            bDebug.reserve(gpu,64*4);
            if (it==0) CU(cuMemsetD32Async(bDebug.get(),0,64,gpu.stream));
            offline.techStats=bDebug.as<float>();
        }
        if (debug && (it==200 || it==2000)) {
            float s[12]; CU(cuMemcpyDtoHAsync(s,bDebug.get(),48,gpu.stream)); CU(cuStreamSynchronize(gpu.stream));
            std::fprintf(stderr,"[bidir debug] it %d emitters n %.0f; sun n %.0f lum %.4g mis %.4g pdf %.4g; env n %.0f lum %.4g mis %.4g pdf %.4g\n",it,
                         s[0],s[4],s[5]/std::max(1.f,s[4]),s[6]/std::max(1.f,s[4]),s[7]/std::max(1.f,s[4]),s[8],s[9]/std::max(1.f,s[8]),s[10]/std::max(1.f,s[8]),s[11]/std::max(1.f,s[8]));
        }
        if (mode==2) launchTiles(OBdpt);
        else {
            const float radius=offline.mergeRadius*std::pow(float(it+1),.5f*(offline.mergeAlpha-1.f));
            vcmPass(std::max(radius,1e-5f),std::min(pixels,262144));
        }
        launchOffline(OAccumulate,unsigned(W),unsigned(H));
    } else if (mode==7) {
        adaptiveIteration();
    } else if (mode==5) {
        const size_t vpb=offline::visibleBytes();
        if (it==0) {
            for (Buffer* b : {&bDirect,&bTau,&bPhi,&bStats,&bNow,&bInst,&bInst2}) { b->reserve(gpu,f4); CU(cuMemsetD8Async(b->get(),0,f4,gpu.stream)); }
            bVisible.reserve(gpu,size_t(pixels)*vpb); bRmax.reserve(gpu,4);
            offline.emitted=0.f;
        }
        offline.visible=reinterpret_cast<void*>(bVisible.get());
        offline.sppmDirect=bDirect.as<F4>(); offline.sppmTau=bTau.as<F4>(); offline.sppmPhi=bPhi.as<F4>(); offline.sppmStats=bStats.as<F4>();
        offline.sppmNow=bNow.as<F4>(); offline.sppmInst=bInst.as<F4>(); offline.sppmInst2=bInst2.as<F4>();
        offline.rmaxBits=bRmax.as<unsigned>();
        CU(cuMemsetD32Async(bRmax.get(),0,1,gpu.stream));
        launchTiles(OSppmCamera);
        unsigned rbits=0; CU(cuMemcpyDtoHAsync(&rbits,bRmax.get(),4,gpu.stream)); CU(cuStreamSynchronize(gpu.stream));
        float rmax=0; std::memcpy(&rmax,&rbits,4);
        offline.gridCell=2.f*std::max(rmax,1e-5f);
        for (int a=0;a<3;++a) offline.gridLo[a]=offline.sceneCenter[a]-offline.sceneRadius;
        photonStorage.prepare(gpu,offline,unsigned(pixels),true);
        launchOffline(OSppmGrid,unsigned(W),unsigned(H));
        offline.photons=std::min(pixels,1<<20);
        launchChunks(OSppmPhoton,offline.photons);
        offline.emitted+=float(offline.photons);
        launchOffline(OSppmUpdate,unsigned(W),unsigned(H));
    } else if (mode==6) {
        constexpr int groups=8, chains=MltChains, dims=256;
        photonStorage.vertices.scratch(gpu,chains*offline::chainBytes());
        offline.vertices=photonStorage.vertices.as<void>();
        offline.groups=groups; offline.mltDims=dims;
        if (!mltReady) {
            const int boot=std::max(65536,std::min(pixels,1<<20));
            bMltF.reserve(gpu,size_t(boot)*4);
            offline.mltF=bMltF.as<float>(); offline.chains=boot;
            offline.mutations=0;
            launchChunks(OMltSample,boot);
            std::vector<float> f(static_cast<size_t>(boot));
            CU(cuMemcpyDtoHAsync(f.data(),bMltF.get(),f.size()*4,gpu.stream)); CU(cuStreamSynchronize(gpu.stream));
            // target cap from the even bootstrap samples; the odd ones (independent of the cap) estimate b' = E[min(f,cap)]
            // and seed the chains (see bidir::mltTarget)
            {
                // 4x the 99th percentile of the non-zero even samples (no cap with fewer than 200 of them)
                std::vector<float> even; even.reserve(size_t(boot/2+1));
                for (int i=0;i<boot;i+=2) if (f[size_t(i)]>0.f && std::isfinite(f[size_t(i)])) even.push_back(f[size_t(i)]);
                offline.mltCap=0.f;
                if (even.size()>=200) {
                    const size_t k=size_t(.99*double(even.size()));
                    std::nth_element(even.begin(),even.begin()+std::ptrdiff_t(k),even.end());
                    offline.mltCap=4.f*even[k];
                }
            }
            double total=0, sq=0; int used=0;
            for (int i=0;i<boot;++i) {
                double x=std::isfinite(f[size_t(i)])?std::max(0.f,f[size_t(i)]):0.f;
                if (offline.mltCap>0.f) x=std::min(x,double(offline.mltCap));
                if (i&1) { total+=x; sq+=x*x; ++used; f[size_t(i)]=float(x); } else f[size_t(i)]=0.f;
            }
            offline.mltB=float(total/std::max(1,used));
            mltBootSum=total; mltBootSq=sq; mltBootCount=used;
            bMltLarge.reserve(gpu,size_t(chains)*12); CU(cuMemsetD8Async(bMltLarge.get(),0,size_t(chains)*12,gpu.stream));
            std::vector<unsigned> seeds(static_cast<size_t>(chains));
            std::vector<double> cdf(static_cast<size_t>(boot)); double acc=0;
            for (int i=0;i<boot;++i) { acc+=std::isfinite(f[i])?std::max(0.f,f[i]):0.f; cdf[size_t(i)]=total>0?acc/total:double(i+1)/boot; }
            auto mix=[](unsigned x) { x^=x>>16; x*=0x7feb352dU; x^=x>>15; x*=0x846ca68bU; return x^(x>>16); };   // = hash32
            unsigned r=mix(offline.seed^0xb5297a4du);
            for (int c=0;c<chains;++c) {
                r=mix(r+0x9e3779b9u);
                const double u=(c+(r&0xffffff)/16777216.0)/chains;
                const int k=int(std::lower_bound(cdf.begin(),cdf.end(),u)-cdf.begin());
                seeds[size_t(c)]=mix(offline.seed^unsigned(std::min(k,boot-1))*0x85ebca6bu);
            }
            const size_t cd=size_t(chains)*dims;
            bMltX.reserve(gpu,cd*4); bMltMod.reserve(gpu,cd*4); bMltBackup.reserve(gpu,cd*4); bMltBackupMod.reserve(gpu,cd*4);
            CU(cuMemsetD32Async(bMltMod.get(),0,cd,gpu.stream));
            bMltCur.reserve(gpu,size_t(chains)*offline::splatListBytes());
            for (Buffer* b : {&bMltFc,&bMltIter,&bMltLast,&bMltRng,&bMltSeed}) b->reserve(gpu,size_t(chains)*4);
            std::vector<float> minus(size_t(chains),-1.f);
            upload(bMltFc,minus.data(),minus.size()*4);
            upload(bMltSeed,seeds.data(),seeds.size()*4);
            CU(cuMemsetD8Async(bMltIter.get(),0,size_t(chains)*4,gpu.stream)); CU(cuMemsetD8Async(bMltLast.get(),0,size_t(chains)*4,gpu.stream));
            bImage.reserve(gpu,f4*groups); CU(cuMemsetD8Async(bImage.get(),0,f4*groups,gpu.stream));
            mltTotal=0; mltReady=true;
        }
        offline.chains=chains; offline.mutations=16; offline.image=bImage.as<F4>();
        offline.mltX=bMltX.as<float>(); offline.mltMod=bMltMod.as<int>(); offline.mltBackup=bMltBackup.as<float>(); offline.mltBackupMod=bMltBackupMod.as<int>();
        offline.mltCur=reinterpret_cast<void*>(bMltCur.get()); offline.mltFc=bMltFc.as<float>(); offline.mltIter=bMltIter.as<int>();
        offline.mltLastLarge=bMltLast.as<int>(); offline.mltRng=bMltRng.as<unsigned>(); offline.mltSeed=bMltSeed.as<unsigned>();
        offline.mltLarge=bMltLarge.as<float>();
        launchChunks(OMltSample,chains);
        mltTotal+=double(chains)*offline.mutations;
        offline.mltTotal=float(mltTotal);
        {   // b from the bootstrap and every large step so far (converges with the run), and its relative variance
            std::vector<float> large(size_t(chains)*3);
            CU(cuMemcpyDtoHAsync(large.data(),bMltLarge.get(),large.size()*4,gpu.stream)); CU(cuStreamSynchronize(gpu.stream));
            double s=mltBootSum, q=mltBootSq, n=mltBootCount;
            for (int c=0;c<chains;++c) { s+=large[size_t(3*c)]; q+=large[size_t(3*c+1)]; n+=large[size_t(3*c+2)]; }
            const double b=n>0?s/n:0.0;
            offline.mltB=float(b);
            offline.mltBRelVar=b>0?float(std::max(0.0,q/n-b*b)/(n*b*b)):0.f;
        }
        launchOffline(OMltPublish,unsigned(W),unsigned(H));
    }
    ++bidirIterations;
}
size_t Renderer::PhotonStorage::bytes() const {
    return vertices.size()+count.size()+pathHead.size()+pathNext.size()+gridHead.size()+gridNext.size()+
           fineHead.size()+fineNext.size()+coarseHead.size()+coarseNext.size()+causticCount.size()+
           mediumList.size()+mediumCount.size()+mediumHead.size();
}

// Link only the strategies present on this pass. In particular the shared
// light pass for pure PT caustics has neither a general surface grid nor a
// path list. A buffer kept for later passes must never count as an active grid.
void Renderer::PhotonStorage::prepare(Device& gpu,OfflineParams& p,unsigned entries,bool sppm) {
    require(entries>0 && entries<=(1u<<30),"Photon grid exceeds 32-bit address space");
    unsigned bins=16;
    while(bins<2u*entries) bins<<=1;
    p.gridMask=bins-1;
    auto array=[&](Buffer& b,unsigned n) {
        b.scratch(gpu,size_t(n)*sizeof(unsigned));
        return b.as<unsigned>();
    };
    auto heads=[&](Buffer& b) {
        unsigned* a=array(b,bins);
        CU(cuMemsetD32Async(b.get(),0xffffffffu,bins,gpu.stream));
        return a;
    };
    auto counter=[&](Buffer& b) {
        unsigned* a=array(b,1);
        CU(cuMemsetD32Async(b.get(),0,1,gpu.stream));
        return a;
    };
    const bool density=sppm || p.bidirMode==1 || p.bidirMode==2;
    p.gridHead=density?heads(gridHead):nullptr;
    p.gridNext=density?array(gridNext,entries):nullptr;
    if(sppm) return;

    vertices.scratch(gpu,size_t(entries)*offline::vertexBytes());
    p.vertices=vertices.as<void>();
    p.vertexCount=counter(count);
    p.vertexCapacity=entries;
    const bool connections=p.bidirMode==1 || p.bidirMode==3;
    p.pathHead=connections?array(pathHead,p.lightPaths):nullptr;
    p.pathNext=connections?array(pathNext,entries):nullptr;

    static const bool footprint=hostOption::integer("SPECTRALGI_FOOTPRINT",1)!=0;
    const bool caustics=p.ptCaustics!=0;
    p.causticHead=caustics?heads(fineHead):nullptr;
    p.causticNext=caustics?array(fineNext,entries):nullptr;
    p.causticCount=caustics?counter(causticCount):nullptr;
    // Footprint grid (radius up to 4r) and volume grid (water).
    p.causticCell2=8.f*p.radius;
    p.causticHead2=caustics && footprint?heads(coarseHead):nullptr;
    p.causticNext2=caustics && footprint?array(coarseNext,entries):nullptr;
    // A VCM camera vertex may also use the list on all-bidirectional
    // iterations. Its connections need no PT hash grids or merge radius.
    const bool mediumPairs=caustics || (p.bidirMode==1 && p.volumes && p.volumeConnections);
    p.causticMediumCapacity=mediumPairs?entries:0;
    p.causticMedium=mediumPairs?array(mediumList,entries):nullptr;
    p.causticMediumCount=mediumPairs?counter(mediumCount):nullptr;
    p.mediumCell=2.f*p.mediumRadius;
    p.mediumHead=caustics && p.mediumRadius>0.f?heads(mediumHead):nullptr;
}

void Renderer::vcmPass(float radius,int lightPaths,bool camera) {
    offline.lightPaths=lightPaths;
    offline.radius=radius;
    offline.gridCell=2.f*radius;
    for(int a=0;a<3;++a) offline.gridLo[a]=offline.sceneCenter[a]-offline.sceneRadius;
    // Reserve from the number of paths actually launched. Grow to the
    // observed number of vertices if needed and keep that high-water mark.
    const unsigned initial=unsigned(lightPaths)*(offline.bidirMode==4?1u:2u);
    unsigned capacity=std::max(offline.vertexCapacity,initial);
    const int train=offline.guideTrain;
    const bool log=hostOption::integer("SPECTRALGI_OPTIX_LOG",0)>=4;
    for(unsigned attempt=0;;++attempt) {
        photonStorage.prepare(gpu,offline,capacity,false);
        // The counter keeps running after capacity is exceeded. Every
        // training observation (including disc scores) has already been
        // recorded on the first pass. Retrace only its image and vertices.
        if(attempt) offline.guideTrain=0;
        launchChunks(OVcmLight,lightPaths);
        offline.guideTrain=train;
        unsigned used=0;
        CU(cuMemcpyDtoHAsync(&used,photonStorage.count.get(),sizeof(used),gpu.stream));
        if(offline.causticCount)
            CU(cuMemcpyDtoHAsync(&lastCausticPhotons,photonStorage.causticCount.get(),sizeof(unsigned),gpu.stream));
        CU(cuStreamSynchronize(gpu.stream));
        if(log && (!offline.iteration || attempt || used>capacity))
            std::fprintf(stderr,"[SpectralGI] Photon map mode %d paths %d vertices %u/%u storage %zu bytes replay %u\n",
                         offline.bidirMode,lightPaths,used,capacity,photonStorage.bytes(),attempt);
        if(used<=capacity) break;
        require(attempt<4 && used<=(1u<<30),"Unable to store every light vertex after replay");
        capacity=std::min(1u<<30,used+used/4u);
        CU(cuMemsetD8Async(bImage.get(),0,size_t(offlineW)*offlineH*sizeof(F4),gpu.stream));
    }
    if(camera) launchTiles(OVcmCamera);
}

size_t Renderer::adaptiveLightFloor(size_t pixels,bool caustics) const {
    const size_t normal=std::clamp<size_t>(pixels,32768,262144);
    // The within-iteration differences include the randomized choice of beam slices.
    // Attributing all of it to camera noise starves the photon map: more photons also
    // reduce this term. Raise only the underwater PT floor, with an absolute cap.
    if (!caustics || !useWaterBeam()) return normal;
    static const int multiple=hostOption::value("SPECTRALGI_BEAM_FLOOR")?
        std::clamp(std::atoi(hostOption::value("SPECTRALGI_BEAM_FLOOR")),1,8):6;
    return std::max(normal,std::min<size_t>(pixels*size_t(multiple),786432));
}


// Denoiser AOVs and cinema flow for runs whose estimator is not the GPU path tracer (bidirectional integrators,
// CPU-only renders): the path tracer's first-hit albedo, normal and motion (32 samples per pixel) are written to the
// AOV buffers. A guide launch cannot touch the radiance or second moment.
void Renderer::aovPass(bool setup) {
    require(offlineW>0 && offlineH>0 && offline.albedo && offline.normal,"offline renderer is not prepared");
    compileFamily(Film);
    if (setup) {
        offlineBlock.reserve(gpu,sizeof(OfflineParams));
        const Params p=offlineLaunch(offlineW,offlineH,offlineCamera);
        upload(launchParams,&p,sizeof(p));
    }
    const unsigned keepPass=offline.pass;
    // 32 samples per pixel (4 launches of 8, distinct seeds): the denoisers' albedo / normal guides through wavy water
    // and glass were visibly noisy at 4 and the denoiser kept that noise as "detail"
    const int spl=offline.samplesPerLaunch; offline.samplesPerLaunch=8;
    for (int round=0;round<4;++round) {
        offline.pass=unsigned(8*round);
        launchTiles(OGuides);
    }
    offline.samplesPerLaunch=spl; offline.pass=keepPass;
    CU(cuStreamSynchronize(gpu.stream));
}
unsigned Renderer::mediumAt(float x,float y,float z) {
    // A live spectral shot may have a mask-specialized camera pipeline.
    // Film probes use a regular bank and must leave the active one intact.
    struct Restore {
        OfflineBank*& slot;
        OfflineBank* saved;
        ~Restore() { slot=saved; }
    } restore{bank,bank};
    if(!allEmitters) bank=&banks[shaders.mask!=0];
    compileFamily(Film);
    rebuildScene();                       // (only the geometry is needed: no lights, no settings)
    bProbe.reserve(gpu,4);
    offline.probe[0]=x; offline.probe[1]=y; offline.probe[2]=z; offline.probeResult=bProbe.as<unsigned>();
    offlineBlock.reserve(gpu,sizeof(OfflineParams));
    Params p=offlineLaunch(1,1,offlineCamera);
    // Live camera probes must ignore secondary-only entity volumes.
    // The ordinary offline probe and RayScene see all captured entities.
    if(!allEmitters) p.dryVolumes.count=0;
    upload(launchParams,&p,sizeof(p));
    launchOffline(OMediumAt,1,1);
    unsigned m=0; CU(cuMemcpyDtoHAsync(&m,bProbe.get(),4,gpu.stream)); CU(cuStreamSynchronize(gpu.stream));
    offline.probeResult=nullptr;
    if(!allEmitters && (m&255u)==3u) {
        const waterMask::View dry{dryVolumes.data(),unsigned(dryVolumes.size())};
        if(dry.excludes(x,y,z,1u)) return 0;
    }
    return m;
}
void Renderer::startCpu(int threads) {
    filmBytes();
    offline::cpuStart(exportCpuScene(),threads);
    cpuParticipated=true;
}

void Renderer::readOverflow(unsigned* out) {
    std::fill_n(out,4,0u);
    if(!offlineW || !offlineH) return;
    if(bOverflow.get()) CU(cuMemcpyDtoH(out,bOverflow.get(),4*sizeof(unsigned)));
    // CPU workers retain their final image after stop for readback. Their
    // counters belong to this film only if they worked on this job.
    if(cpuParticipated) {
        unsigned cpu[4]{};
        offline::cpuOverflow(cpu);
        for(int k=0;k<4;++k) out[k]+=cpu[k];
    }
}
// Resume of a paused job: the sums it had reached, its pass count and iteration index (seeds and radius schedules
// continue from there, so no random numbers repeat); the Adaptive state starts over (its guides retrain).
void Renderer::resumeOffline(const float* sum,const float* sumSq,const float* albedo,const float* normal,
                             const float* motion,int pass,int iteration) {
    require(offlineW>0 && offlineH>0 && offline.sum,"offline renderer is not prepared");
    const size_t bytes=size_t(offlineW)*offlineH*sizeof(F4);
    CU(cuStreamSynchronize(gpu.stream)); // prepareOffline uses asynchronous clears on a nonblocking stream.
    if (sum) CU(cuMemcpyHtoD(oSum.get(),sum,bytes));
    if (sumSq) CU(cuMemcpyHtoD(oSumSq.get(),sumSq,bytes));
    if (albedo) CU(cuMemcpyHtoD(oAlbedo.get(),albedo,bytes));
    if (normal) CU(cuMemcpyHtoD(oNormal.get(),normal,bytes));
    if (motion) CU(cuMemcpyHtoD(oMotion.get(),motion,bytes));
    offline.pass=unsigned(std::max(0,pass)); bidirIterations=std::max(0,iteration);
    adaptive.ready=false; mltReady=false;
    if (offline.integrator==7) adaptive.imageIterations=pass;   // set again when the Adaptive state starts
}
// One fixed rectangle per fresh film. Keep the full camera and global detector index
// for lens, filter, spectral sampling and direct disk integration. The host receives
// just the two moments, in the bottom-up order used by readOffline.
double Renderer::renderDetail(int samples,int x,int y,int w,int h,float* sum,float* sq) {
    require(offlineW>0 && offlineH>0 && offline.sum && offline.integrator<2,"detail requires a GPU camera path film");
    require(w>0 && h>0 && x>=0 && y>=0 && x<=offlineW-w && y<=offlineH-h,"detail outside film");
    require(samples>0 && samples<=16777216 && offline.pass<=16777216u-unsigned(samples),"invalid detail sample range");
    constexpr int side=512;
    const int batch=std::min(16,side*side/(std::min(side,w)*std::min(side,h)));
    double ms=0;
    while(samples>0) {
        const int count=std::min(batch,samples);
        const unsigned next=offline.pass+unsigned(count);
        for(int dy=0;dy<h;dy+=side) for(int dx=0;dx<w;dx+=side)
            ms+=renderOffline(count,x+dx,y+dy,std::min(side,w-dx),std::min(side,h-dy));
        // A tile touching both high edges already advanced pass in renderOffline.
        offline.pass=next;
        samples-=count;
    }
    CUDA_MEMCPY2D c{};
    c.srcMemoryType=CU_MEMORYTYPE_DEVICE;
    c.srcXInBytes=size_t(x)*sizeof(F4); c.srcY=size_t(y); c.srcPitch=size_t(offlineW)*sizeof(F4);
    c.dstMemoryType=CU_MEMORYTYPE_HOST;
    c.dstPitch=c.WidthInBytes=size_t(w)*sizeof(F4); c.Height=size_t(h);
    c.srcDevice=oSum.get(); c.dstHost=sum;
    CU(cuMemcpy2D(&c));
    c.srcDevice=oSumSq.get(); c.dstHost=sq;
    CU(cuMemcpy2D(&c));
    return ms;
}

void Renderer::readOffline(float* sum,float* sumSq,float* albedo,float* normal,float* motion) {
    const size_t bytes=size_t(offlineW)*offlineH*sizeof(F4);
    CU(cuStreamSynchronize(gpu.stream));
    if (sum) CU(cuMemcpyDtoH(sum,oSum.get(),bytes));
    if (sumSq) CU(cuMemcpyDtoH(sumSq,oSumSq.get(),bytes));
    if (albedo) CU(cuMemcpyDtoH(albedo,oAlbedo.get(),bytes));
    if (normal) CU(cuMemcpyDtoH(normal,oNormal.get(),bytes));
    if (motion) CU(cuMemcpyDtoH(motion,oMotion.get(),bytes));
}
void Renderer::denoiseTemporal(int w,int h,const float* color,const float* albedo,const float* normal,const float* motion,
                               const float* previous,float* output,bool first) {
    if (!cinemaDenoiser) {
        OptixDenoiserOptions options{};
        options.guideAlbedo=1; options.guideNormal=1;
        OX(optixDenoiserCreate(optix,OPTIX_DENOISER_MODEL_KIND_TEMPORAL,&options,&cinemaDenoiser));
    }
    const size_t rgb=size_t(w)*h*3*sizeof(float);
    if (w!=cinemaW || h!=cinemaH) {
        OptixDenoiserSizes sizes{};
        OX(optixDenoiserComputeMemoryResources(cinemaDenoiser,unsigned(w),unsigned(h),&sizes));
        cState.reserve(gpu,sizes.stateSizeInBytes); cScratch.reserve(gpu,sizes.withoutOverlapScratchSizeInBytes);
        for (Buffer* b : {&cColor,&cAlbedo,&cNormal,&cPrevious,&cOutput}) b->reserve(gpu,rgb);
        cFlow.reserve(gpu,size_t(w)*h*2*sizeof(float));
        cGuidePixel=sizes.internalGuideLayerPixelSizeInBytes;
        for (auto& g : cGuide) { g.reserve(gpu,std::max<size_t>(1,size_t(w)*h*cGuidePixel)); CU(cuMemsetD8Async(g.get(),0,g.size(),gpu.stream)); }
        OX(optixDenoiserSetup(cinemaDenoiser,gpu.stream,unsigned(w),unsigned(h),cState.get(),cState.size(),cScratch.get(),cScratch.size()));
        cinemaW=w; cinemaH=h; first=true;
    }
    // flow = current pixel - previous position of the same surface (pixels); invalid -> 0
    std::vector<float> flow(size_t(w)*h*2,0.f);
    for (int y=0;y<h;++y) for (int x=0;x<w;++x) {
        const size_t i=size_t(y)*w+x;
        if (motion && motion[4*i+3]>0.f) { flow[2*i]=x+.5f-motion[4*i]; flow[2*i+1]=y+.5f-motion[4*i+1]; }
    }
    CU(cuMemcpyHtoDAsync(cColor.get(),color,rgb,gpu.stream));
    CU(cuMemcpyHtoDAsync(cAlbedo.get(),albedo,rgb,gpu.stream));
    CU(cuMemcpyHtoDAsync(cNormal.get(),normal,rgb,gpu.stream));
    CU(cuMemcpyHtoDAsync(cFlow.get(),flow.data(),flow.size()*sizeof(float),gpu.stream));
    CU(cuMemcpyHtoDAsync(cPrevious.get(),first || !previous ? color : previous,rgb,gpu.stream));
    auto image=[&](const Buffer& b,unsigned pixel,OptixPixelFormat f) {
        return OptixImage2D{b.get(),unsigned(w),unsigned(h),unsigned(w)*pixel,pixel,f};
    };
    OptixDenoiserLayer layer{};
    layer.input=image(cColor,12,OPTIX_PIXEL_FORMAT_FLOAT3);
    layer.previousOutput=image(cPrevious,12,OPTIX_PIXEL_FORMAT_FLOAT3);
    layer.output=image(cOutput,12,OPTIX_PIXEL_FORMAT_FLOAT3);
    OptixDenoiserGuideLayer guide{};
    guide.albedo=image(cAlbedo,12,OPTIX_PIXEL_FORMAT_FLOAT3);
    guide.normal=image(cNormal,12,OPTIX_PIXEL_FORMAT_FLOAT3);
    guide.flow=image(cFlow,8,OPTIX_PIXEL_FORMAT_FLOAT2);
    const unsigned cur=cFrame&1u, prev=1u-cur;
    guide.previousOutputInternalGuideLayer=image(cGuide[prev],unsigned(cGuidePixel),OPTIX_PIXEL_FORMAT_INTERNAL_GUIDE_LAYER);
    guide.outputInternalGuideLayer=image(cGuide[cur],unsigned(cGuidePixel),OPTIX_PIXEL_FORMAT_INTERNAL_GUIDE_LAYER);
    OptixDenoiserParams settings{};
    settings.temporalModeUsePreviousLayers=first?0u:1u;
    OX(optixDenoiserInvoke(cinemaDenoiser,gpu.stream,&settings,cState.get(),cState.size(),&guide,&layer,1,0,0,cScratch.get(),cScratch.size()));
    CU(cuMemcpyDtoHAsync(output,cOutput.get(),rgb,gpu.stream));
    CU(cuStreamSynchronize(gpu.stream));
    ++cFrame;
}
void Renderer::denoiseUpscale(int w,int h,const float* color,const float* albedo,const float* normal,const float* motion,
                              float* output,bool first) {
    if (!upDenoiser) {
        OptixDenoiserOptions options{};
        options.guideAlbedo=1; options.guideNormal=1;
        OX(optixDenoiserCreate(optix,OPTIX_DENOISER_MODEL_KIND_TEMPORAL_UPSCALE2X,&options,&upDenoiser));
    }
    const size_t rgb=size_t(w)*h*3*sizeof(float), rgbOut=rgb*4;
    const int guideScale=std::getenv("SPECTRALGI_UPSCALE_GUIDE1") ? 1 : 2;   // internal guide layers at the output size
    if (w!=upW || h!=upH) {
        OptixDenoiserSizes sizes{};
        OX(optixDenoiserComputeMemoryResources(upDenoiser,unsigned(w),unsigned(h),&sizes));
        uState.reserve(gpu,sizes.stateSizeInBytes);
        uScratch.reserve(gpu,std::max(sizes.withoutOverlapScratchSizeInBytes,sizes.computeAverageColorSizeInBytes));
        for (Buffer* b : {&uColor,&uAlbedo,&uNormal}) b->reserve(gpu,rgb);
        for (Buffer& b : uOut) { b.reserve(gpu,rgbOut); CU(cuMemsetD8Async(b.get(),0,rgbOut,gpu.stream)); }
        uFlow.reserve(gpu,size_t(w)*h*2*sizeof(float));
        uAvg.reserve(gpu,4*sizeof(float));
        uGuidePixel=sizes.internalGuideLayerPixelSizeInBytes;
        for (Buffer& g : uGuide) {
            g.reserve(gpu,std::max<size_t>(1,size_t(guideScale*w)*(guideScale*h)*uGuidePixel));
            CU(cuMemsetD8Async(g.get(),0,g.size(),gpu.stream));
        }
        OX(optixDenoiserSetup(upDenoiser,gpu.stream,unsigned(w),unsigned(h),uState.get(),uState.size(),uScratch.get(),uScratch.size()));
        upW=w; upH=h; first=true;
    }
    std::vector<float> flow(size_t(w)*h*2,0.f);
    for (int y=0;y<h;++y) for (int x=0;x<w;++x) {
        const size_t i=size_t(y)*w+x;
        if (motion && motion[4*i+3]>0.f) { flow[2*i]=x+.5f-motion[4*i]; flow[2*i+1]=y+.5f-motion[4*i+1]; }
    }
    CU(cuMemcpyHtoDAsync(uColor.get(),color,rgb,gpu.stream));
    CU(cuMemcpyHtoDAsync(uAlbedo.get(),albedo,rgb,gpu.stream));
    CU(cuMemcpyHtoDAsync(uNormal.get(),normal,rgb,gpu.stream));
    CU(cuMemcpyHtoDAsync(uFlow.get(),flow.data(),flow.size()*sizeof(float),gpu.stream));
    auto image=[&](const Buffer& b,int iw,int ih,unsigned pixel,OptixPixelFormat f) {
        return OptixImage2D{b.get(),unsigned(iw),unsigned(ih),unsigned(iw)*pixel,pixel,f};
    };
    const unsigned cur=uFrame&1u, prev=1u-cur;
    OptixDenoiserLayer layer{};
    layer.input=image(uColor,w,h,12,OPTIX_PIXEL_FORMAT_FLOAT3);
    layer.previousOutput=image(uOut[prev],2*w,2*h,12,OPTIX_PIXEL_FORMAT_FLOAT3);
    layer.output=image(uOut[cur],2*w,2*h,12,OPTIX_PIXEL_FORMAT_FLOAT3);
    OptixDenoiserGuideLayer guide{};
    guide.albedo=image(uAlbedo,w,h,12,OPTIX_PIXEL_FORMAT_FLOAT3);
    guide.normal=image(uNormal,w,h,12,OPTIX_PIXEL_FORMAT_FLOAT3);
    guide.flow=image(uFlow,w,h,8,OPTIX_PIXEL_FORMAT_FLOAT2);
    guide.previousOutputInternalGuideLayer=image(uGuide[prev],guideScale*w,guideScale*h,unsigned(uGuidePixel),OPTIX_PIXEL_FORMAT_INTERNAL_GUIDE_LAYER);
    guide.outputInternalGuideLayer=image(uGuide[cur],guideScale*w,guideScale*h,unsigned(uGuidePixel),OPTIX_PIXEL_FORMAT_INTERNAL_GUIDE_LAYER);
    // AOV-type models (the upscalers among them) take the average log colour of the input instead of an intensity
    OX(optixDenoiserComputeAverageColor(upDenoiser,gpu.stream,&layer.input,uAvg.get(),uScratch.get(),uScratch.size()));
    OptixDenoiserParams settings{};
    settings.hdrAverageColor=uAvg.get();
    settings.temporalModeUsePreviousLayers=first?0u:1u;
    OX(optixDenoiserInvoke(upDenoiser,gpu.stream,&settings,uState.get(),uState.size(),&guide,&layer,1,0,0,uScratch.get(),uScratch.size()));
    CU(cuMemcpyDtoHAsync(output,uOut[cur].get(),rgbOut,gpu.stream));
    CU(cuStreamSynchronize(gpu.stream));
    ++uFrame;
}
offline::CpuScene Renderer::exportCpuScene() {
    offline::CpuScene c;
    c.dryVolumes=dryVolumes;
    c.quads.resize(sections.size()+(water.count!=0)+(spray.handle!=0));
    c.offsets.resize(c.quads.size());
    for (const auto& [key, section] : sections) {
        auto& quads=c.quads[section.instance];
        quads=section.host;
        for(auto& q:quads) if(q.material==waterMask::record) q={};
        for(auto id:section.water.twins) quads[id]={};
        if(section.seams) section.seams->suppress([&](unsigned id){ quads[id]={}; });
        if(section.replaceWater) for(auto id:section.water.original) quads[id]={};
        c.offsets[section.instance]={float(key[0]*16.0-originX),keyY(key)*16.0f,float(key[2]*16.0-originZ)};
    }
    c.atlas=cpuAtlas; c.atlasW=atlasWidth; c.atlasH=atlasHeight; c.atlasUvRows=atlasUvRows;
    if (hdriWidth>0) { c.hdri=hdriHost; c.hdriW=hdriWidth; c.hdriH=hdriHeight; }
    c.waves=waves;
    if(waves.climate) c.climateMap=climateMap;
    c.diffusionFaces=diffusionGraph.faces;
    c.diffusionSlots=diffusionGraph.slots;
    c.program=weightedProgram.empty()?program.words:weightedProgram;
    c.shaders=shaders;
    c.shaders.words=nullptr;
    if (waves.surface.columns) c.columns=surfaceAtlas.data;
    if (waves.falls.offset) {
        c.cascadeOffset=surfaceAtlas.falls.offset;
        c.cascadeSheets=surfaceAtlas.falls.bins;
    }
    if (waves.impulses) c.impulses=rippleField.tiles;
    if (waves.aeration) c.aeration=rippleField.hull->air.moments;
    if (waves.mist.count) c.mist=mistNodes;
    if (waves.bubbles.count) c.bubbles=bubbleNodes;
    auto down=[&](auto& vec,const Buffer& b,size_t count) {
        vec.resize(count);
        if (count && b.get()) CU(cuMemcpyDtoH(vec.data(),b.get(),count*sizeof(vec[0])));
    };
    if (waves.surface.retained) down(c.retained,retainedRain,c.columns.size());
    if (waves.ocean.height) down(c.seaHeight,ocean.controls,sea::PADDED*(ocean.wind.rate?sea::LAYERS:sea::BANDS));
    if (waves.ocean.crests.history) down(c.seaHistory,ocean.history,sea::BANDS*sea::CELLS);
    if (water.count) {
        const size_t id=sections.size();
        down(c.quads[id],water.faces,water.count);
        c.offsets[id]={float(water.window.x-originX),0.f,float(water.window.z-originZ)};
        c.waterInstance=unsigned(id+1);
        c.waterTop=water.lookup; c.waterRate=water.window.rate(); c.waterFine=water.fine;
    }
    if (spray.handle) {
        c.quads.back()=spray.parcels;
        c.offsets.back()={0.f,0.f,0.f};
    }
    if (pbrWidth==atlasWidth && pbrHeight==atlasHeight && pbrWidth>0) c.materials=materials;
    c.emitters=emitterHost;
    down(c.cells,lightCells,size_t(LIGHT_SLOTS)*LIGHT_CELLS);
    if(localLighting) down(c.lightPower,lightPower,LIGHT_CELLS);
    std::copy(lightOrigin,lightOrigin+3,c.lightOrigin);
    if (sky.map) {
        // A finite segment can see flash scattering even with a clear sky. Carry all
        // scalar terms (including the channel phase and extinction) and no GPU handles.
        const size_t extra=size_t(sky.patch.width)*sky.patch.height;
        const size_t pixels=1+STROKE_SAMPLES+size_t(sky.width)*sky.height+extra;
        c.sky=sky;
        hostCelestialData(c.sky);
        c.sky.cloud=c.sky.chart=0;
        c.sky.map=c.sky.columns=nullptr;
        c.sky.noise=c.sky.field=nullptr;
        c.sky.shadow.samples=nullptr;
        c.sky.airTransmission=nullptr;
        c.sky.glow=nullptr;
        c.sky.daylight.weights=nullptr;
        c.sky.drops.table=nullptr;
        c.sky.drops.projected=nullptr;
        c.sky.drops.amplitude=nullptr;
        if(sky.drops.table) {
            down(c.cloudProfile,cloudProfile,1);
            down(c.cloudColour,cloudColour,cloudDrops::angles+1);
            if(sky.drops.amplitude) down(c.cloudSingle,cloudSingle,size_t(sky.drops.end-sky.drops.first)+extra);
        }
        if (sky.daylight.weights)
            down(c.cloudDaylight,cloudDaylight,size_t(sky.daylight.end-sky.daylight.first)+extra);
        if(sky.glow) down(c.glow,glowField,GLOW_HEADER+size_t(sky.width)*(sky.height/2)+extra);
        down(c.airColumns,airColumns,airColumns.size()/sizeof(F4));
        if (sky.airTransmission)
            down(c.skyTransmission,skyTransmission,pixels);
        if (c.sky.rain.table) c.sky.rain.table=offline::rainProfiles();
        if (sky.shadow.samples) {
            // CPU film paths need the same 3D samples for finite cloud segments.
            // Copy only if the space between camera and scene intersects the layer.
            const float y=offlineCamera[1], lo=sky.shadow.base, hi=lo+1.f/sky.shadow.invHeight;
            if (std::max(y,offline.sceneCenter[1]+offline.sceneRadius)>lo &&
                std::min(y,offline.sceneCenter[1]-offline.sceneRadius)<hi) {
                down(c.cloudField,chartPixels,size_t(CLOUD_CHART)*CLOUD_CHART);
                c.cloudNoise.resize(size_t(CLOUD_DIM)*CLOUD_DIM*CLOUD_DIM);
                CUDA_MEMCPY3D copy{};
                copy.srcMemoryType=CU_MEMORYTYPE_ARRAY; copy.srcArray=cloudArray;
                copy.dstMemoryType=CU_MEMORYTYPE_HOST; copy.dstHost=c.cloudNoise.data();
                copy.dstPitch=copy.WidthInBytes=4*CLOUD_DIM;
                copy.dstHeight=copy.Height=copy.Depth=CLOUD_DIM;
                CU(cuMemcpy3D(&copy));
            }
            down(c.cloudTransmission,cloudTransmission,size_t(sky.shadow.width)*sky.shadow.width*sky.shadow.layers);
        }
        down(c.dome,skyMap,pixels);
    }
    down(c.env,env,size_t(ENV_W)*ENV_H); down(c.envCdf,envCdf,size_t(ENV_CDF));
    if (emitterCount>0) { down(c.emitterCdf,emitterCdf,size_t(emitterCount)); down(c.emitterHash,emitterHash,size_t(3*(emitterMask+1))); }
    c.hashMask=emitterMask;
    c.groupedLights=groupedLights;
    std::copy(offlineCamera.begin(),offlineCamera.end(),c.camera);
    c.width=offlineW; c.height=offlineH; c.flags=1|(offline.strict?32:0);
    c.settings=offline;
    c.photonPackets=photonPackets;
    return c;
}

} // namespace sgi
