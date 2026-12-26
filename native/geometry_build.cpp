// Single-stream and batched GAS builds, transient scratch and terrain compaction.
#include "renderer.h"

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
    if(!enabled || (!gpu.pooled && !allEmitters) || section.count<128 ||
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
                                     CUdeviceptr indices,const unsigned& flags) {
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
        task.input=triangleInput(job.positions,s.count,sizeof(Position),indices.get(),s.geometryFlags);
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
                                             unsigned flags,Buffer& output,Build mode,CUdeviceptr compact) {
    const CUdeviceptr positions=vertices.get();
    auto input=triangleInput(positions,count,stride,indexBuffer,flags);
    return build(input,output,mode,compact);
}

} // namespace sgi
