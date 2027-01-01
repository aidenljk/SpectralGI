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
// come from a read-only mapping or a shared, immutable private copy.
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

void Renderer::initialize(ProgramImage image, bool offlineOnly) {
    require(image && !image->bytes.empty(),"missing live program image");
    liveImage=std::move(image);
    auto parts=unpackPrograms(liveImage->bytes);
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
    // Ada and later have hardware support for opacity micromaps. Keep the
    // ordinary any-hit pipeline on older parts and when explicitly disabled.
    int major=0,minor=0;
    CU(cuDeviceGetAttribute(&major,CU_DEVICE_ATTRIBUTE_COMPUTE_CAPABILITY_MAJOR,gpu.id));
    CU(cuDeviceGetAttribute(&minor,CU_DEVICE_ATTRIBUTE_COMPUTE_CAPABILITY_MINOR,gpu.id));
    if (major*10+minor>=89) {
        const int level=hostOption::integer("SPECTRALGI_PANEL_OMM",5);
        if (level>0) panelSubdivision=std::clamp(level,3,6);
    }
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

// Texture uploads are infrequent and can be hundreds of MiB. Keep them out of the permanent
// frame staging ring. The two fences protect reuse and keep a maximum of 8 MiB pinned here.
void Renderer::uploadTexture(Buffer& buffer,const void* src,size_t bytes) {
    constexpr size_t chunk=4u<<20;
    if (buffer.size()>std::max(2*bytes,chunk)) buffer.clear();
    if (bytes<=chunk) { upload(buffer,src,bytes); return; }
    buffer.scratch(gpu,bytes);
    Staging pair[2];
    for (size_t offset=0; offset<bytes; offset+=chunk) {
        const size_t size=std::min(chunk,bytes-offset);
        Staging& slot=pair[(offset/chunk)%2];
        slot.prepare(gpu.stream,size);
        Transfer t(slot);
        std::memcpy(t.data(),static_cast<const unsigned char*>(src)+offset,size);
        t.to(buffer.get()+offset,0,size);
    }
}

void Renderer::setAtlas(int w, int h, const unsigned char* pixels, int extra) {
    detailMaps=false;
    invalidateOpacity(0,0,atlasWidth,atlasHeight);
    const size_t bytes=size_t(w)*(h+extra)*4, supplied=size_t(w)*h*4;
    // Repeated shots usually share the layout. Reuse its storage, and
    // zero just the appended entity rows. Release an oversized predecessor
    // before any staging or device upload for a much smaller pack.
    if (cpuAtlas.capacity()<bytes || cpuAtlas.capacity()>std::max<size_t>(2*bytes,4u<<20)) {
        std::vector<unsigned char> next;
        next.reserve(bytes);
        cpuAtlas.swap(next);
    }
    cpuAtlas.assign(pixels,pixels+supplied);
    cpuAtlas.resize(bytes);
    h+=extra;
    lampPatches.reset(w,h);
    // A live full upload replaces the pack. Offline cinema can patch the albedo of its current snapshot.
    if (!allEmitters || w!=atlasWidth || h!=atlasHeight) {
        pbrWidth=pbrHeight=atlasUvRows=0;
        materials.reset();
        specAtlas.clear(); normalAtlas.clear();
    }
    if (extra) atlasUvRows=h-extra;
    atlasWidth = w;
    atlasHeight = h;
    static const int mode=hostOption::integer("SPECTRALGI_TEXTURE_STREAM",1);
    const unsigned uv=atlasUvRows?atlasUvRows:h;
    // An existing live mesh does not retain a CPU vertex copy. A late
    // dimension change therefore uses all texels until the next pack load.
    const bool compatible=textures.matches(w,h,uv);
    const bool stream=(mode>1 || (mode==1 && (bytes>=128u*1024*1024 || extra>512))) &&
                       residency::supported(w,h) && uv<=unsigned(h) && (sections.empty() || compatible);
    if (stream) {
        if (!compatible) {
            textures.start(w,h,uv);
            atlas.clear();
        } else textures.refresh();
        residentMaps=0;
    } else directTextures();
    lightsDirty = true;
    historyValid = false;
}

void Renderer::directTextures() {
    const bool previous=textures.active();
    textures=residency::Cache{};
    uploadTexture(atlas,cpuAtlas.data(),cpuAtlas.size());
    if (previous && materials && pbrWidth==atlasWidth && pbrHeight==atlasHeight) {
        uploadTexture(specAtlas,materials->spec.words.data(),materials->spec.bytes());
        uploadTexture(normalAtlas,materials->normal.words.data(),materials->normal.bytes());
    }
    residentMaps=0;
}

void Renderer::publishTextures() {
    const unsigned first=textures.resolve();
    const unsigned count=unsigned(textures.slots.size());
    const size_t table=textures.header(), working=textures.size();
    const bool maps=materials && pbrWidth==atlasWidth && pbrHeight==atlasHeight;
    const bool log=std::getenv("SPECTRALGI_MATERIAL_LOG")!=nullptr;
    if (!detailMaps && working*8 >= cpuAtlas.size()*7) {
        // A nearly full atlas is cheaper to access in the original layout.
        if (log) std::fprintf(stderr,"[SpectralGI] Material residency full, using complete atlas\n");
        directTextures();
        return;
    }
    if (first==count && textures.patches.empty()) return;

    // Page slots are stable between compactions. Grow in bounded steps,
    // retaining earlier pages on the device when their indices are unchanged.
    auto submit=[&](Buffer& target,const materialPage::Plane* src,unsigned begin) {
        constexpr size_t group=residency::bytes;
        if (target.size()>working*2 && target.size()>16u*1024*1024 && !begin) target.clear();
        if (target.size()<working) {
            const size_t padding=std::max<size_t>(128,count/6);
            const size_t maxSize=detailMaps?cpuAtlas.size()+table:src?src->bytes():cpuAtlas.size();
            const size_t capacity=std::min(maxSize,working+padding*group);
            Buffer grown;
            if (begin && grown.reserve(gpu,capacity,true)) {
                CU(cuMemcpyDtoDAsync(grown.get()+table,target.get()+table,begin*group,gpu.stream));
                target=std::move(grown);
            } else {
                begin=0;
                target.scratch(gpu,capacity);
            }
        }
        if (begin<count) {
            auto t=transfer(table);
            std::memcpy(t.data(),textures.table.data(),table);
            t.to(target.get(),0,table);
        }
        auto send=[&](unsigned at,unsigned end) {
            // At most 512 KiB per ordinary frame staging slot.
            while (at<end) {
                unsigned n=std::min(32u,end-at);
                auto t=transfer(n*group);
                textures.pack(at,n,t.data(),cpuAtlas.data(),src);
                t.to(target.get()+table+at*group,0,n*group);
                at+=n;
            }
        };
        send(begin,count);
        const auto& changes=src?textures.materialPatches:textures.patches;
        if (begin && !changes.empty()) {
            for (size_t i=0;i<changes.size();) {
                const unsigned start=changes[i++];
                unsigned end=start+1;
                while (i<changes.size() && changes[i]==end) { ++end; ++i; }
                send(start,end);
            }
        }
    };
    auto publish=[&](unsigned flag,Buffer& b,const materialPage::Plane& src) {
        // A tiny, fully interned specular plane can be smaller than the
        // subregion touched by geometry. Choose independently per channel.
        if (first && !(residentMaps&flag)) return;
        if (!detailMaps && (src.bytes()<=working+working/8 || src.bytes()<=4u*1024*1024)) {
            uploadTexture(b,src.words.data(),src.bytes());
            residentMaps&=~flag;
        } else {
            submit(b,&src,first);
            residentMaps|=flag;
        }
    };
    try {
        submit(atlas,nullptr,first);
        if (maps && (first<count || !textures.materialPatches.empty())) {
            publish(1u,specAtlas,materials->spec);
            publish(2u,normalAtlas,materials->normal);
        }
    } catch (...) {
        textures.refresh();
        throw;
    }
    if (log && first<count)
        std::fprintf(stderr,"[SpectralGI] Material residency %dx%d groups=%u live=%u mask=%u allocation=%zu source=%zu bytes\n",
                     atlasWidth,atlasHeight,count,textures.visible(),residentMaps,
                     atlas.size()+(maps?specAtlas.size()+normalAtlas.size():0),
                     cpuAtlas.size()+(maps?materials->spec.bytes()+materials->normal.bytes():0));
}

void Renderer::setAtlasRows(int rows) {
    rows=std::max(0,rows);
    require(rows<=atlasHeight,"invalid block atlas rows");
    if (rows!=atlasUvRows) invalidateOpacity(0,0,atlasWidth,atlasHeight);
    atlasUvRows=rows;
    lightsDirty=true;
    const auto uv=rows?rows:atlasHeight;
    if (textures.active() && !textures.matches(atlasWidth,atlasHeight,uv)) {
        if (sections.empty()) textures.start(atlasWidth,atlasHeight,uv);
        else directTextures();
    }
}

void Renderer::uploadDetail(int x,int y,int side,const unsigned char* pixels,int first,int rows) {
    require(!allEmitters && atlasUvRows>0 && materials && materials.use_count()==1 &&
            pbrWidth==atlasWidth && pbrHeight==atlasHeight && (side==256 || side==512 || side==1024) &&
            x>=0 && y>=atlasUvRows+512 && x<=atlasWidth-side && y<=atlasHeight-side &&
            first>=0 && rows>0 && rows<=side && first<=side-rows &&
            !((x|y|side|first|rows)&63),"detail tile outside live texture pool");
    const size_t bytes=size_t(side)*side*4;
    // A staged slot has no users until the final row is submitted. Touch
    // private PBR pages in small strips. Make only one change to the live
    // albedo, GPU residency, light lists and reference history at the end.
    const size_t offset=size_t(first)*side*4;
    for(auto* p:{&materials->spec,&materials->normal})
        p->ownRows(atlasWidth,atlasHeight,x,y+first,side,rows);
    materials->spec.writeRows(atlasWidth,x,y+first,side,rows,pixels+bytes+offset);
    materials->normal.writeRows(atlasWidth,x,y+first,side,rows,pixels+2*bytes+offset);
    if(first+rows!=side) return;
    updateAtlas(x,y,side,side,pixels);
    if(textures.active()) {
        if(!detailMaps) { textures.refresh(); residentMaps=0; }
        textures.edit(x,y,side,side,true); // PBR may change even with identical albedo
    } else {
        uploadTexture(specAtlas,materials->spec.words.data(),materials->spec.bytes());
        uploadTexture(normalAtlas,materials->normal.words.data(),materials->normal.bytes());
    }
    detailMaps=true;
    lightsDirty=true;
    historyValid=false;
}

// The live renderer already needs these exact bytes to update textured lamps,
// opacity and animation. Read snapshots and distant colour samples from that
// same host copy. No device synchronisation, borrowed pointers or entity rows.
void Renderer::copyAlbedo(int width,int height,int x,int y,int w,int h,int step,unsigned char* dst) const {
    require(width==atlasWidth && height==(atlasUvRows ? atlasUvRows : atlasHeight) &&
            size_t(width)*height*4<=cpuAtlas.size(),"the block atlas has changed");
    require(w>0 && h>0 && x>=0 && y>=0 && x<=width-w && y<=height-h && step>0 && step<=32768,
            "invalid albedo sample region");
    const auto* src=cpuAtlas.data()+4*(size_t(y)*width+x);
    if (step==1 && w==width) {
        std::memcpy(dst,src,4*size_t(w)*h);
        return;
    }
    for (int v=0;v<h;v+=step) {
        const auto* row=src+4*size_t(v)*width;
        if (step==1) {
            std::memcpy(dst,row,4*size_t(w));
            dst+=4*w;
        } else for (int u=0;u<w;u+=step) {
            std::memcpy(dst,row+4*u,4);
            dst+=4;
        }
    }
}

// A rectangle of the atlas replaced in place: the next frame of an animated sprite (lava, fire, kelp, sea lanterns),
// uploaded as vanilla uploads it into its own atlas texture. The first animation
// of a restricted lamp needs a whole-face proposal. Normal animation then
// retains light selection and history, evaluating the new radiance per texel.
void Renderer::updateAtlas(int x, int y, int w, int h, const unsigned char* pixels, size_t pitch) {
    if (cpuAtlas.empty() || w <= 0 || h <= 0 || x < 0 || y < 0 || x > atlasWidth - w || y > atlasHeight - h) return;
    const size_t row=size_t(w)*4, destPitch=size_t(atlasWidth)*4;
    if (!pitch) pitch=row;
    auto* dst=cpuAtlas.data()+y*destPitch+4*x;
    auto same=[&](int r) { return !std::memcmp(dst+r*destPitch, pixels+r*pitch, row); };
    int first=0;
    while (first<h && same(first)) ++first;
    if (first==h) return;
    int end=h;
    while (end>first+1 && same(end-1)) --end;
    if (lastFlags >= 0 && (lastFlags & live::Reference)) {
        sceneChanged = true;
        if (historyLog::watching(lastFlags))
            std::fprintf(stderr, "[history] %llu atlas (%d,%d) %dx%d first changed row %d\n",
                         static_cast<unsigned long long>(rendered), x, y, w, h, first);
    }
    if (lampPatches.update({x,y,x+w,y+h})) lightsDirty=true;
    invalidateOpacity(x,y+first,w,end-first);
    if (textures.active()) {
        for (int r=first;r<end;++r) std::memcpy(dst+r*destPitch,pixels+r*pitch,row);
        textures.edit(x,y+first,w,end-first);
        return;
    }

    // The caller may release the image immediately on return. Limit each
    // fenced staging request to 1 MiB, even for the largest frame.
    constexpr size_t slab=1u<<20;
    const int rows=int(slab/row);
    for (int start=first;start<end;start+=rows) {
        const int n=std::min(rows,end-start);
        auto t=transfer(n*row);
        if (pitch==row) {
            for (int i=0;i<n;++i) std::memcpy(dst+(start+i)*destPitch,pixels+(start+i)*row,row);
            std::memcpy(t.data(),pixels+start*row,n*row);
        } else {
            for (int i=0;i<n;++i) {
                const auto* src=pixels+(start+i)*pitch;
                std::memcpy(dst+(start+i)*destPitch,src,row);
                std::memcpy(t.data()+i*row,src,row);
            }
        }
        CUDA_MEMCPY2D c{};
        c.srcMemoryType=CU_MEMORYTYPE_HOST; c.srcHost=t.data(); c.srcPitch=row;
        c.dstMemoryType=CU_MEMORYTYPE_DEVICE; c.dstDevice=atlas.get(); c.dstPitch=destPitch;
        c.dstXInBytes=size_t(x)*4; c.dstY=size_t(y+start); c.WidthInBytes=row; c.Height=size_t(n);
        CU(cuMemcpy2DAsync(&c,t.slot.stream));
    }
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
static bool allowPages(int w,int h) {
    static const int mode=hostOption::integer("SPECTRALGI_MATERIAL_PAGES",1);
    return mode>1 || (mode==1 && size_t(w)*h>=2048*1024);
}
void Renderer::setPbr(int w,int h,const unsigned char* spec,const unsigned char* normal) {
    const int extra=w==atlasWidth && h==atlasUvRows && h<atlasHeight ? atlasHeight-h : 0;
    const bool allow=allowPages(w,h);
    auto next=std::make_shared<materialPage::Images>();
    next->spec=materialPage::Plane::build(spec,w,h,extra,0x00000a28u,allow);
    next->normal=materialPage::Plane::build(normal,w,h,extra,0xffff8080u,allow);
    publishPbr(w,h,extra,std::move(next));
}
void Renderer::setPbr(int w,int h,const materialPage::Slabs& spec,const materialPage::Slabs& normal) {
    const int extra=w==atlasWidth && h==atlasUvRows && h<atlasHeight ? atlasHeight-h : 0;
    const bool allow=allowPages(w,h);
    auto next=std::make_shared<materialPage::Images>();
    next->spec=materialPage::Plane::assemble(spec,w,h,extra,0x00000a28u,allow);
    next->normal=materialPage::Plane::assemble(normal,w,h,extra,0xffff8080u,allow);
    publishPbr(w,h,extra,std::move(next));
}
void Renderer::publishPbr(int w,int h,int extra,std::shared_ptr<materialPage::Images> next) {
    detailMaps=false;
    pbrWidth=pbrHeight=0;
    if (textures.active() && w==atlasWidth && h+extra==atlasHeight) {
        textures.refresh();
        residentMaps=0;
    } else {
        uploadTexture(specAtlas,next->spec.words.data(),next->spec.bytes());
        uploadTexture(normalAtlas,next->normal.words.data(),next->normal.bytes());
    }
    materials=std::move(next);
    pbrWidth=w; pbrHeight=h+extra;
    if (std::getenv("SPECTRALGI_MATERIAL_LOG"))
        std::fprintf(stderr,"[SpectralGI] Materials %dx%d +%d rows, spec %zu normal %zu dense %zu bytes, layout %u\n",
                     w,h,extra,materials->spec.bytes(),materials->normal.bytes(),size_t(w)*(h+extra)*8,materials->layout());
    historyValid=false;
    lightsDirty=true;
}

void Renderer::copyPbr(int w,int h,unsigned char* spec,unsigned char* normal) const {
    require(materials && pbrWidth==w && pbrHeight>=h && (h==pbrHeight || h==atlasUvRows),
            "PBR snapshot does not match the active atlas");
    materials->spec.copy(spec,w,h);
    materials->normal.copy(normal,w,h);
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
    p.panels=panelCount?panelTable.as<PanelPlacement>():nullptr;
    p.panelBase=panelBase;
    p.dryVolumes={dryTable.as<waterMask::Volume>(),unsigned(dryVolumes.size())};
    if (!diffusionGraph.faces.empty())
        p.diffusion={diffusionFaces.as<diffusion::Face>(),diffusionSlots.as<unsigned>(),unsigned(diffusionGraph.slots.size()-1)};
    p.atlas=atlas.as<unsigned char>(); p.atlasWidth=atlasWidth; p.atlasHeight=atlasHeight; p.atlasUvHeight=atlasUvRows;
    p.emitters=emitterTable.as<Emitter>(); p.emitterCount=emitterCount;
    p.lightCells=lightCells.as<LightSlot>();
    p.groupedLights=groupedLights && emitterCount>0?(emitterCount>=LIGHT_INDEX_MIN?LIGHT_INDEXED:1):0;
    p.lightNodes=p.groupedLights?lightNodes.as<LightNode>():nullptr;
    if (emitterCount && (groupedLights || allEmitters || spectralActive)) {
        p.emitterCdf=emitterCdf.as<unsigned>();
    }
    if (emitterCount) {
        p.emitterHash=emitterHash.as<unsigned>();
        p.hashMask=emitterMask;
    }
    std::copy(lightOrigin,lightOrigin+3,p.lightOrigin);
    if (pbrWidth==atlasWidth && pbrHeight==atlasHeight && materials) {
        p.specAtlas=specAtlas.as<unsigned>(); p.normalAtlas=normalAtlas.as<unsigned>();
        p.materialLayout=materials->layout();
    }
    if (textures.active()) p.materialLayout|=(textures.shift<<2)|materialPage::Albedo|residentMaps;
    p.env=env.as<F4>(); p.envCdf=envCdf.as<float>();
    if (hdriWidth>0) { p.hdri=hdri.as<F4>(); p.hdriWidth=hdriWidth; p.hdriHeight=hdriHeight; }
}

// A headless live replay can use the cinema point probe on the current
// acceleration structure. Bind the module views without changing live
// light selection, memory ownership or the interactive program bank.
void Renderer::attachOfflinePrograms(ProgramImage programs) {
    if(offlineImage) return;
    require(programs && !programs->bytes.empty(),"missing offline program image");
    auto parts=unpackPrograms(programs->bytes);
    const bool mono=parts.size()<=2;
    // Older split archives omit either or both optional programs.
    // Each archive contains one fixed bank and optionally a custom one.
    size_t width=mono?1:size_t(LiveSpectrum);
    for(size_t end:{size_t(CameraTiles),size_t(CameraReconnect)})
        if(parts.size()==end || parts.size()==2*end) width=end;
    require(parts.size()==width || parts.size()==width*2,"offline module count mismatch");
    for (int variant=0;variant<2;++variant) {
        const size_t base=variant && parts.size()>width?width:0;
        for (size_t i=0;i<width;++i) banks[variant].familyPtx[i]=parts[base+i];
    }
    offlineImage=std::move(programs);
}

void Renderer::initializeOffline(ProgramImage programs) {
    attachOfflinePrograms(std::move(programs));
    const auto& table=offline::rgbCoefficients();
    upload(rgbTable,table.data(),table.size()*sizeof(float));
    allEmitters=true;
}

} // namespace sgi
