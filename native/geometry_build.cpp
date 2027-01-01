// Single-stream and batched GAS builds, transient scratch and terrain compaction.
#include "renderer.h"
#include <optix_micromap.h>
#include <string_view>

namespace sgi {

// OptiX writes one size_t per eligible build. Copy a batch in a single DMA.
// A live frame polls older batches. An offline job drains its sizes before
// constructing the IAS so even a single photo can reuse the smaller buffers.
void Renderer::GasBatch::submit(Device& gpu) {
    results.prepare(gpu.stream,jobs.size()*sizeof(size_t));
    CU(cuMemcpyDtoHAsync(results.ptr,sizes.get(),count*sizeof(size_t),gpu.stream));
    results.record();
    checkCuda(results.recorded,"cuEventRecord (geometry readback)");
    submitted=true;
}

CUdeviceptr Renderer::compactSize(const Key& key,Section& section,bool dry) {
    static const bool enabled=[]{
        const char* x=std::getenv("SPECTRALGI_GAS_COMPACT");
        return !x || x[0]!='0';
    }();
    // Animated entity sections, transient strikes and dynamic refits turn
    // over too quickly. The original quad buffer is never changed.
    if(!enabled || (!gpu.pooled && !allEmitters) || section.regularCount()<128 ||
       (keyY(key)!=key[1] && !distantTerrain(key))) return 0;
    if(openBatch && openBatch->count==openBatch->jobs.size()) finishCompaction();
    if(!openBatch) {
        for(auto& b:compaction) if(!b.submitted) {
            if(!b.sizes.reserve(gpu,b.jobs.size()*sizeof(size_t),true)) break;
            openBatch=&b;
            break;
        }
    }
    if(!openBatch) { ++compactSkipped; return 0; } // never stall terrain upload for space
    const size_t i=openBatch->count++;
    const auto build=++buildNumber;
    (dry?section.dryBuild:section.gasBuild)=build;
    openBatch->jobs[i]={key,build,dry};
    return openBatch->sizes.get()+i*sizeof(size_t);
}

static int buildWidth() {
    static const int width=[]{
        const char* v=std::getenv("SPECTRALGI_GAS_STREAMS");
        return v?std::clamp(std::atoi(v),1,8):8;
    }();
    return width;
}

// Returns a pointer to a packed vertex range owned by this batch. Suppress
// additional device workspaces close to the memory limit. The ordinary
// single-stream path remains available for oversized sections and refits.
CUdeviceptr Renderer::deferPositions(size_t bytes,CUdeviceptr compact) {
    if(!allEmitters || !gpu.pooled || !compact || buildWidth()==1 || serialBuilds ||
       bytes>batchLimit) return 0;
    if(!prepared.get()) {
        size_t available,total;
        CU(cuMemGetInfo(&available,&total));
        if(available<128u<<20 || !prepared.reserve(gpu,batchLimit,true)) {
            serialBuilds=true;
            return 0;
        }
    }
    const auto ptr=prepared.get()+preparedBytes;
    preparedBytes+=bytes;
    openBatch->jobs[openBatch->count-1].positions=ptr;
    return ptr;
}

static OptixBuildInput triangleInput(const CUdeviceptr& positions,unsigned count,unsigned stride,
                                     CUdeviceptr indices,const unsigned& flags,CUdeviceptr offsets) {
    OptixBuildInput input{};
    input.type=OPTIX_BUILD_INPUT_TYPE_TRIANGLES;
    auto& t=input.triangleArray;
    t.vertexBuffers=&positions;
    t.vertexFormat=OPTIX_VERTEX_FORMAT_FLOAT3;
    t.vertexStrideInBytes=stride;
    t.numVertices=count*4;
    t.indexBuffer=indices;
    t.indexFormat=OPTIX_INDICES_FORMAT_UNSIGNED_INT3;
    t.indexStrideInBytes=3*sizeof(unsigned);
    t.numIndexTriplets=count*2;
    t.numSbtRecords=1;
    t.flags=&flags;
    if (offsets) {
        // The record selects the traversal flag only. All ray types use the same hit program
        // (zero SBT trace stride), so no extra program or change to primitive numbering is needed.
        static const unsigned groups[]={OPTIX_GEOMETRY_FLAG_DISABLE_ANYHIT,OPTIX_GEOMETRY_FLAG_NONE};
        t.flags=groups;
        t.numSbtRecords=2;
        t.sbtIndexOffsetBuffer=offsets;
        t.sbtIndexOffsetSizeInBytes=1;
        t.sbtIndexOffsetStrideInBytes=1;
    }
    return input;
}

bool Renderer::Lane::prepare(Device& gpu,size_t bytes) {
    if(!scratch.reserve(gpu,bytes,true)) return false;
    if(!stream) {
        const auto status=cuStreamCreate(&stream,CU_STREAM_NON_BLOCKING);
        if(status==CUDA_ERROR_OUT_OF_MEMORY) return false;
        checkCuda(status,"create terrain stream");
    }
    if(!done) {
        const auto status=cuEventCreate(&done,CU_EVENT_DISABLE_TIMING);
        if(status==CUDA_ERROR_OUT_OF_MEMORY) return false;
        checkCuda(status,"create terrain fence");
    }
    return true;
}

bool Renderer::buildPanelOpacity(PanelAsset& asset) {
    const auto& faces=asset.model.faces;
    const panelOpacity::Atlas image{cpuAtlas.data(),atlasWidth,atlasHeight,atlasUvRows?atlasUvRows:atlasHeight};
    if (image.w<16 || image.h<16 || image.rows>image.h || cpuAtlas.size()<size_t(image.w)*image.h*4) return false;
    const unsigned level=unsigned(panelSubdivision), micro=1u<<(2*level), count=unsigned(faces.size())*2;
    constexpr auto format=OPTIX_OPACITY_MICROMAP_FORMAT_4_STATE;
    static_assert(unsigned(panelOpacity::Clear)==OPTIX_OPACITY_MICROMAP_STATE_TRANSPARENT &&
                  unsigned(panelOpacity::Solid)==OPTIX_OPACITY_MICROMAP_STATE_OPAQUE &&
                  unsigned(panelOpacity::Unknown)==OPTIX_OPACITY_MICROMAP_STATE_UNKNOWN_OPAQUE);
    std::vector<unsigned char> bits(count*micro/4);
    size_t budget=32u<<20;
    unsigned known=0;
    for (unsigned t=0;t<count;++t) {
        // A promoted support face has no alpha test. Its UV might sit
        // next to clear texels and must never become a hole in the GAS.
        if ((faces[t/2].material&255u)==0) {
            std::memset(bits.data()+t*micro/4,0x55,micro/4); // four opaque states per byte
            known+=micro;
            continue;
        }
        panelOpacity::Triangle uv(faces[t/2],t%2,image);
        if (!uv.valid) return false;
        known+=panelMasks.bake(image,uv,micro,bits.data()+t*micro/4,asset.coverage,budget,[&](unsigned i) {
            float2 a,b,c;
            optixMicromapIndexToBaseBarycentrics(i,level,a,b,c);
            return panelOpacity::bounds(image,uv.at(a.x,a.y),uv.at(b.x,b.y),uv.at(c.x,c.y));
        });
    }
    if (known*4<count*micro) return false;
    panelOpacity::Indexed table;
    const unsigned bytes=micro/4;
    table.pack(bits,bytes);
    if (table.indices.size()!=count) return false;
    const unsigned patterns=unsigned(table.patterns.size()/bytes);
    const size_t key=std::hash<std::string_view>{}({
        reinterpret_cast<const char*>(table.patterns.data()),table.patterns.size()});
    auto range=opacityCache.equal_range(key);
    for (auto it=range.first;it!=range.second;++it) {
        auto p=it->second.lock();
        if (p && p->level==level && p->patterns==table.patterns) {
            asset.opacity=std::move(p);
            break;
        }
    }
    if (!asset.opacity) {
        auto p=std::make_shared<PanelMasks>();
        p->level=level;
        std::vector<OptixOpacityMicromapDesc> desc(patterns);
        for (unsigned i=0;i<patterns;++i) desc[i]={i*bytes,static_cast<unsigned short>(level),format};
        OptixOpacityMicromapHistogramEntry histogram{patterns,level,format};
        OptixOpacityMicromapArrayBuildInput bake{};
        bake.flags=OPTIX_OPACITY_MICROMAP_FLAG_PREFER_FAST_TRACE;
        bake.numMicromapHistogramEntries=1;
        bake.micromapHistogramEntries=&histogram;
        OptixMicromapBufferSizes sizes{};
        if (optixOpacityMicromapArrayComputeMemoryUsage(optix,&bake,&sizes)!=OPTIX_SUCCESS) return false;
        Buffer source,descriptors,tmp;
        if (!p->array.reserve(gpu,sizes.outputSizeInBytes,true) ||
            !tmp.reserve(gpu,sizes.tempSizeInBytes,true)) return false;
        upload(source,table.patterns.data(),table.patterns.size());
        upload(descriptors,desc.data(),desc.size()*sizeof(desc[0]));
        bake.inputBuffer=source.get();
        bake.perMicromapDescBuffer=descriptors.get();
        OptixMicromapBuffers buffers{p->array.get(),p->array.size(),tmp.get(),tmp.size()};
        if (optixOpacityMicromapArrayBuild(optix,gpu.stream,&bake,&buffers)!=OPTIX_SUCCESS) return false;
        p->patterns=std::move(table.patterns);
        opacityCache.emplace(key,p);
        asset.opacity=std::move(p);
    }
    Buffer remap;
    upload(remap,table.indices.data(),count*sizeof(uint16_t));
    const CUdeviceptr positions=vertices.get();
    const unsigned flags=OPTIX_GEOMETRY_FLAG_NONE;
    auto input=triangleInput(positions,count/2,sizeof(Position),indices.get(),flags,0);
    auto& mask=input.triangleArray.opacityMicromap;
    mask.indexingMode=OPTIX_OPACITY_MICROMAP_ARRAY_INDEXING_MODE_INDEXED;
    mask.indexBuffer=remap.get();
    mask.indexSizeInBytes=sizeof(uint16_t);
    mask.opacityMicromapArray=asset.opacity->array.get();
    OptixOpacityMicromapUsageCount usage{count,level,format};
    mask.numMicromapUsageCounts=1;
    mask.micromapUsageCounts=&usage;
    asset.handle=build(input,asset.gas);
    if (std::getenv("SPECTRALGI_GAS_LOG"))
        std::fprintf(stderr,"[SpectralGI] Panel coverage level=%u known=%u total=%u bytes=%zu\n",
                     level,known,count*micro,asset.opacity->array.size());
    return true;
}

// Each build reads the shared indices, its own vertices and its own
// scratch. All allocations and releases stay ordered on the main stream.
// A single event fans out after upload. The size readback waits for every
// stream to join. Never wait on the host between two GAS builds.
void Renderer::buildBatch() {
    if(!preparedBytes) return;
    struct Task {
        OptixBuildInput input{};
        OptixAccelEmitDesc size{};
        Section* section{};
        size_t scratch{};
    };
    std::vector<Task> tasks;
    tasks.reserve(openBatch->count);
    std::array<size_t,8> need{};
    size_t width=buildWidth();
    OptixAccelBuildOptions options{};
    options.buildFlags=OPTIX_BUILD_FLAG_PREFER_FAST_TRACE|OPTIX_BUILD_FLAG_ALLOW_COMPACTION;
    options.operation=OPTIX_BUILD_OPERATION_BUILD;
    for(size_t i=0;i<openBatch->count;++i) {
        auto& job=openBatch->jobs[i];
        if(!job.positions) continue;
        auto it=sections.find(job.key);
        if(it==sections.end() || it->second.gasBuild!=job.build) continue;
        auto& s=it->second;
        auto& task=tasks.emplace_back();
        task.section=&s;
        task.input=triangleInput(job.positions,s.regularCount(),sizeof(Position),indices.get(),s.geometryFlags,s.cutoutOffsets());
        task.size.type=OPTIX_PROPERTY_TYPE_COMPACTED_SIZE;
        task.size.result=openBatch->sizes.get()+i*sizeof(size_t);
        OptixAccelBufferSizes sizes{};
        OX(optixAccelComputeMemoryUsage(optix,&options,&task.input,1,&sizes));
        task.scratch=sizes.tempSizeInBytes;
        s.gas.reserve(gpu,sizes.outputSizeInBytes);
    }
    // Neighbouring chunks often have similar workloads. Distribute the
    // largest builds first, retaining the original allocation and readback
    // order. Scratch must follow the assignment, including short batches.
    width=std::min(width,tasks.size());
    std::stable_sort(tasks.begin(),tasks.end(),[](const Task& a,const Task& b) {
        return a.section->count>b.section->count;
    });
    for(size_t i=0;i<tasks.size();++i)
        need[i%width]=std::max(need[i%width],tasks[i].scratch);
    for(size_t i=0;i<width && width>1;++i) {
        if(!lanes[i].prepare(gpu,need[i])) {
            serialBuilds=true;
            width=1;
            for(auto& lane:lanes) lane.scratch.clear();
            break;
        }
    }
    if(width<=1) {
        for(auto& t:tasks)
            t.section->handle=build(t.input,t.section->gas,Build::Static,t.size.result);
        preparedBytes=0;
        return;
    }
    try {
        CU(cuEventRecord(lanes[0].done,gpu.stream));
        for(size_t i=0;i<width;++i) CU(cuStreamWaitEvent(lanes[i].stream,lanes[0].done,0));
        for(size_t i=0;i<tasks.size();++i) {
            auto& t=tasks[i];
            auto& lane=lanes[i%width];
            auto& g=t.section->gas;
            OX(optixAccelBuild(optix,lane.stream,&options,&t.input,1,lane.scratch.get(),lane.scratch.size(),
                               g.get(),g.size(),&t.section->handle,&t.size,1));
        }
        for(size_t i=0;i<width;++i) {
            CU(cuEventRecord(lanes[i].done,lanes[i].stream));
            CU(cuStreamWaitEvent(gpu.stream,lanes[i].done,0));
        }
    } catch(...) {
        // Do not let the caller reclaim another stream's inputs on error.
        for(size_t i=0;i<width;++i) cuStreamSynchronize(lanes[i].stream);
        throw;
    }
    preparedBytes=0;
}

void Renderer::releaseBuildStorage() {
    if(!prepared.get()) return;
    for(auto& lane:lanes) lane.scratch.clear();
    prepared.clear();
    preparedBytes=0;
}

void Renderer::finishCompaction() {
    if(openBatch) {
        buildBatch();
        openBatch->submit(gpu);
        openBatch=nullptr;
    }
    for(auto& batch:compaction) {
        if(!batch.submitted) continue;
        const CUevent ready=batch.results.fence;
        const auto status=allEmitters?cuEventSynchronize(ready):cuEventQuery(ready);
        if(status==CUDA_ERROR_NOT_READY) continue;
        checkCuda(status,"terrain GAS sizes");
        const auto* bytes=static_cast<const size_t*>(batch.results.ptr);
        for(size_t i=0;i<batch.count;++i) {
            const auto& job=batch.jobs[i];
            auto entry=sections.find(job.key);
            if(entry==sections.end()) { ++compactStale; continue; }
            Section& s=entry->second;
            auto& stamp=job.dry?s.dryBuild:s.gasBuild;
            // Section keys, allocation addresses and even traversable
            // handles may be reused after an unload. Only the build is unique.
            if(stamp!=job.build) { ++compactStale; continue; }
            stamp=0;
            auto& gas=job.dry?s.dryGas:s.gas;
            auto& handle=job.dry?s.dryHandle:s.handle;
            const size_t size=bytes[i];
            Buffer smaller;
            if(!size || size>=gas.size() || gas.size()-size<4096 ||
               !smaller.reserve(gpu,size,true)) {
                ++compactSkipped;
                continue;
            }
            OptixTraversableHandle next{};
            OX(optixAccelCompact(optix,gpu.stream,handle,smaller.get(),size,&next));
            compactSavings+=gas.size()-size;
            ++compactedCount;
            handle=next;
            gas=std::move(smaller); // release the source after compact on this stream
            sceneDirty=true;
        }
        batch.count=0;
        batch.submitted=false;
    }
}

void Renderer::ensureIndices(unsigned count) {
    if (count <= indexCapacity) return;
    unsigned capacity = 64;
    while (capacity < count) capacity *= 2;
    const auto bytes = size_t(capacity) * 6 * sizeof(unsigned);
    indices.reserve(gpu, bytes);
    auto stage = transfer(bytes);
    auto* dest = reinterpret_cast<unsigned*>(stage.data());
    for (unsigned q=0; q<capacity; ++q) {
        const unsigned i=q*4;
        const unsigned triangles[6]{i, i+1, i+2, i, i+2, i+3};
        std::memcpy(dest + 6*q, triangles, sizeof(triangles));
    }
    stage.to(indices.get(), 0, bytes);
    indexCapacity = capacity;
}

OptixTraversableHandle Renderer::build(OptixBuildInput& input,Buffer& output,Build mode,CUdeviceptr compact) {
    OptixAccelBuildOptions options{};
    options.buildFlags = OPTIX_BUILD_FLAG_PREFER_FAST_TRACE;
    if (input.type==OPTIX_BUILD_INPUT_TYPE_TRIANGLES && input.triangleArray.opacityMicromap.opacityMicromapArray)
        options.buildFlags|=OPTIX_BUILD_FLAG_ALLOW_DISABLE_OPACITY_MICROMAPS;
    OptixAccelEmitDesc property{};
    if(compact) {
        options.buildFlags|=OPTIX_BUILD_FLAG_ALLOW_COMPACTION;
        property.type=OPTIX_PROPERTY_TYPE_COMPACTED_SIZE;
        property.result=compact;
    }
    if (mode!=Build::Static) options.buildFlags|=OPTIX_BUILD_FLAG_ALLOW_UPDATE;
    options.operation = mode==Build::Refit?OPTIX_BUILD_OPERATION_UPDATE:OPTIX_BUILD_OPERATION_BUILD;
    OptixAccelBufferSizes sizes{};
    OX(optixAccelComputeMemoryUsage(optix, &options, &input, 1, &sizes));
    scratch.reserve(gpu, mode==Build::Refit?sizes.tempUpdateSizeInBytes:sizes.tempSizeInBytes);
    require(mode!=Build::Refit || output.size()>=sizes.outputSizeInBytes,"invalid acceleration refit");
    output.reserve(gpu, sizes.outputSizeInBytes);
    OptixTraversableHandle handle{};
    OX(optixAccelBuild(optix, gpu.stream, &options, &input, 1, scratch.get(), scratch.size(),
                       output.get(), output.size(), &handle, compact?&property:nullptr, compact?1u:0u));
    return handle;
}

OptixTraversableHandle Renderer::triangles(unsigned count,unsigned stride,CUdeviceptr indexBuffer,
                                             unsigned flags,Buffer& output,Build mode,CUdeviceptr compact,CUdeviceptr offsets) {
    const CUdeviceptr positions=vertices.get();
    auto input=triangleInput(positions,count,stride,indexBuffer,flags,offsets);
    return build(input,output,mode,compact);
}

} // namespace sgi
