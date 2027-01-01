// CPU linking and owner-thread publication for live and offline OptiX programs.
// Program images, scene state and the shared driver lifecycle live in renderer.cpp.
#include "renderer.h"
#include "compile_budget.h"

namespace sgi {

// SPECTRALGI_OPTIX_LOG=4: the continuation stack a raygen program needs = its largest state kept alive across a trace
// (the bytes saved and restored at every optixTrace / optixReorder of that program).
static void logLiveState(OptixProgramGroup group, OptixPipeline pipeline, const char* name) {
    OptixStackSizes s{};
    if (optixProgramGroupGetStackSize(group, &s, pipeline) == OPTIX_SUCCESS)
        std::fprintf(stderr, "[SpectralGI] live state %-24s %5u bytes\n", name, s.cssRG);
}

// Module compile split into OptiX tasks run on all cores (a cold compile of the 16 MB offline module takes tens of
// minutes on one slow core; the disk cache still serves warm loads instantly).
static OptixResult createModule(OptixDeviceContext ctx, const OptixModuleCompileOptions* compiler, const OptixPipelineCompileOptions* stages,
                                const char* ptx, size_t bytes, char* log, size_t* logSize, OptixModule* module,unsigned maxThreads=32) {
    OptixTask first{};
    OptixResult result = optixModuleCreateWithTasks(ctx, compiler, stages, ptx, bytes, log, logSize, module, &first);
    if (result != OPTIX_SUCCESS) return result;
    std::mutex lock; std::condition_variable changed;
    std::vector<OptixTask> queue{first}; int running = 0; OptixResult failure = OPTIX_SUCCESS;
    auto worker = [&] {
        std::unique_lock<std::mutex> hold(lock);
        for (;;) {
            changed.wait(hold, [&] { return !queue.empty() || running == 0; });
            if (queue.empty()) return;
            OptixTask task = queue.back(); queue.pop_back(); ++running;
            hold.unlock();
            OptixTask more[64]; unsigned created = 0;
            OptixResult r = optixTaskExecute(task, more, 64, &created);
            hold.lock();
            if (r != OPTIX_SUCCESS) failure = r;
            queue.insert(queue.end(), more, more + created); --running;
            changed.notify_all();
        }
    };
    const unsigned threads=std::max(1u,std::min(maxThreads,std::thread::hardware_concurrency()));
    std::vector<std::thread> pool;
    pool.reserve(threads);
    for(unsigned k=0;k<threads;++k) {
        try { pool.emplace_back(worker); }
        catch(const std::system_error&) { break; }  // continue with the threads already running
    }
    if(pool.empty()) worker();
    for(auto& t:pool) t.join();
    if (failure != OPTIX_SUCCESS) return failure;
    OptixModuleCompileState state{};
    result = optixModuleGetCompilationState(*module, &state);
    if (result != OPTIX_SUCCESS) return result;
    return state == OPTIX_MODULE_COMPILE_STATE_COMPLETED ? OPTIX_SUCCESS : OPTIX_ERROR_INTERNAL_COMPILER_ERROR;
}
static int registerLimit() {
    char value[16]{};
    const DWORD n = GetEnvironmentVariableA("SPECTRALGI_REGISTERS", value, sizeof(value));
    return n > 0 && n < sizeof(value) ? std::atoi(value) : OPTIX_COMPILE_DEFAULT_MAX_REGISTER_COUNT;
}

Renderer::LivePipeline::~LivePipeline() {
    if (handle) optixPipelineDestroy(handle);
    for (auto g:groups) if (g) optixProgramGroupDestroy(g);
    if (module) optixModuleDestroy(module);
}

// One pollable job per immutable program, shared even across a pack
// change, F8 toggle or world switch. The workers only borrow the module
// image and OptiX context. They never select a bank or enqueue a GPU copy.
template<class Result,class Build>
static bool linkReady(std::future<Result>& task,CUcontext context,Build build) {
    if(!task.valid()) {
        try {
            task=std::async(std::launch::async,[context,build] {
                CurrentContext current(context);
                return build();
            });
        } catch(const std::system_error&) {
            return true; // no worker thread available, let the normal synchronous path link it
        }
    }
    return task.wait_for(std::chrono::seconds(0))==std::future_status::ready;
}

static std::uint64_t compilerMemory() {
    std::uint64_t available=0;
#ifdef _WIN32
    MEMORYSTATUSEX memory{};
    memory.dwLength=sizeof(memory);
    if(GlobalMemoryStatusEx(&memory)) available=std::min(memory.ullAvailPhys,memory.ullAvailPageFile);
#endif
    return available;
}

static unsigned backgroundThreads() {
    const unsigned cpus=std::thread::hardware_concurrency();
    return std::max(1u,std::min(6u,cpus/2));
}

Renderer::LiveModule Renderer::chooseLive(bool spectral,graphics::Mask mask) const {
    if(spectral && !liveCode[SpectralCamera].empty()) return SpectralCamera;
    return mask&graphics::TransportStages ? ProgrammableWalk : FixedWalk;
}

// The first programmable spectral preview can let OptiX eliminate
// inactive stages at link time. Pin the complete verified mask, including
// post dependencies. A different pack can reuse the same code if its
// stages match. Every other mask has an independent general bank.
Renderer::OfflineBank& Renderer::spectrumBank(graphics::Mask mask,bool preparing) {
    if(!(mask&graphics::TransportStages)) return banks[0];
    auto& custom=banks[1];
    auto& pinned=banks[2];
    static const bool enabled=[] {
        const char* value=hostOption::value("SPECTRALGI_SPECIALIZE");
        return !value || std::atoi(value)!=0;
    }();
    if(preparing && enabled && !pinned.boundMask && !custom.compiled[LiveSpectrum]) {
        pinned.familyPtx[LiveSpectrum]=custom.familyPtx[LiveSpectrum];
        pinned.familyPtx[SingleSpectrum]=custom.familyPtx[SingleSpectrum];
        pinned.boundMask=mask;
    }
    return pinned.boundMask==mask?pinned:custom;
}

bool Renderer::prepareLive(int flags,graphics::Mask mask) {
    const bool spectral=(flags&SPECTRAL_WALK) || (mask&graphics::ContinuousStages);
    const auto kind=chooseLive(spectral,mask);
    const bool camera=livePipelines[kind] || linkReady(pendingLive[kind],gpu.context,
        [this,kind] { return linkLive(kind,true); });
    if(!spectral) return camera;
    auto& target=spectrumBank(mask,true);
    const auto code=target.familyPtx[LiveSpectrum];
    require(!code.empty(),"missing spectral program");
    // Start both tasks on the first poll. Do not switch to any finished
    // program until render() supplies the actual validated camera.
    const bool paths=target.compiled[LiveSpectrum] || linkReady(target.spectrum,gpu.context,
        [this,code,bound=target.boundMask] { return linkSpecialized(LiveSpectrum,code,bound,true); });
    // A recording can opt into a stable throughput before advancing
    // the take. Ordinary play still waits only for the required walks.
    // Never start a third cold link while camera and packet are busy.
    constexpr int preload=1<<30; // preparation hint only, never stored as a frame flag
    if(!camera || !(flags&preload) || !(flags&4) || !transmissionLimit() || cameraSplits()<2 ||
       target.familyPtx[SingleSpectrum].empty() || target.compiled[SingleSpectrum] || target.transmitFailed)
        return camera && paths;
    if(!paths && !target.transmission.valid() &&
       !compiler::overlap(std::getenv("SPECTRALGI_COMPILER_JOBS"),std::thread::hardware_concurrency(),
                          compilerMemory(),code.size(),target.familyPtx[SingleSpectrum].size())) return false;
    return pollTransmission(target) && paths;
}

bool Renderer::pollTransmission(OfflineBank& target) {
    const auto code=target.familyPtx[SingleSpectrum];
    return linkReady(target.transmission,gpu.context,
        [this,code,bound=target.boundMask] { return linkSpecialized(SingleSpectrum,code,bound,true); });
}

Renderer::LinkedLive Renderer::linkLive(LiveModule kind,bool background) const {
    const auto start=std::chrono::steady_clock::now();
    const auto code=liveCode[kind];
    const auto* ptx=code.data();
    const size_t bytes=code.size();
    auto next=std::make_unique<LivePipeline>();
    auto& module=next->module;
    auto& groups=next->groups;
    auto& pipeline=next->handle;
    const bool verbose=hostOption::integer("SPECTRALGI_OPTIX_LOG",0)>=4;
    OptixModuleCompileOptions compiler{};
    compiler.maxRegisterCount = registerLimit();
    compiler.optLevel = OPTIX_COMPILE_OPTIMIZATION_LEVEL_3;
    compiler.debugLevel = OPTIX_COMPILE_DEBUG_LEVEL_NONE;
    OptixPipelineCompileOptions stages{};
    stages.traversableGraphFlags = OPTIX_TRAVERSABLE_GRAPH_FLAG_ALLOW_SINGLE_LEVEL_INSTANCING;
    stages.numPayloadValues = 1;        // the ray length for the any-hit program (scene.cuh trace)
    stages.numAttributeValues = 2;
    stages.pipelineLaunchParamsVariableName = "params";
    stages.usesPrimitiveTypeFlags = OPTIX_PRIMITIVE_TYPE_FLAGS_TRIANGLE;
    stages.allowOpacityMicromaps = panelSubdivision>0;
    char log[8192]{};
    size_t logSize = sizeof(log);
    auto result = createModule(optix, &compiler, &stages, ptx, bytes, log, &logSize, &module, background?backgroundThreads():32u);
    log[sizeof(log)-1] = 0;
    if (verbose && log[0]) std::fprintf(stderr,"[SpectralGI/OptiX module] %s\n",log);
    checkOptix(result, "optixModuleCreate", log);
    std::array<OptixProgramGroupDesc, ProgramCount> desc{};
    const char* rays[] = {"__raygen__photons", "__raygen__camera", "__raygen__resolve", "__raygen__display",
                          "__raygen__envBake", "__raygen__envRows", "__raygen__envMarginal", "__raygen__exposure",
                          "__raygen__lightGrid", "__raygen__walk", "__raygen__finish", "__raygen__restir", "__raygen__restirGi",
                          "__raygen__walkGi", "__raygen__cloudVolume", "__raygen__cloudField", "__raygen__airColumns", "__raygen__weatherMap", "__raygen__cloudTransmission",
                          "__raygen__skyPlate",
                          "__raygen__precipitate", "__raygen__rainDevelop",
                          "__raygen__waterHeight", "__raygen__waterMesh", "__raygen__lampImage", "__raygen__waterPath"};
    static_assert(sizeof(rays)/sizeof(rays[0]) == Miss, "one entry point per raygen program");
    for (int i=0; i<Miss; ++i) {
        desc[i].kind = OPTIX_PROGRAM_GROUP_KIND_RAYGEN;
        desc[i].raygen.module = module;
        desc[i].raygen.entryFunctionName = rays[i];
    }
    desc[Miss].kind = OPTIX_PROGRAM_GROUP_KIND_MISS;
    // no miss and no closest-hit program: trace() reads the hit object (scene.cuh)
    desc[Hit].kind = OPTIX_PROGRAM_GROUP_KIND_HITGROUP;
    desc[Hit].hitgroup.moduleAH = module;
    desc[Hit].hitgroup.entryFunctionNameAH = "__anyhit__trace";
    // The two contexts use the same launch IDs. Only these groups are
    // exported by the offline preparation module and need stack space.
    std::array<bool,ProgramCount> active{};
    if (kind==OfflineTables) {
        for (Program id : {EnvBake,EnvRows,EnvMarginal,LightGrid,CloudVolume,CloudField,AirColumns,
                           WeatherMap,CloudTransmission,Precipitate,RainDevelop,WaterHeight,WaterMesh,WaterPath,Miss,Hit})
            active[id]=true;
    } else {
        active.fill(true);
        if (kind==SpectralCamera)
            for (Program id : {Photons,Walk,WalkGi,Restir,RestirGi,LampImage}) active[id]=false;
    }
    std::array<OptixProgramGroup,ProgramCount> linked{};
    unsigned count=0;
    OptixProgramGroupOptions groupOptions{};
    for (int i=0; i<ProgramCount; ++i) {
        if (!active[i]) continue;
        log[0] = 0;
        logSize = sizeof(log);
        result = optixProgramGroupCreate(optix, &desc[i], 1, &groupOptions, log, &logSize, &groups[i]);
        log[sizeof(log)-1] = 0;
        checkOptix(result, "optixProgramGroupCreate", log);
        linked[count++]=groups[i];
    }
    OptixPipelineLinkOptions link{};
    link.maxTraceDepth = 1; // All bounces and shadow rays run iteratively from raygen.
    log[0] = 0;
    logSize = sizeof(log);
    result = optixPipelineCreate(optix, &stages, &link, linked.data(), count, log, &logSize, &pipeline);
    log[sizeof(log)-1] = 0;
    checkOptix(result, "optixPipelineCreate", log);
    OptixStackSizes stack{};
    for (auto group : groups) if (group) OX(optixUtilAccumulateStackSizes(group, &stack, pipeline));
    if (verbose) for (int i=0; i<Miss; ++i) if (groups[i]) logLiveState(groups[i], pipeline, rays[i]);
    unsigned traversal{}, state{}, continuation{};
    OX(optixUtilComputeStackSizes(&stack, 1, 0, 0, &traversal, &state, &continuation));
    OX(optixPipelineSetStackSize(pipeline, traversal, state, continuation, 2));
    LinkedLive resultSet;
    for (int i=0; i<ProgramCount; ++i) if (groups[i]) OX(optixSbtRecordPackHeader(groups[i], &resultSet.headers[i]));
    resultSet.pipeline=std::move(next);
    static constexpr const char* names[LiveModules]={"fixed live walk","programmable live walk","spectral camera","offline preparation"};
    if (verbose) std::fprintf(stderr,"[SpectralGI] Compiled %s in %.3f s\n",names[kind],
            std::chrono::duration<double>(std::chrono::steady_clock::now()-start).count());
    return resultSet;
}

void Renderer::selectLive(LiveModule kind) {
    auto& slot=livePipelines[kind];
    if (slot) { live=slot.get(); return; }
    auto& task=pendingLive[kind];
    auto linked=task.valid()?task.get():linkLive(kind,false);
    auto& next=linked.pipeline;
    auto& groups=next->groups;
    auto& tables=next->tables;
    auto& sbtHeaders=next->records;
    upload(sbtHeaders,linked.headers.data(),sizeof(linked.headers));
    for (int i=0; i<Miss; ++i) {
        if (!groups[i]) continue;
        auto& t = tables[i];
        t.raygenRecord = sbtHeaders.get() + i * sizeof(SbtHeader);
        t.missRecordBase = sbtHeaders.get() + Miss * sizeof(SbtHeader);
        t.missRecordCount = 1;
        t.missRecordStrideInBytes = sizeof(SbtHeader);
        t.hitgroupRecordBase = sbtHeaders.get() + Hit * sizeof(SbtHeader);
        t.hitgroupRecordCount = 1;
        t.hitgroupRecordStrideInBytes = sizeof(SbtHeader);
    }
    slot=std::move(next);
    live=slot.get();
}

Renderer::OfflinePipeline::~OfflinePipeline() {
    if (handle) optixPipelineDestroy(handle);
    for (auto g : groups) if (g) optixProgramGroupDestroy(g);
    if (module) optixModuleDestroy(module);
}

// Only an undecided or photon-based plan needs VCM. A water camera
// with dispersion can overlap the two long cold links without loading
// any light-path program. Only the owner publishes headers to the SBT.
void Renderer::prepareAdaptive(bool reconnect) {
    if(bank->familyPtx[Bdpt].empty() || !offlineImage) return; // legacy monolithic program
    constexpr Family rest[]={Vcm, AdaptiveTiles, Film};
    const auto available=compilerMemory();
    const char* jobs=std::getenv("SPECTRALGI_COMPILER_JOBS");
    const unsigned cores=std::thread::hardware_concurrency();
    const bool cameraOnly=offline.adaptiveMerging==5;
    auto needed=[&](Family f) {
        return !(cameraOnly && f==Vcm) && !bank->compiled[f];
    };
    auto fits=[&](Family f) {
        if(!needed(f)) return false;
        size_t peer=0;
        for(auto g:rest) if(g!=f && needed(g)) peer=std::max(peer,bank->familyPtx[g].size());
        return compiler::overlap(jobs,cores,available,bank->familyPtx[f].size(),peer);
    };
    // A smaller machine can overlap VCM with tiles, then link Reconnect
    // by itself. Never keep a speculative module past the first request.
    const Family rc=reconnectFamily();
    const Family worker=reconnect && fits(rc)?rc:Vcm;
    if(worker==Vcm && !fits(Vcm)) return;
    const auto code=bank->familyPtx[worker];
    try {
        std::future<LinkedFamily> job;
        linkReady(job,gpu.context,[this,worker,code,mask=bank->boundMask] { return linkSpecialized(worker,code,mask,true); });
        if(!job.valid()) return;
        const char* logLevel=std::getenv("SPECTRALGI_OPTIX_LOG");
        if(logLevel && std::atoi(logLevel)>=3)
            std::fprintf(stderr,"[SpectralGI] Linking Adaptive programs in two jobs with %llu MiB available\n",
                         static_cast<unsigned long long>(available>>20));
        for(auto f:rest) if(f!=worker && needed(f))
            publishFamily(f,linkSpecialized(f,bank->familyPtx[f],bank->boundMask,true));
        publishFamily(worker,job.get());
    } catch(const std::exception& e) {
        // The future joins on unwinding. The regular path below reuses
        // everything published and reports any persistent link error.
        std::fprintf(stderr,"[SpectralGI] Retrying offline compilation serially: %s\n",e.what());
    }
}

Renderer::Family Renderer::reconnectFamily() const {
    // The selection must hold for the entire film, including later
    // iterations where a previously empty photon grid becomes usable.
    if(allowsCameraMerging() || bank->compiled[Reconnect] || bank->familyPtx[CameraReconnect].empty())
        return Reconnect;
    static const bool enabled=hostOption::integer("SPECTRALGI_CAMERA_RECONNECT",1)!=0;
    return enabled?CameraReconnect:Reconnect;
}

void Renderer::preparePrograms(int mode,bool reconnect) {
    // The live and frozen renderers have independent banks. At most one
    // custom mask per renderer may specialize. A second mask uses the
    // general bank, even when reloading a long sequence of packs.
    if(allEmitters && mode==7 && (shaders.mask&graphics::TransportStages) && !banks[1].familyPtx[Bdpt].empty()) {
        static const bool specialize=hostOption::integer("SPECTRALGI_OFFLINE_SPECIALIZE",1)!=0;
        if(specialize) {
            auto& pinned=banks[2];
            if(!pinned.boundMask && !banks[1].compiled[AdaptiveTiles] && !banks[1].compiled[CameraTiles]) {
                pinned.familyPtx=banks[1].familyPtx;
                pinned.boundMask=shaders.mask;
            }
            bank=pinned.boundMask==shaders.mask?&pinned:&banks[1];
        }
    }
    if(mode<2) {
        compileFamily(offline.manifold?Manifold:Core);
        return;
    }
    // Forced path tracing without photons has no bidirectional launches.
    const bool plain=mode==7 && offline.adaptiveMerging==5;
    if(mode==7 && (!plain || reconnect) && !bank->compiled[AdaptiveTiles]) prepareAdaptive(reconnect);
    compileFamily(Film); // camera guides and iteration accumulation
    switch (mode) {
    case 2: compileFamily(Bdpt); break;
    case 3: case 4: compileFamily(Vcm); break;
    case 5: compileFamily(Sppm); break;
    case 6: compileFamily(Mlt); break;
    case 7:
        // The small module folds out photon merging, reconnection and
        // the multi-sample reduction. Reuse an already compiled general
        // kernel rather than adding a cold link to a running session.
        if(plain && !reconnect && !bank->compiled[AdaptiveTiles] && !bank->familyPtx[CameraTiles].empty() &&
           cameraSequence(cameraTileSamples()) &&
           hostOption::integer("SPECTRALGI_CAMERA_TILES",1)) {
            try {
                compileFamily(CameraTiles);
                break;
            } catch(const std::exception& e) {
                std::fprintf(stderr,"[SpectralGI] Using general Adaptive kernel: %s\n",e.what());
            }
        }
        if(!plain) compileFamily(Vcm);
        compileFamily(AdaptiveTiles);
        if(reconnect) {
            if(reconnectFamily()==CameraReconnect) {
                try {
                    compileFamily(CameraReconnect);
                    break;
                } catch(const std::exception& e) {
                    std::fprintf(stderr,"[SpectralGI] Using general reconnection kernel: %s\n",e.what());
                }
            }
            compileFamily(Reconnect);
        }
        break;
    }
}

void Renderer::compileFamily(Family family) {
    auto& compiled=bank->compiled;
    auto& familyPtx=bank->familyPtx;
    if (compiled[family]) return;
    const bool interactive=family>=LiveSpectrum;
    require(interactive?!familyPtx[family].empty():offlineImage!=nullptr,"missing spectral program");
    const bool monolithic=!interactive && familyPtx[Bdpt].empty();
    if (monolithic && family!=Core) {
        // An isolated ray scene can be the first caller in this bank.
        compileFamily(Core);
        return;
    }
    auto& job=family==LiveSpectrum?bank->spectrum:bank->transmission;
    if(interactive) publishFamily(family,job.valid()?job.get():linkSpecialized(family,familyPtx[family],bank->boundMask,false));
    else if(bank->boundMask) publishFamily(family,linkSpecialized(family,familyPtx[family],bank->boundMask,false));
    else publishFamily(family,linkFamily(family,familyPtx[family],monolithic));
}

// Overlap the optional specialization with the ordinary inline walk.
// A signed or dispersive sample never depends on compilation finishing.
bool Renderer::transmissionReady() {
    if(bank->compiled[SingleSpectrum]) return true;
    if(bank->transmitFailed) return false;
    try {
        static const bool sync=hostOption::value("SPECTRALGI_TRANSMISSION_SYNC")!=nullptr;
        if(!sync && !pollTransmission(*bank)) return false;
        compileFamily(SingleSpectrum);
        return true;
    } catch(const std::exception& e) {
        bank->transmitFailed=true;
        std::fprintf(stderr,"[SpectralGI] Inline wavelength fallback: %s\n",e.what());
        return false;
    }
}

Renderer::LinkedFamily Renderer::linkSpecialized(Family family,std::string_view ptx,graphics::Mask mask,bool background) const {
    if(mask) {
        try {
            return linkFamily(family,ptx,false,background,mask);
        } catch(const std::exception& e) {
            std::fprintf(stderr,"[SpectralGI] Retrying program without stage specialisation: %s\n",e.what());
        }
    }
    return linkFamily(family,ptx,false,background);
}

Renderer::LinkedFamily Renderer::linkFamily(Family family,std::string_view ptx,bool monolithic,bool background,graphics::Mask stageMask) const {
    const bool interactive=family>=LiveSpectrum;
    static constexpr const char* labels[]={"pt","bdpt","vcm","sppm","mlt","adaptive","reconnection","queries","manifold","film","camera tiles","camera reconnection","interactive","monochrome"};
    static constexpr struct Entry { Family family; const char* name; } entries[]={
        {Core,"offline"}, {Bdpt,"bdpt"}, {Film,"accumulate"}, {Vcm,"vcmLight"}, {Vcm,"vcmCamera"},
        {Sppm,"sppmCamera"}, {Sppm,"sppmGrid"}, {Sppm,"sppmPhoton"}, {Sppm,"sppmUpdate"},
        {Mlt,"mltSample"}, {Mlt,"mltPublish"}, {Film,"mediumAt"},
        {AdaptiveTiles,"guideBuild"}, {AdaptiveTiles,"tilePT"}, {Vcm,"tileBidir"},
        {AdaptiveTiles,"tileStats"}, {AdaptiveTiles,"tileFold"}, {Reconnect,"reconFold"}, {Reconnect,"tilePTRecon"},
        {Queries,"queries"}, {Manifold,"manifold"}, {Film,"guides"}, {LiveSpectrum,"spectral"}, {Bdpt,"bdptLight"}, {SingleSpectrum,"transmit"},
        {CameraTiles,"guideBuild"}, {CameraTiles,"tilePT"},
        {CameraReconnect,"reconFold"}, {CameraReconnect,"tilePTRecon"}
    };
    static_assert(std::size(entries)==OfflinePrograms && std::size(labels)==FamilyCount);
    const auto start=std::chrono::steady_clock::now();
    auto next=std::make_unique<OfflinePipeline>();
    LinkedFamily linked;
    OptixModuleCompileOptions compiler{};
    compiler.maxRegisterCount=registerLimit();
    compiler.optLevel=OPTIX_COMPILE_OPTIMIZATION_LEVEL_3;
    compiler.debugLevel=OPTIX_COMPILE_DEBUG_LEVEL_NONE;
    OptixPipelineCompileOptions stages{};
    stages.traversableGraphFlags=OPTIX_TRAVERSABLE_GRAPH_FLAG_ALLOW_SINGLE_LEVEL_INSTANCING;
    stages.numPayloadValues=1; stages.numAttributeValues=2;
    stages.pipelineLaunchParamsVariableName="params";
    stages.usesPrimitiveTypeFlags=OPTIX_PRIMITIVE_TYPE_FLAGS_TRIANGLE;
    stages.allowOpacityMicromaps=panelSubdivision>0;
    char log[8192]{}; size_t logSize=sizeof(log);
    // A bound value must match the actual parameter block on every launch.
    // Only the stage mask is static. All expression data, offsets and
    // environment uniforms remain mutable across frames and hot reloads.
    OptixModuleCompileBoundValueEntry bound{offsetof(Params,shaders)+offsetof(graphics::View,mask),
                                           sizeof(stageMask),&stageMask,"graphics stages"};
    if(stageMask) {
        compiler.boundValues=&bound;
        compiler.numBoundValues=1;
    }
    checkOptix(createModule(optix,&compiler,&stages,ptx.data(),ptx.size(),log,&logSize,&next->module,family==SingleSpectrum?4u:background?backgroundThreads():32u),
               "optixModuleCreate (offline)",log);
    // A failed compilation never replaces working programs. The local owner cleans up even a partial pipeline.
    auto& slot=linked.slots;
    slot.fill(-1);
    unsigned count=0;
    OptixProgramGroupOptions groupOptions{};
    auto add=[&](OptixProgramGroupDesc desc) {
        logSize=sizeof(log);
        checkOptix(optixProgramGroupCreate(optix,&desc,1,&groupOptions,log,&logSize,&next->groups[count]),
                   "optixProgramGroupCreate (offline)",log);
        return count++;
    };
    for (int k=0;k<OfflinePrograms;++k) if ((monolithic && entries[k].family<CameraTiles) || entries[k].family==family) {
        std::string name=std::string("__raygen__")+entries[k].name;
        OptixProgramGroupDesc desc{};
        desc.kind=OPTIX_PROGRAM_GROUP_KIND_RAYGEN;
        desc.raygen.module=next->module;
        desc.raygen.entryFunctionName=name.c_str();
        slot[k]=int(add(desc));
    }
    OptixProgramGroupDesc miss{}, hit{};
    miss.kind=OPTIX_PROGRAM_GROUP_KIND_MISS;
    hit.kind=OPTIX_PROGRAM_GROUP_KIND_HITGROUP;
    hit.hitgroup.moduleAH=next->module;
    hit.hitgroup.entryFunctionNameAH="__anyhit__trace";
    linked.miss=add(miss);
    linked.hit=add(hit);
    OptixPipelineLinkOptions link{}; link.maxTraceDepth=1;
    logSize=sizeof(log);
    checkOptix(optixPipelineCreate(optix,&stages,&link,next->groups.data(),count,log,&logSize,&next->handle),
               "optixPipelineCreate (offline)",log);
    OptixStackSizes stack{};
    auto& records=linked.headers;
    for (unsigned i=0;i<count;++i) {
        OX(optixUtilAccumulateStackSizes(next->groups[i],&stack,next->handle));
        OX(optixSbtRecordPackHeader(next->groups[i],&records[i]));
    }
    unsigned traversal{}, state{}, continuation{};
    OX(optixUtilComputeStackSizes(&stack,1,0,0,&traversal,&state,&continuation));
    OX(optixPipelineSetStackSize(next->handle,traversal,state,continuation,2));
    linked.count=count;
    const char* level=std::getenv("SPECTRALGI_OPTIX_LOG");
    const bool verbose=level && std::atoi(level)>=4;
    if(verbose) {
        for(int k=0;k<OfflinePrograms;++k) if(slot[k]>=0)
            logLiveState(next->groups[slot[k]],next->handle,entries[k].name);
    }
    linked.pipeline=std::move(next);
    const double elapsed=std::chrono::duration<double>(std::chrono::steady_clock::now()-start).count();
    if (verbose || elapsed>.5)
        std::fprintf(stderr,"[SpectralGI] %s module %s loaded in %.3f s\n",interactive?"Live":"Offline",monolithic?"full":labels[family],elapsed);
    return linked;
}

void Renderer::publishFamily(Family family,LinkedFamily linked) {
    auto& next=linked.pipeline;
    upload(next->records,linked.headers.data(),linked.count*sizeof(SbtHeader));
    for(int k=0;k<OfflinePrograms;++k) if(linked.slots[k]>=0) {
        auto& tb=bank->tables[k];
        tb.raygenRecord=next->records.get()+linked.slots[k]*sizeof(SbtHeader);
        tb.missRecordBase=next->records.get()+linked.miss*sizeof(SbtHeader);
        tb.missRecordCount=1; tb.missRecordStrideInBytes=sizeof(SbtHeader);
        tb.hitgroupRecordBase=next->records.get()+linked.hit*sizeof(SbtHeader);
        tb.hitgroupRecordCount=1; tb.hitgroupRecordStrideInBytes=sizeof(SbtHeader);
        bank->pipelines[k]=next->handle;
    }
    bank->compiled[family]=std::move(next);
}

} // namespace sgi
