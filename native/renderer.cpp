// OptiX context lifetime, program archives, graphics state and shared textures.
#include "renderer.h"
#include "live/history_log.h"
#include "lightning.h"
#include "entrainment.h"
#include "rain_storage.cuh"
#include "packet_proposal.h"
#include "graphics_fold.h"
#include "fresnel_lut.h"
#include "brushed_lut.h"
#include <optix_function_table_definition.h>

namespace sgi {

// optixInitWithHandle writes the process-wide dispatch table, even if a second handle already exists.
// Only the first renderer may initialise it and the last one unload it. No lock in the render loops.
namespace {
std::mutex runtimeLock;
void* library = nullptr;
unsigned users = 0;

void acquireOptix() {
    std::lock_guard<std::mutex> lock(runtimeLock);
    if (!users) {
        const auto status = optixInitWithHandle(&library);
        if (status != OPTIX_SUCCESS) {
            if (library) optixUninitWithHandle(std::exchange(library,nullptr));
            throw std::runtime_error("Cannot load the OptiX driver, error " + std::to_string(status));
        }
    }
    ++users;
}
void releaseOptix() {
    std::lock_guard<std::mutex> lock(runtimeLock);
    if (--users==0) optixUninitWithHandle(std::exchange(library,nullptr));
}
} // namespace

void optixLog(unsigned level, const char* tag, const char* message, void*) {
    // Warnings/errors reach the normal launcher log, including driver-side failures.
    static const unsigned verbose = []{ char v[8]{}; return GetEnvironmentVariableA("SPECTRALGI_OPTIX_LOG",v,sizeof(v))>0 ? unsigned(std::atoi(v)) : 2u; }();
    if (level <= verbose) std::fprintf(stderr, "[SpectralGI/OptiX %s] %s\n", tag, message);
}

// The archive format for live and offline programs. All views
// are owned by a shared immutable image, never a Java array or the process-wide registry.
static std::vector<std::string_view> unpackPrograms(std::string_view data) {
    if (data.substr(0,4)!="SGM1") return {data}; // raw OptiX IR or monolithic PTX from a native caller
    data.remove_prefix(4);
    auto readSize=[&]() {
        require(data.size()>=4,"truncated module header");
        uint32_t n{};
        std::memcpy(&n,data.data(),4);
        data.remove_prefix(4);
        return n;
    };
    const auto count=readSize();
    require(count>0 && count<=64,"invalid module count");
    std::vector<std::string_view> result;
    for (unsigned i=0;i<count;++i) {
        const auto n=readSize();
        require(n>0 && n<=data.size(),"truncated module");
        result.push_back(data.substr(0,n));
        data.remove_prefix(n);
    }
    require(data.empty(),"trailing module data");
    return result;
}

// Hardware interpolation uses unnormalized coordinates and clamped edges.
// The CPU workers use the same data with explicit trilinear interpolation.
void Renderer::LookupVolume::create(int width,int height,int depth,const void* values,unsigned channels) {
    if (texture) return;
    try {
        CUDA_ARRAY3D_DESCRIPTOR a{};
        a.Width=width; a.Height=height; a.Depth=depth;
        a.Format=CU_AD_FORMAT_FLOAT; a.NumChannels=channels;
        CU(cuArray3DCreate(&array,&a));
        CUDA_MEMCPY3D copy{};
        copy.srcMemoryType=CU_MEMORYTYPE_HOST;
        copy.srcHost=values;
        copy.srcPitch=copy.WidthInBytes=size_t(width)*channels*sizeof(float);
        copy.srcHeight=copy.Height=height;
        copy.Depth=depth;
        copy.dstMemoryType=CU_MEMORYTYPE_ARRAY;
        copy.dstArray=array;
        CU(cuMemcpy3D(&copy));
        CUDA_RESOURCE_DESC r{};
        r.resType=CU_RESOURCE_TYPE_ARRAY; r.res.array.hArray=array;
        CUDA_TEXTURE_DESC t{};
        t.addressMode[0]=t.addressMode[1]=t.addressMode[2]=CU_TR_ADDRESS_MODE_CLAMP;
        t.filterMode=CU_TR_FILTER_MODE_LINEAR;
        CU(cuTexObjectCreate(&texture,&r,&t,nullptr));
    } catch (...) { release(); throw; }
}
void Renderer::LookupVolume::release() noexcept {
    if (texture) cuTexObjectDestroy(texture);
    if (array) cuArrayDestroy(array);
    texture=0; array=nullptr;
}

void Renderer::initialize(std::shared_ptr<const std::string> image, bool offlineOnly) {
    require(image && !image->empty(),"missing live program image");
    liveImage=std::move(image);
    auto parts=unpackPrograms(*liveImage);
    require(parts.size()==1 || parts.size()==2 || (parts.size()>=4 && parts.size()<=7) || parts.size()==9,"unexpected number of live modules");
    liveCode[FixedWalk]=parts[0];
    liveCode[ProgrammableWalk]=parts.size()==1?parts[0]:parts[1];
    if (parts.size()>=5) atmosphereCache.code=parts[4];
    if (parts.size()>=6) liveCode[OfflineTables]=parts[5];
    if (parts.size()>=7) liveCode[SpectralCamera]=parts[6];
    if (parts.size()>=4)
        for (int i=0;i<2;++i) banks[i].familyPtx[LiveSpectrum]=parts[2+i];
    if (parts.size()==9)
        for (int i=0;i<2;++i) banks[i].familyPtx[SingleSpectrum]=parts[7+i];
    acquireOptix();
    holdsOptix=true;
    OptixDeviceContextOptions options{};
    options.logCallbackFunction = optixLog;
    // SPECTRALGI_OPTIX_LOG=4 prints compile statistics (registers, spills, stack) per program.
    { char v[8]{}; options.logCallbackLevel = GetEnvironmentVariableA("SPECTRALGI_OPTIX_LOG",v,sizeof(v))>0 ? unsigned(std::atoi(v)) : 2u; }
    if(GetEnvironmentVariableA("SPECTRALGI_OPTIX_VALIDATE",nullptr,0)>0)
        options.validationMode=OPTIX_DEVICE_CONTEXT_VALIDATION_MODE_ALL;
    OX(optixDeviceContextCreate(gpu.context, &options, &optix));
    // The first live frame knows its transport flags and extension stages.
    // Wait for that choice instead of compiling an unused RGB walk here.
    if (offlineOnly) selectLive(liveCode[OfflineTables].empty()?FixedWalk:OfflineTables);
    boundaryTable.create(boundaryLut::Width,boundaryLut::Height,boundaryLut::Depth,boundaryLut::table().data(),4);
    for (Timer& timer : timers) timer.init();
    env.reserve(gpu, sizeof(F4)*ENV_W*ENV_H);
    envCdf.reserve(gpu, sizeof(float)*ENV_CDF);
    histogram.reserve(gpu, sizeof(unsigned)*EXPOSURE_SLOTS);
    exposureState.reserve(gpu, sizeof(float)*EXPOSURE_STATE_FLOATS);
    lightCells.reserve(gpu, sizeof(LightSlot)*LIGHT_SLOTS*LIGHT_CELLS);
    CU(cuMemsetD8Async(histogram.get(), 0, histogram.size(), gpu.stream));
    CU(cuMemsetD8Async(exposureState.get(), 0, exposureState.size(), gpu.stream));
    for (Readback& slot : exposureSlots) {
        CU(cuMemHostAlloc(reinterpret_cast<void**>(&slot.host), sizeof(float)*4, 0));
        std::memset(slot.host, 0, sizeof(float)*4);
        CU(cuEventCreate(&slot.done, CU_EVENT_DISABLE_TIMING));
    }
    const unsigned char white[]{255,255,255,255};
    setAtlas(1,1,white);
    CU(cuStreamSynchronize(gpu.stream));
    char name[128]{};
    CU(cuDeviceGetName(name, sizeof(name), gpu.id));
    std::fprintf(stderr, "[SpectralGI] OptiX %d, %s, stream-ordered allocations %s\n", OPTIX_VERSION, name, gpu.pooled ? "on" : "off");
}

Renderer::~Renderer() {
    // Async tasks borrow the module image and the OptiX context. Join and
    // release unpublished groups before destroying either owner.
    for(auto& task:pendingLive) task={};
    for(auto& b:banks) {
        b.spectrum={};
        b.transmission={};
    }
    if (gpu.stream) cuStreamSynchronize(gpu.stream);
    if (nrcModule) cuModuleUnload(nrcModule);
    if (postModule) cuModuleUnload(postModule);
    if (atmosphereCache.module) cuModuleUnload(atmosphereCache.module);
    boundaryTable.release();
    brushedTable.release();
    if (cloudTexture) cuTexObjectDestroy(cloudTexture);
    if (cloudArray) cuArrayDestroy(cloudArray);
    if (chartTexture) cuTexObjectDestroy(chartTexture);
    if (chartArray) cuArrayDestroy(chartArray);
    dlss.shutdown();
    if (ngxDone) cuEventDestroy(ngxDone);
    if (ngxInputs) cuEventDestroy(ngxInputs);
    for (Readback& slot : exposureSlots) {
        if (slot.host) cuMemFreeHost(slot.host);
        if (slot.done) cuEventDestroy(slot.done);
    }
    for (auto& pbo : pbos) cuGraphicsUnregisterResource(pbo.second);
    if (denoiser) optixDenoiserDestroy(denoiser);
    if (cinemaDenoiser) optixDenoiserDestroy(cinemaDenoiser);
    if (upDenoiser) optixDenoiserDestroy(upDenoiser);
    for (auto& b : banks) for (auto& module : b.compiled) module.reset();
    for (auto& p : livePipelines) p.reset();
    if (optix) optixDeviceContextDestroy(optix);
    if (holdsOptix) releaseOptix();
}

void Renderer::setAtlas(int w, int h, const unsigned char* pixels) {
    const auto bytes = size_t(w) * h * 4;
    std::vector<unsigned char> replacement(pixels, pixels + bytes);
    upload(atlas, replacement.data(), bytes);
    cpuAtlas.swap(replacement);
    lampPatches.reset(w,h);
    // A live full upload replaces the pack. Offline cinema can patch the albedo of its current snapshot.
    if (!allEmitters || w!=atlasWidth || h!=atlasHeight) pbrWidth=pbrHeight=atlasUvRows=0;
    atlasWidth = w;
    atlasHeight = h;
    lightsDirty = true;
    historyValid = false;
}

// A rectangle of the atlas replaced in place: the next frame of an animated sprite (lava, fire, kelp, sea lanterns),
// uploaded as vanilla uploads it into its own atlas texture. The first animation
// of a restricted lamp needs a whole-face proposal. Normal animation then
// retains light selection and history, evaluating the new radiance per texel.
void Renderer::updateAtlas(int x, int y, int w, int h, const unsigned char* pixels) {
    if (cpuAtlas.empty() || w <= 0 || h <= 0 || x < 0 || y < 0 || x > atlasWidth - w || y > atlasHeight - h) return;
    const size_t row = size_t(w) * 4, bytes = row * size_t(h);
    int first = 0;
    while (first < h && !std::memcmp(cpuAtlas.data() + 4 * (size_t(y + first) * atlasWidth + x), pixels + row * first, row)) ++first;
    if (first == h) return;
    if (lastFlags >= 0 && (lastFlags & live::Reference)) {
        sceneChanged = true;
        if (historyLog::watching(lastFlags))
            std::fprintf(stderr, "[history] %llu atlas (%d,%d) %dx%d first changed row %d\n",
                         static_cast<unsigned long long>(rendered), x, y, w, h, first);
    }
    if (lampPatches.update({x,y,x+w,y+h})) lightsDirty=true;
    for (int r = 0; r < h; ++r) std::memcpy(cpuAtlas.data() + 4 * (size_t(y + r) * atlasWidth + x), pixels + row * r, row);
    auto t = transfer(bytes);
    std::memcpy(t.data(), pixels, bytes);
    CUDA_MEMCPY2D c{};
    c.srcMemoryType = CU_MEMORYTYPE_HOST; c.srcHost = t.data(); c.srcPitch = row;
    c.dstMemoryType = CU_MEMORYTYPE_DEVICE; c.dstDevice = atlas.get(); c.dstPitch = size_t(atlasWidth) * 4;
    c.dstXInBytes = size_t(x) * 4; c.dstY = size_t(y); c.WidthInBytes = row; c.Height = size_t(h);
    CU(cuMemcpy2DAsync(&c, t.slot.stream));
}

void Renderer::setHdri(int w,int h,const float* rgb) {
    const int scale=std::max(1,(w+1023)/1024);
    const int ow=std::max(1,w/scale), oh=std::max(1,h/scale);
    std::vector<F4> image(size_t(ow)*oh);
    for (int y=0;y<oh;++y) for (int x=0;x<ow;++x) {
        double r=0,g=0,b=0;
        for (int j=0;j<scale;++j) for (int i=0;i<scale;++i) {
            const float* p=rgb+3*(size_t(std::min(h-1,y*scale+j))*w+std::min(w-1,x*scale+i));
            r+=p[0]; g+=p[1]; b+=p[2];
        }
        const float k=1.0f/(scale*scale);
        image[size_t(y)*ow+x]={float(r*k),float(g*k),float(b*k),0};
    }
    const auto lum=[](const F4& c) { return .2126f*c.x+.7152f*c.y+.0722f*c.z; };
    std::vector<float> sky;
    for (int y=0;y<oh/2;++y) for (int x=0;x<ow;++x) sky.push_back(lum(image[size_t(y)*ow+x]));
    require(!sky.empty(),"HDRI is too small");
    std::nth_element(sky.begin(),sky.begin()+sky.size()*995/1000,sky.end());
    const float ceiling=std::max(1e-6f,sky[sky.size()*995/1000]);
    double sum=0,weight=0;
    for (int y=0;y<oh/2;++y) {
        const double s=std::sin(3.14159265358979*(y+.5)/oh);
        for (int x=0;x<ow;++x) { sum+=s*std::min(lum(image[size_t(y)*ow+x]),ceiling); weight+=s; }
    }
    const float normalize=float(.60/std::max(1e-9,sum/weight)), limit=7.2f;
    for (auto& c : image) {
        c.x*=normalize; c.y*=normalize; c.z*=normalize;
        const float l=lum(c);
        if (l>limit) { const float k=limit/l; c.x*=k; c.y*=k; c.z*=k; }
    }
    setHdriNormalized(ow,oh,image.data());
}
void Renderer::setHdriNormalized(int w,int h,const F4* image) {
    if (w<=0 || h<=0 || !image) { hdriHost.clear(); hdriWidth=hdriHeight=0; hdri.clear(); envBaked=false; historyValid=false; return; }
    hdriHost.assign(image,image+size_t(w)*h);
    upload(hdri,hdriHost.data(),hdriHost.size()*sizeof(F4));
    hdriWidth=w; hdriHeight=h;
    envBaked=false;
    historyValid=false;
}
void Renderer::setPbr(int w,int h,const unsigned char* spec,const unsigned char* normal) {
    const size_t bytes=size_t(w)*h*4;
    upload(specAtlas,spec,bytes);
    upload(normalAtlas,normal,bytes);
    // This channel is needed on the host only to guide light selection. Most packs never use it.
    emissionAlpha.clear();
    for (size_t i=0; i<bytes; i+=4) {
        const unsigned char a=spec[i+3];
        if (a==0 || a==255) continue;
        if (emissionAlpha.empty()) emissionAlpha.resize(bytes/4);
        emissionAlpha[i/4]=a;
    }
    pbrWidth=w; pbrHeight=h;
    historyValid=false;
    lightsDirty=true;
}

// Reconstruct before building the IAS on either renderer. The camera
// record carries the event so snapshots do not duplicate transient quads.
void Renderer::prepareStrike(const CameraBlock& c) {
    const double x=originX+c[C_STRIKE], z=originZ+c[C_STRIKE+2];
    const float y=c[C_STRIKE+1], top=c[C_STRIKE_TOP], power=c[C_STRIKE_POWER];
    const bool visible=power>0.f && top>=y+2.f;
    const Key key=visible?Key{int(std::floor(x/16)),STRIKE_KEY_Y,int(std::floor(z/16))}:Key{};
    if (strikeKey[1]==STRIKE_KEY_Y && strikeKey!=key) remove(strikeKey);
    strikeKey=key;
    if (!visible) return;
    weather::storm::Stroke bolt{unsigned(c[C_STRIKE_SEED]),{}};
    bolt.generate({float(x-key[0]*16.),y,float(z-key[2]*16.)},top,power);
    strikeLight=bolt.light;
    setSection(key,bolt.faces.data(),unsigned(bolt.faces.size()));
}

// Cache the geometry response separately from wetness. We can enter
// rain after a clear frame with the very same water and shelter map.
void Renderer::prepareRunoff(SurfaceGrid& grid) {
    using namespace weather::runoff;
    if(!runoffValid) {
        const auto& cells=surfaceAtlas.data;
        int side=surfaceAtlas.side;
        if(atmosphereCache.code.empty()) {
            std::vector<unsigned char> values;
            settle(cells,side,values);
            upload(retainedRain,values.data(),values.size());
        } else {
            initEnvironmentKernels();
            if(!rainStorageKernel)
                CU(cuModuleGetFunction(&rainStorageKernel,atmosphereCache.module,"rainStorage"));
            retainedRain.reserve(gpu,cells.size());
            auto input=surfaceColumns.get(),output=retainedRain.get();
            void* args[]={&input,&side,&output};
            const unsigned n=(side+tile-1)/tile;
            CU(cuLaunchKernel(rainStorageKernel,n,n,1,pitch,pitch,1,0,gpu.stream,args,nullptr));
        }
        runoffValid=true;
    }
    grid.retained=retainedRain.as<unsigned char>();
}

void Renderer::prepareSurface(const CameraBlock& camera) {
    SurfaceGrid grid{};
    // Older captures have their own wave model and no weather flags. A
    // solar proposal still needs the height of the captured water layer.
    const bool guide=(allEmitters || spectralActive) && offline.waterGuide>=2;
    const int weatherFlags=int(camera[C_FEATURES]);
    const bool shower=(weatherFlags&RAIN_BOWS) && camera[C_PRECIP]>0 && camera[C_RAIN_SCALE]>0;
    const bool needsWeatherMap=shower || camera[C_SNOW]>0.f ||
            (weatherFlags&(WATER_WAVES|WET_SURFACES|PRECIPITATION|AERIAL_PERSPECTIVE));
    // Legacy stills use a negative clock to request *flat* water. Only
    // skip the height map if the scene really contains no water faces.
    if (needsWeatherMap || (guide && (!surfaceDirty || std::any_of(sections.begin(),sections.end(),
            [](const auto& entry){ return entry.second.surface.hasWater; })))) {
        // Keep the map still in world space until crossing the next 32-block boundary.
        const int radius=std::clamp(int(std::ceil(camera[C_RADIUS]/32.f))*32+32,96,512);
        const int x=int(std::floor((originX+camera[0])/32.0))*32-radius+16;
        const int z=int(std::floor((originZ+camera[2])/32.0))*32-radius+16;
        if (surfaceDirty || x!=surfaceAtlas.x || z!=surfaceAtlas.z || surfaceAtlas.side!=2*radius) {
            surfaceAtlas.begin(x,z,2*radius);
            for (const auto& [key,section]:sections)
                if (keyY(key)==key[1]) surfaceAtlas.merge(key[0],key[1],key[2],section.surface);
            surfaceAtlas.finish();
            runoffValid=false;
            spray.dirty=true;
            upload(surfaceColumns,surfaceAtlas.data.data(),surfaceAtlas.data.size()*sizeof(SurfaceColumn));
            const auto& falls=surfaceAtlas.falls;
            if(!falls.bins.empty()) {
                upload(cascadeOffset,falls.offset.data(),falls.offset.size()*sizeof(unsigned));
                upload(cascadeSheets,falls.bins.data(),falls.bins.size()*sizeof(Cascade));
            }
            surfaceDirty=false;
        }
        grid=surfaceAtlas.view(originX,originZ,surfaceColumns.as<SurfaceColumn>());
    }
    const bool regional=climateMap.invSpacing>0.f;
    if(grid.columns && (weatherFlags&WET_SURFACES) && camera[C_WET]>.0001f &&
       (!regional || (climateMap.phases&climate::Rain))) prepareRunoff(grid);
    waves=waterField(originX,originZ,camera.data(),grid,particleTime.residual,regional);
    if(regional) {
        waves.climate=climateData.as<climate::Field>();
        if(!(climateMap.phases&climate::Rain)) waves.rain=0.f;
    }
    prepareSea(camera);
    if(waves.count && (int(camera[C_FEATURES])&WATER_CASCADES) && grid.columns && !surfaceAtlas.falls.bins.empty())
        waves.falls={cascadeOffset.as<unsigned>(),cascadeSheets.as<Cascade>(),surfaceAtlas.falls.tiles};
    const bool pool=waves.falls.offset && (weatherFlags&WATER_MIST);
    if(pool || !localFog.empty()) {
        const float speed=.068f*std::clamp(camera[C_SPEED],0.f,28.f);
        const V wind=vec(speed*std::cos(camera[C_WIND]),0.f,speed*std::sin(camera[C_WIND]));
        weather::plume::build(mistNodes,surfaceAtlas,grid,waves.clock,wind,pool,localFog);
        if(!mistNodes.empty()) {
            upload(mistBuffer,mistNodes.data(),mistNodes.size()*sizeof(MistNode));
            waves.mist={mistBuffer.as<MistNode>(),unsigned(mistNodes.size())};
        }
    }
    if (waves.count && grid.columns && (weatherFlags&WATER_IMPULSES) &&
            (waves.wakes || camera[C_HULL]>0.f)) {
        waves.hullStamp=rippleField.reconstruct(surfaceAtlas,waves,camera.data());
        const auto& tiles=rippleField.tiles;
        if(!tiles.empty()) {
            upload(impulses,tiles.data(),tiles.size()*sizeof(ImpulseTile));
            waves.impulses=impulses.as<ImpulseTile>();
        }
        if(waves.hullStamp && rippleField.hull->air.active) {
            const auto& surface=rippleField.hull->air.moments;
            upload(hullAir,surface.data(),surface.size()*sizeof(F4));
            waves.aeration=hullAir.as<F4>();
        }
    }
    if(!airSources.volumes.empty() || (airSources.falls>0.f && waves.falls.offset) ||
       (airSources.wake>0.f && waves.hullStamp)) {
        weather::entrainment::build(bubbleNodes,airSources,waves,surfaceAtlas,
                waves.hullStamp?&rippleField.hull->path:nullptr,
                waves.hullStamp?&rippleField.tiles.back():nullptr);
        if(!bubbleNodes.empty()) {
            upload(bubbleBuffer,bubbleNodes.data(),bubbleNodes.size()*sizeof(MistNode));
            waves.bubbles={bubbleBuffer.as<MistNode>(),unsigned(bubbleNodes.size())};
        }
    }
}

// The program and device allocation belong to this renderer. A frozen offline frame is
// independent of any hot-reload on the live thread. Bind time and origin even when code is unchanged.
bool Renderer::install(graphics::Archive next,const CameraBlock& camera,const weather::Record& record) {
    const auto& field=record.precipitation;
    graphics::fold::frame(next,camera.data());
    const bool changed=!program.same(next);
    if (changed) {
        if ((next.view.mask&(1u<<graphics::Anisotropy)) && !brushedTable.texture)
            brushedTable.create(brushedLut::Width,brushedLut::Height,brushedLut::Depth,brushedLut::table().data());
        const bool custom=(next.view.mask&graphics::TransportStages)!=0;
        bank=&banks[custom];
    }
    // Build an optional wavelength proposal from the trusted host copy.
    // All devices use a single exact table. Ordinary packs keep the
    // original allocation and do no per-frame interpreter work here.
    if(changed || dynamicProposal) {
        const auto view=next.bind(next.words.data(),camera.data(),originX,originZ);
        const bool custom=(view.mask&(1u<<graphics::Wavelength))!=0;
        const bool animate=custom && next.environmentInputs(graphics::Wavelength)!=0;
        auto table=custom?graphics::weightedProgram(view,next.words):std::vector<F4>{};
        const bool rebind=changed || table.size()!=weightedProgram.size() ||
            (!table.empty() && std::memcmp(table.data(),weightedProgram.data(),table.size()*sizeof(F4)));
        if(rebind) {
            std::vector<F4> live;
            const auto variants=graphics::fold::livePost(next,table,live);
            const auto& data=live.empty()?(table.empty()?next.words:table):live;
            if(!data.empty()) upload(programWords,data.data(),data.size()*sizeof(F4));
            postVariants=variants;
            weightedProgram=std::move(table);
        }
        dynamicProposal=animate;
    }
    if(changed) {
        program=std::move(next);
        historyValid=skyValid=envBaked=glowResident=false;
        dlss.reset=true;
    }
    shaders=program.bind(programWords.as<F4>(),camera.data(),originX,originZ);
    // Only this stage is compiled to data. Zero selects the default
    // proposal, including a constant or all-zero user expression.
    shaders.offset[graphics::Wavelength]=weightedProgram.empty()?0:static_cast<unsigned short>(program.words.size());
    // A moved window changes a frozen reference but should not reset
    // ray reconstruction or invalidate the sky and shader caches.
    const bool regionChanged=field.invSpacing!=climateMap.invSpacing ||
            (field.invSpacing>0 && std::memcmp(&field,&climateMap,sizeof(field))!=0);
    if(regionChanged) {
        if(field.invSpacing>0) upload(climateData,&field,sizeof(field));
        climateMap=field;
        sceneChanged=true;
    }
    const bool fogChanged=localFog!=record.volumes;
    if(fogChanged) {
        localFog=record.volumes;
        sceneChanged=true;
    }
    const bool bubblesChanged=!airSources.same(record.bubbles);
    if(bubblesChanged) {
        airSources=record.bubbles;
        sceneChanged=true;
    }
    if((changed || regionChanged || fogChanged || bubblesChanged) && !allEmitters && historyLog::watching(lastFlags))
        historyLog::environment(rendered,changed,regionChanged,fogChanged,bubblesChanged);
    return changed || regionChanged || fogChanged || bubblesChanged;
}

// A read-only copy for Java wavelength sampling. The procedure that
// builds the exact ticket probabilities is shared with the GPU. There
// are 512 alias slots but only 470 actual four-lane rules.
std::vector<float> Renderer::wavelengthRules() const {
    constexpr int count=graphics::sampling::count;
    constexpr size_t rules=sizeof(packetRules)/sizeof(packetRules[0]);
    static_assert(count==512 && rules<=count);
    std::array<F4,2*count> table;
    if(weightedProgram.empty()) {
        const auto base=graphics::sampling::reference();
        graphics::sampling::build(base,base,table.data());
    } else {
        require(weightedProgram.size()==program.words.size()+2*count,"invalid wavelength table");
        std::copy_n(weightedProgram.data()+program.words.size(),table.size(),table.data());
    }
    std::vector<float> values(count*16,0.f);
    for(int i=0;i<count;++i) {
        float* dst=values.data()+16*i;
        const auto& a=table[i];
        dst[0]=a.x; dst[1]=a.y; dst[2]=a.z; dst[3]=a.w;
        if(size_t(i)>=rules) continue;
        dst[4]=table[i+count].x;
        require(table[i+count].y>0.f,"missing wavelength rule");
        for(int k=0;k<4;++k) {
            dst[8+k]=packetRules[i].interval[k];
            dst[12+k]=.25f/(packetRules[i].density[k]*table[i+count].y);
        }
    }
    return values;
}

// Scene, atlases, lights, sky, wave phases: what every launch on this instance shares.
void Renderer::fillShared(Params& p) const {
    p.boundaryTable=boundaryTable.texture;
    p.brushedTable=brushedTable.texture;
    p.waves=waves;
    p.waterMesh.instance=water.count?unsigned(sections.size())+1u:0u;
    p.sprayInstance=spray.handle?unsigned(sections.size())+(water.count?2u:1u):0u;
    if (water.count && !water.lookup.empty() && (allEmitters || spectralActive)) {
        p.waterMesh.faces=water.faces.as<Quad>();
        p.waterMesh.top=water.columns.as<WaterTop>();
        p.waterMesh.rate=water.window.rate();
        p.waterMesh.fine=water.fine;
        p.waterMesh.offsetX=float(water.window.x-originX);
        p.waterMesh.offsetZ=float(water.window.z-originZ);
    }
    if (water.moving) {
        p.waterMesh.heights=water.history.as<float>();
        p.waterMesh.rate=water.window.rate();
        p.waterMesh.fine=water.fine;
    }
    p.sky=sky;
    p.shaders=shaders;
    p.foliageOff=foliageOff(); p.leafOff=leafOff(); p.serOff=serOff();
    p.scene=scene; p.sections=sectionTable.as<const Quad* const>();
    p.dryVolumes={dryTable.as<waterMask::Volume>(),unsigned(dryVolumes.size())};
    if (!diffusionGraph.faces.empty())
        p.diffusion={diffusionFaces.as<diffusion::Face>(),diffusionSlots.as<unsigned>(),unsigned(diffusionGraph.slots.size()-1)};
    p.atlas=atlas.as<unsigned char>(); p.atlasWidth=atlasWidth; p.atlasHeight=atlasHeight; p.atlasUvHeight=atlasUvRows;
    p.emitters=emitterTable.as<Emitter>(); p.emitterCount=emitterCount;
    p.lightCells=lightCells.as<LightSlot>();
    p.groupedLights=groupedLights && emitterCount>0;
    p.lightNodes=p.groupedLights?lightNodes.as<LightNode>():nullptr;
    if (emitterCount && (groupedLights || allEmitters || spectralActive)) {
        p.emitterCdf=emitterCdf.as<unsigned>();
    }
    if (emitterCount) {
        p.emitterHash=emitterHash.as<unsigned>();
        p.hashMask=emitterMask;
    }
    std::copy(lightOrigin,lightOrigin+3,p.lightOrigin);
    if (pbrWidth==atlasWidth && pbrHeight==atlasHeight && pbrWidth>0) { p.specAtlas=specAtlas.as<unsigned>(); p.normalAtlas=normalAtlas.as<unsigned>(); }
    p.env=env.as<F4>(); p.envCdf=envCdf.as<float>();
    if (hdriWidth>0) { p.hdri=hdri.as<F4>(); p.hdriWidth=hdriWidth; p.hdriHeight=hdriHeight; }
}

// A headless live replay can use the cinema point probe on the current
// acceleration structure. Bind the module views without changing live
// light selection, memory ownership or the interactive program bank.
void Renderer::attachOfflinePrograms(std::shared_ptr<const std::string> programs) {
    if(offlineImage) return;
    require(programs && !programs->empty(),"missing offline program image");
    auto parts=unpackPrograms(*programs);
    const bool mono=parts.size()<=2;
    const size_t width=mono?1:size_t(LiveSpectrum); // the interactive PTX is in the live archive
    require(parts.size()==width || parts.size()==width*2,"offline module count mismatch");
    for (int variant=0;variant<2;++variant) {
        const size_t base=variant && parts.size()>width?width:0;
        for (size_t i=0;i<width;++i) banks[variant].familyPtx[i]=parts[base+i];
    }
    offlineImage=std::move(programs);
}

void Renderer::initializeOffline(std::shared_ptr<const std::string> programs) {
    attachOfflinePrograms(std::move(programs));
    const auto& table=offline::rgbCoefficients();
    upload(rgbTable,table.data(),table.size()*sizeof(float));
    allEmitters=true;
}

} // namespace sgi
