#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <GL/gl.h>
#include <cuda.h>
#include <cudaGL.h>
#include <optix.h>
#include <optix_function_table_definition.h>
#include <optix_stubs.h>
#include <optix_stack_size.h>
#include <jni.h>
#include "shared.h"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <limits>
#include <map>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <string>
#include <unordered_map>
#include <utility>
#include <vector>

namespace {
using Key = std::array<int, 3>;
constexpr unsigned photonCapacity = 1u << 18;
constexpr std::size_t maxEmitters = 192;
enum Program { Photons, Camera, Resolve, Display, Miss, Hit, ProgramCount };

void checkCuda(CUresult result, const char* operation) {
    if (result == CUDA_SUCCESS) return;
    const char* name = nullptr;
    const char* message = nullptr;
    cuGetErrorName(result, &name);
    cuGetErrorString(result, &message);
    throw std::runtime_error(std::string(operation) + ": " + (name ? name : "CUDA error") + " (" +
                             (message ? message : std::to_string(result)) + ")");
}
void checkOptix(OptixResult result, const char* operation, const char* log = nullptr) {
    if (result == OPTIX_SUCCESS) return;
    const char* name = optixGetErrorName(result);
    throw std::runtime_error(std::string(operation) + ": " + (name ? name : std::to_string(result)) +
                             (log && *log ? std::string(" / ") + log : ""));
}
#define CU(call) checkCuda((call), #call)
#define OX(call) checkOptix((call), #call)
void require(bool condition, const char* reason) {
    if (!condition) throw std::runtime_error(reason);
}

class CurrentContext {
    CUcontext previous_{};
    bool changed_{};
public:
    explicit CurrentContext(CUcontext context) {
        CU(cuCtxGetCurrent(&previous_));
        changed_ = previous_ != context;
        if (changed_) CU(cuCtxSetCurrent(context));
    }
    ~CurrentContext() { if (changed_) cuCtxSetCurrent(previous_); }
};

// Each CUDA allocation and release is ordered on the same stream as its last use.
// The synchronous fallback also supports older driver configurations without pools.
struct Device {
    CUdevice id{};
    CUcontext context{};
    CUstream stream{};
    bool pooled{};
    void open() {
        CU(cuInit(0));
        unsigned count = 0;
        CUdevice glDevice{};
        if (wglGetCurrentContext() &&
            cuGLGetDevices(&count, &glDevice, 1, CU_GL_DEVICE_LIST_CURRENT_FRAME) == CUDA_SUCCESS && count) {
            id = glDevice;
        } else {
            CU(cuDeviceGet(&id, 0));
        }
        CU(cuDevicePrimaryCtxRetain(&context, id));
        CurrentContext current(context);
        CU(cuStreamCreate(&stream, CU_STREAM_NON_BLOCKING));
        int supportsPools = 0;
        CU(cuDeviceGetAttribute(&supportsPools, CU_DEVICE_ATTRIBUTE_MEMORY_POOLS_SUPPORTED, id));
        pooled = supportsPools != 0;
        // A private pool avoids modifying this JVM's CUDA primary-context default pool.
        if (pooled) {
            CUmemPoolProps options{};
            options.allocType = CU_MEM_ALLOCATION_TYPE_PINNED;
            options.handleTypes = CU_MEM_HANDLE_TYPE_NONE;
            options.location.type = CU_MEM_LOCATION_TYPE_DEVICE;
            options.location.id = id;
            CU(cuMemPoolCreate(&pool, &options));
            uint64_t threshold = 96ull << 20;
            CU(cuMemPoolSetAttribute(pool, CU_MEMPOOL_ATTR_RELEASE_THRESHOLD, &threshold));
        }
    }
    CUdeviceptr allocate(std::size_t bytes) {
        CUdeviceptr ptr{};
        if (pooled) CU(cuMemAllocFromPoolAsync(&ptr, bytes, pool, stream));
        else CU(cuMemAlloc(&ptr, bytes));
        return ptr;
    }
    void release(CUdeviceptr ptr) noexcept {
        if (!ptr) return;
        if (!pooled || cuMemFreeAsync(ptr, stream) != CUDA_SUCCESS) cuMemFree(ptr);
    }
    ~Device() {
        if (stream) {
            cuStreamSynchronize(stream);
            if (pool) cuMemPoolDestroy(pool);
            cuStreamDestroy(stream);
        }
        if (context) cuDevicePrimaryCtxRelease(id);
    }
private:
    CUmemoryPool pool{};
};

class Buffer {
    Device* device_{};
    CUdeviceptr ptr_{};
    std::size_t size_{};
public:
    Buffer() = default;
    Buffer(const Buffer&) = delete;
    Buffer& operator=(const Buffer&) = delete;
    Buffer(Buffer&& other) noexcept { swap(other); }
    Buffer& operator=(Buffer&& other) noexcept { swap(other); return *this; }
    ~Buffer() { clear(); }
    CUdeviceptr get() const { return ptr_; }
    template<class T> T* as() const { return reinterpret_cast<T*>(ptr_); }
    std::size_t size() const { return size_; }
    void clear() {
        if (ptr_) device_->release(ptr_);
        ptr_ = 0;
        size_ = 0;
    }
    void reserve(Device& device, std::size_t bytes) {
        if (size_ >= bytes) return;
        CUdeviceptr next = device.allocate(bytes);
        clear();
        device_ = &device;
        ptr_ = next;
        size_ = bytes;
    }
private:
    void swap(Buffer& other) noexcept {
        std::swap(device_, other.device_);
        std::swap(ptr_, other.ptr_);
        std::swap(size_, other.size_);
    }
};

// Java can reuse/free a direct buffer immediately after section() returns. Keep
// our own pinned copy until CUDA signals that the asynchronous transfer completed.
struct Staging {
    void* ptr{};
    std::size_t capacity{};
    CUevent fence{};
    CUstream stream{};
    void prepare(CUstream target, std::size_t size) {
        stream = target;
        if (!fence) CU(cuEventCreate(&fence, CU_EVENT_DISABLE_TIMING));
        CU(cuEventSynchronize(fence));
        if (capacity >= size) return;
        void* next{};
        std::size_t larger = std::max(size, capacity + capacity / 2);
        CU(cuMemHostAlloc(&next, larger, 0));
        if (ptr) cuMemFreeHost(ptr);
        ptr = next;
        capacity = larger;
    }
    ~Staging() {
        if (fence) { cuEventSynchronize(fence); cuEventDestroy(fence); }
        if (ptr) cuMemFreeHost(ptr);
    }
};
struct Transfer {
    Staging& slot;
    explicit Transfer(Staging& s) : slot(s) {}
    Transfer(const Transfer&) = delete;
    ~Transfer() { cuEventRecord(slot.fence, slot.stream); }
    unsigned char* data() const { return static_cast<unsigned char*>(slot.ptr); }
    void to(CUdeviceptr dest, std::size_t offset, std::size_t bytes) const {
        CU(cuMemcpyHtoDAsync(dest, data() + offset, bytes, slot.stream));
    }
};

struct LocalEmitter {
    Emitter surface{};
    float minU{}, minV{}, maxU{}, maxV{};
};
struct Section {
    Buffer quads, gas;
    OptixTraversableHandle handle{};
    std::vector<LocalEmitter> lights;
};
struct Position { float x, y, z; };
struct alignas(OPTIX_SBT_RECORD_ALIGNMENT) SbtHeader { char bytes[OPTIX_SBT_RECORD_HEADER_SIZE]; };

struct MappedPbo {
    CUgraphicsResource resource{};
    CUstream stream{};
    bool mapped{};
    CUdeviceptr map(CUgraphicsResource candidate, CUstream queue, size_t minimum) {
        resource = candidate;
        stream = queue;
        CU(cuGraphicsMapResources(1, &resource, stream));
        mapped = true;
        size_t capacity = 0;
        CUdeviceptr out{};
        CU(cuGraphicsResourceGetMappedPointer(&out, &capacity, resource));
        require(capacity >= minimum, "OpenGL PBO has insufficient storage for this resolution");
        return out;
    }
    void unmap() {
        if (!mapped) return;
        CU(cuGraphicsUnmapResources(1, &resource, stream));
        mapped = false;
    }
    ~MappedPbo() { if (mapped) cuGraphicsUnmapResources(1, &resource, stream); }
};
struct Timer {
    CUevent start{}, end{};
    bool submitted{};
    void init() { CU(cuEventCreate(&start, CU_EVENT_DEFAULT)); CU(cuEventCreate(&end, CU_EVENT_DEFAULT)); }
    ~Timer() { if (start) cuEventDestroy(start); if (end) cuEventDestroy(end); }
};

class Renderer {
public:
    Device gpu; // Must outlive every allocation and timer.
    void initialize(const char* ptx, std::size_t bytes);
    void setAtlas(int width, int height, const unsigned char* pixels);
    void setSection(Key key, const Quad* quads, unsigned count);
    void remove(Key key);
    void reset();
    double render(GLuint pbo, int w, int h, const std::array<float,24>& camera, int flags, int bounces, int photonGrid);
    void readback(void* out, size_t capacity);
    void readLinear(void* out, size_t capacity);
    void releasePbo(GLuint pbo);
    ~Renderer();
private:
    void* optixLibrary{};
    OptixDeviceContext optix{};
    OptixModule module{};
    std::array<OptixProgramGroup, ProgramCount> groups{};
    OptixPipeline pipeline{};
    std::array<OptixShaderBindingTable,4> tables{};
    Buffer sbtHeaders, launchParams, indices, vertices, scratch, instances, sectionTable, ias, emitterTable, atlas;
    Buffer sample, guides[2], histories[2], photons, standalone;
    OptixDenoiser denoiser{};
    Buffer denoiseState, denoiseScratch, albedo;
    int denoiseWidth{}, denoiseHeight{};
    std::array<Staging, 8> uploads{};
    unsigned uploadCursor{}, indexCapacity{};
    std::array<Timer, 3> timers{};
    uint64_t rendered{};
    double lastMs{};
    std::map<Key, Section> sections;
    std::unordered_map<GLuint, CUgraphicsResource> pbos;
    std::vector<unsigned char> cpuAtlas;
    int atlasWidth{}, atlasHeight{}, emitterCount{}, width{}, height{}, lastFlags{-1}, lastBounces{}, lastGrid{};
    bool sceneDirty{true}, lightsDirty{true}, historyValid{}, lastStandalone{};
    Key nearLightCell{};
    std::array<float,24> previous{};
    OptixTraversableHandle scene{};
    Transfer transfer(size_t bytes) {
        Staging& s = uploads[uploadCursor++ % uploads.size()];
        s.prepare(gpu.stream, bytes);
        return Transfer(s);
    }
    void upload(Buffer& buffer, const void* src, size_t bytes) {
        if (!bytes) return;
        buffer.reserve(gpu, bytes);
        auto t = transfer(bytes);
        std::memcpy(t.data(), src, bytes);
        t.to(buffer.get(), 0, bytes);
    }
    void ensureIndices(unsigned quads);
    OptixTraversableHandle build(OptixBuildInput& input, Buffer& output);
    void rebuildScene();
    void selectLights(const std::array<float,24>& camera);
    void invalidate(Key key);
    unsigned emitterColor(const LocalEmitter& e) const;
    void sizeFrame(int w, int h);
    void prepareDenoiser();
    void denoise(const Buffer& color);
};

static void optixLog(unsigned level, const char* tag, const char* message, void*) {
    // Warnings/errors reach the normal launcher log, including driver-side failures.
    if (level <= 2) std::fprintf(stderr, "[SpectralGI/OptiX %s] %s\n", tag, message);
}

void Renderer::initialize(const char* ptx, std::size_t bytes) {
    OX(optixInitWithHandle(&optixLibrary));
    OptixDeviceContextOptions options{};
    options.logCallbackFunction = optixLog;
    options.logCallbackLevel = 2;
    OX(optixDeviceContextCreate(gpu.context, &options, &optix));
    OptixModuleCompileOptions compiler{};
    compiler.maxRegisterCount = OPTIX_COMPILE_DEFAULT_MAX_REGISTER_COUNT;
    compiler.optLevel = OPTIX_COMPILE_OPTIMIZATION_LEVEL_3;
    compiler.debugLevel = OPTIX_COMPILE_DEBUG_LEVEL_NONE;
    OptixPipelineCompileOptions stages{};
    stages.traversableGraphFlags = OPTIX_TRAVERSABLE_GRAPH_FLAG_ALLOW_SINGLE_LEVEL_INSTANCING;
    stages.numPayloadValues = 4;
    stages.numAttributeValues = 2;
    stages.pipelineLaunchParamsVariableName = "params";
    stages.usesPrimitiveTypeFlags = OPTIX_PRIMITIVE_TYPE_FLAGS_TRIANGLE;
    char log[8192]{};
    size_t logSize = sizeof(log);
    auto result = optixModuleCreate(optix, &compiler, &stages, ptx, bytes, log, &logSize, &module);
    log[sizeof(log)-1] = 0;
    checkOptix(result, "optixModuleCreate", log);
    std::array<OptixProgramGroupDesc, ProgramCount> desc{};
    const char* rays[] = {"__raygen__photons", "__raygen__camera", "__raygen__resolve","__raygen__display"};
    for (int i=0; i<Miss; ++i) {
        desc[i].kind = OPTIX_PROGRAM_GROUP_KIND_RAYGEN;
        desc[i].raygen.module = module;
        desc[i].raygen.entryFunctionName = rays[i];
    }
    desc[Miss].kind = OPTIX_PROGRAM_GROUP_KIND_MISS;
    desc[Miss].miss.module = module;
    desc[Miss].miss.entryFunctionName = "__miss__trace";
    desc[Hit].kind = OPTIX_PROGRAM_GROUP_KIND_HITGROUP;
    desc[Hit].hitgroup.moduleCH = module;
    desc[Hit].hitgroup.entryFunctionNameCH = "__closesthit__trace";
    desc[Hit].hitgroup.moduleAH = module;
    desc[Hit].hitgroup.entryFunctionNameAH = "__anyhit__trace";
    OptixProgramGroupOptions groupOptions{};
    for (int i=0; i<ProgramCount; ++i) {
        log[0] = 0;
        logSize = sizeof(log);
        result = optixProgramGroupCreate(optix, &desc[i], 1, &groupOptions, log, &logSize, &groups[i]);
        log[sizeof(log)-1] = 0;
        checkOptix(result, "optixProgramGroupCreate", log);
    }
    OptixPipelineLinkOptions link{};
    link.maxTraceDepth = 1; // All bounces and shadow rays run iteratively from raygen.
    log[0] = 0;
    logSize = sizeof(log);
    result = optixPipelineCreate(optix, &stages, &link, groups.data(), groups.size(), log, &logSize, &pipeline);
    log[sizeof(log)-1] = 0;
    checkOptix(result, "optixPipelineCreate", log);
    OptixStackSizes stack{};
    for (auto group : groups) OX(optixUtilAccumulateStackSizes(group, &stack, pipeline));
    unsigned traversal{}, state{}, continuation{};
    OX(optixUtilComputeStackSizes(&stack, 1, 0, 0, &traversal, &state, &continuation));
    OX(optixPipelineSetStackSize(pipeline, traversal, state, continuation, 2));
    std::array<SbtHeader, ProgramCount> records{};
    for (int i=0; i<ProgramCount; ++i) OX(optixSbtRecordPackHeader(groups[i], &records[i]));
    upload(sbtHeaders, records.data(), sizeof(records));
    for (int i=0; i<Miss; ++i) {
        auto& t = tables[i];
        t.raygenRecord = sbtHeaders.get() + i * sizeof(SbtHeader);
        t.missRecordBase = sbtHeaders.get() + Miss * sizeof(SbtHeader);
        t.missRecordCount = 1;
        t.missRecordStrideInBytes = sizeof(SbtHeader);
        t.hitgroupRecordBase = sbtHeaders.get() + Hit * sizeof(SbtHeader);
        t.hitgroupRecordCount = 1;
        t.hitgroupRecordStrideInBytes = sizeof(SbtHeader);
    }
    for (Timer& timer : timers) timer.init();
    const unsigned char white[]{255,255,255,255};
    setAtlas(1,1,white);
    CU(cuStreamSynchronize(gpu.stream));
    char name[128]{};
    CU(cuDeviceGetName(name, sizeof(name), gpu.id));
    std::fprintf(stderr, "[SpectralGI] OptiX %d, %s, stream-ordered allocations %s\n", OPTIX_VERSION, name, gpu.pooled ? "on" : "off");
}

Renderer::~Renderer() {
    if (gpu.stream) cuStreamSynchronize(gpu.stream);
    for (auto& pbo : pbos) cuGraphicsUnregisterResource(pbo.second);
    if (denoiser) optixDenoiserDestroy(denoiser);
    if (pipeline) optixPipelineDestroy(pipeline);
    for (auto group : groups) if (group) optixProgramGroupDestroy(group);
    if (module) optixModuleDestroy(module);
    if (optix) optixDeviceContextDestroy(optix);
    if (optixLibrary) optixUninitWithHandle(optixLibrary);
}

void Renderer::setAtlas(int w, int h, const unsigned char* pixels) {
    const auto bytes = size_t(w) * h * 4;
    std::vector<unsigned char> replacement(pixels, pixels + bytes);
    upload(atlas, replacement.data(), bytes);
    cpuAtlas.swap(replacement);
    atlasWidth = w;
    atlasHeight = h;
    lightsDirty = true;
    historyValid = false;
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

OptixTraversableHandle Renderer::build(OptixBuildInput& input, Buffer& output) {
    OptixAccelBuildOptions options{};
    options.buildFlags = OPTIX_BUILD_FLAG_PREFER_FAST_TRACE;
    options.operation = OPTIX_BUILD_OPERATION_BUILD;
    OptixAccelBufferSizes sizes{};
    OX(optixAccelComputeMemoryUsage(optix, &options, &input, 1, &sizes));
    scratch.reserve(gpu, sizes.tempSizeInBytes);
    output.reserve(gpu, sizes.outputSizeInBytes);
    OptixTraversableHandle handle{};
    OX(optixAccelBuild(optix, gpu.stream, &options, &input, 1, scratch.get(), scratch.size(),
                       output.get(), output.size(), &handle, nullptr, 0));
    return handle;
}

static Position areaVector(const Vertex& origin, const Vertex& a, const Vertex& b) {
    const float ax = a.x-origin.x, ay = a.y-origin.y, az = a.z-origin.z;
    const float bx = b.x-origin.x, by = b.y-origin.y, bz = b.z-origin.z;
    return {ay*bz-az*by, az*bx-ax*bz, ax*by-ay*bx};
}

static void gatherEmitter(Section& section, const Key& key, const Quad& q, unsigned& seen) {
    const auto a = areaVector(q.v[0], q.v[1], q.v[2]);
    const auto b = areaVector(q.v[0], q.v[2], q.v[3]);
    const float nx=a.x+b.x, ny=a.y+b.y, nz=a.z+b.z;
    const float length=std::sqrt(nx*nx + ny*ny + nz*nz);
    if (length < 1e-6f) return;
    // Deterministic bounded reservoir for sections filled with emissive blocks.
    const unsigned limit = 256;
    const unsigned n = ++seen;
    unsigned slot = n-1;
    if (n > limit) {
        unsigned h = n * 747796405u + 2891336453u;
        h = ((h >> ((h >> 28) + 4)) ^ h) * 277803737u;
        slot = ((h >> 22) ^ h) % n;
        if (slot >= limit) return;
    }
    LocalEmitter entry{};
    auto& e = entry.surface;
    e.area = 0.5f*length;
    e.nx = nx/length; e.ny = ny/length; e.nz = nz/length;
    e.x=key[0]*16.0f; e.y=key[1]*16.0f; e.z=key[2]*16.0f;
    e.rgb = q.material >> 8;
    entry.minU=entry.maxU=q.v[0].u;
    entry.minV=entry.maxV=q.v[0].v;
    for (const auto& v : q.v) {
        e.x+=0.25f*v.x; e.y+=0.25f*v.y; e.z+=0.25f*v.z;
        entry.minU=std::min(entry.minU, v.u); entry.maxU=std::max(entry.maxU, v.u);
        entry.minV=std::min(entry.minV, v.v); entry.maxV=std::max(entry.maxV, v.v);
    }
    if (slot == section.lights.size()) section.lights.push_back(entry);
    else section.lights[slot] = entry;
}

void Renderer::setSection(Key key, const Quad* data, unsigned count) {
    if (!count) { remove(key); return; }
    ensureIndices(count);
    const size_t quadBytes = sizeof(Quad)*count;
    const size_t positionBytes = sizeof(Position)*4*count;
    Section next;
    next.quads.reserve(gpu, quadBytes);
    vertices.reserve(gpu, positionBytes);
    // OptiX needs a single constant stride, while the game's 100-byte quad record
    // appends material after four 24-byte vertices. Use a tightly packed build input.
    unsigned flags = OPTIX_GEOMETRY_FLAG_DISABLE_ANYHIT;
    unsigned emitterFaces = 0;
    {
        auto stage = transfer(quadBytes + positionBytes);
        std::memcpy(stage.data(), data, quadBytes);
        auto* pos = reinterpret_cast<Position*>(stage.data()+quadBytes);
        for (unsigned q=0; q<count; ++q) {
            const auto& quad = data[q];
            for (const auto& v : quad.v) *pos++ = {v.x,v.y,v.z};
            unsigned material = quad.material & 255u;
            if (material == 4) flags = OPTIX_GEOMETRY_FLAG_NONE;
            if (material == 5) gatherEmitter(next, key, quad, emitterFaces);
        }
        stage.to(next.quads.get(), 0, quadBytes);
        stage.to(vertices.get(), quadBytes, positionBytes);
    }
    OptixBuildInput input{};
    input.type = OPTIX_BUILD_INPUT_TYPE_TRIANGLES;
    auto& triangles = input.triangleArray;
    const CUdeviceptr vertexPointer = vertices.get();
    triangles.vertexBuffers = &vertexPointer;
    triangles.vertexFormat = OPTIX_VERTEX_FORMAT_FLOAT3;
    triangles.vertexStrideInBytes = sizeof(Position);
    triangles.numVertices = count*4;
    triangles.indexBuffer = indices.get();
    triangles.indexFormat = OPTIX_INDICES_FORMAT_UNSIGNED_INT3;
    triangles.indexStrideInBytes = 3*sizeof(unsigned);
    triangles.numIndexTriplets = count*2;
    triangles.numSbtRecords = 1;
    triangles.flags = &flags;
    next.handle = build(input, next.gas);
    sections.insert_or_assign(key, std::move(next));
    invalidate(key);
}

void Renderer::invalidate(Key key) {
    sceneDirty = true;
    lightsDirty = true;
    // Distant chunk streaming should leave history at the player's position usable.
    float squared = 0;
    for (int axis=0; axis<3; ++axis) {
        float d = std::max(0.0f, std::abs(key[axis]*16.0f + 8.0f - previous[axis]) - 8.0f);
        squared += d*d;
    }
    if (squared <= 48.0f*48.0f) historyValid = false;
}
void Renderer::remove(Key key) {
    if (sections.erase(key)) invalidate(key);
}
void Renderer::reset() {
    sections.clear();
    scene=0; emitterCount=0; sceneDirty=true; lightsDirty=true; historyValid=false;
    instances.clear(); sectionTable.clear(); ias.clear(); emitterTable.clear();
}
void Renderer::rebuildScene() {
    if (!sceneDirty) return;
    if (sections.empty()) { scene=0; sceneDirty=false; return; }
    std::vector<OptixInstance> inst;
    std::vector<CUdeviceptr> pointers;
    inst.reserve(sections.size());
    pointers.reserve(sections.size());
    for (const auto& [key, section] : sections) {
        OptixInstance i{};
        i.transform[0]=1; i.transform[5]=1; i.transform[10]=1;
        i.transform[3]=key[0]*16.0f;
        i.transform[7]=key[1]*16.0f;
        i.transform[11]=key[2]*16.0f;
        i.instanceId = static_cast<unsigned>(pointers.size());
        i.visibilityMask=255;
        i.traversableHandle=section.handle;
        inst.push_back(i);
        pointers.push_back(section.quads.get());
    }
    upload(instances, inst.data(), inst.size()*sizeof(OptixInstance));
    upload(sectionTable, pointers.data(), pointers.size()*sizeof(CUdeviceptr));
    OptixBuildInput input{};
    input.type=OPTIX_BUILD_INPUT_TYPE_INSTANCES;
    input.instanceArray.instances=instances.get();
    input.instanceArray.numInstances=static_cast<unsigned>(inst.size());
    scene=build(input, ias);
    sceneDirty=false;
}

unsigned Renderer::emitterColor(const LocalEmitter& e) const {
    if (e.surface.rgb && e.surface.rgb != 0xffffff) return e.surface.rgb;
    float r=0,g=0,b=0,total=0;
    for (int j=0;j<4;++j) for (int i=0;i<4;++i) {
        float u=e.minU+(i+0.5f)*0.25f*(e.maxU-e.minU);
        float v=e.minV+(j+0.5f)*0.25f*(e.maxV-e.minV);
        int x=std::clamp(int(u*atlasWidth),0,atlasWidth-1);
        int y=std::clamp(int(v*atlasHeight),0,atlasHeight-1);
        const auto* p=cpuAtlas.data()+4*(size_t(y)*atlasWidth+x);
        float w=float(p[3])/255.0f * std::max({p[0],p[1],p[2]});
        w*=w;
        r+=w*p[0]; g+=w*p[1]; b+=w*p[2]; total+=w;
    }
    if (!total || std::max({r,g,b}) < 12*total) return 0xffc17a;
    return (unsigned(r/total)<<16) | (unsigned(g/total)<<8) | unsigned(b/total);
}
void Renderer::selectLights(const std::array<float,24>& camera) {
    Key cell{};
    for (int a=0;a<3;++a) cell[a]=int(std::floor(camera[a]/8));
    if (!lightsDirty && cell == nearLightCell) return;
    struct Candidate { float distance; const LocalEmitter* light; };
    std::vector<Candidate> found;
    for (const auto& [key, section] : sections) {
        if (section.lights.empty()) continue;
        bool nearby = true;
        for (int a=0;a<3;++a) nearby &= std::abs(key[a]*16.0f+8-camera[a]) < 56.0f;
        if (!nearby) continue;
        for (const auto& l : section.lights) {
            const auto& e=l.surface;
            float x=e.x-camera[0], y=e.y-camera[1], z=e.z-camera[2];
            float squared=x*x+y*y+z*z;
            if (squared <= 48.0f*48.0f) found.push_back({squared,&l});
        }
    }
    if (found.size() > maxEmitters) {
        std::nth_element(found.begin(),found.begin()+maxEmitters,found.end(),
                         [](const Candidate& a, const Candidate& b) { return a.distance < b.distance; });
        found.resize(maxEmitters);
    }
    std::vector<Emitter> list;
    list.reserve(found.size());
    for (const auto& c : found) {
        auto e=c.light->surface;
        e.rgb=emitterColor(*c.light);
        list.push_back(e);
    }
    upload(emitterTable,list.data(),list.size()*sizeof(Emitter));
    emitterCount=static_cast<int>(list.size());
    nearLightCell=cell;
    lightsDirty=false;
}

void Renderer::sizeFrame(int w,int h) {
    if (w==width && h==height) return;
    size_t bytes=size_t(w)*h*sizeof(F4);
    sample.reserve(gpu,bytes);
    for (int i=0;i<2;++i) {
        guides[i].reserve(gpu,bytes);
        histories[i].reserve(gpu,bytes);
    }
    width=w; height=h;
    historyValid=false;
}
void Renderer::prepareDenoiser() {
    if (denoiseWidth==width && denoiseHeight==height) return;
    if (!denoiser) {
        OptixDenoiserOptions options{};
        options.guideAlbedo=1;
        options.denoiseAlpha=OPTIX_DENOISER_ALPHA_MODE_COPY;
        OX(optixDenoiserCreate(optix,OPTIX_DENOISER_MODEL_KIND_HDR,&options,&denoiser));
    }
    OptixDenoiserSizes sizes{};
    OX(optixDenoiserComputeMemoryResources(denoiser,width,height,&sizes));
    denoiseState.reserve(gpu,sizes.stateSizeInBytes);
    denoiseScratch.reserve(gpu,sizes.withoutOverlapScratchSizeInBytes);
    albedo.reserve(gpu,size_t(width)*height*sizeof(F4));
    OX(optixDenoiserSetup(denoiser,gpu.stream,width,height,denoiseState.get(),denoiseState.size(),
                          denoiseScratch.get(),denoiseScratch.size()));
    denoiseWidth=width; denoiseHeight=height;
}
void Renderer::denoise(const Buffer& color) {
    const auto image=[this](const Buffer& target) {
        return OptixImage2D{target.get(),unsigned(width),unsigned(height),unsigned(width*sizeof(F4)),
                            sizeof(F4),OPTIX_PIXEL_FORMAT_FLOAT4};
    };
    OptixDenoiserParams settings{};
    settings.blendFactor=.035f;
    OptixDenoiserGuideLayer aux{};
    aux.albedo=image(albedo);
    OptixDenoiserLayer layer{};
    layer.input=image(color);
    layer.output=image(sample); // Raw samples are no longer needed after the temporal resolve.
    OX(optixDenoiserInvoke(denoiser,gpu.stream,&settings,denoiseState.get(),denoiseState.size(),
                           &aux,&layer,1,0,0,denoiseScratch.get(),denoiseScratch.size()));
}
double Renderer::render(GLuint pbo,int w,int h,const std::array<float,24>& camera,int flags,int bounces,int grid) {
    Timer& timer=timers[rendered%timers.size()];
    if (timer.submitted) {
        // Also bounds frames in flight. Never report an estimate derived from CPU submission time.
        CU(cuEventSynchronize(timer.end));
        float ms=0;
        CU(cuEventElapsedTime(&ms,timer.start,timer.end));
        lastMs=ms;
        timer.submitted=false;
    }
    CU(cuEventRecord(timer.start,gpu.stream));
    sizeFrame(w,h);
    rebuildScene();
    selectLights(camera);
    const size_t outputBytes=size_t(w)*h*4;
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
        standalone.reserve(gpu,outputBytes);
        out=standalone.get();
    }
    lastStandalone=false;
    if (scene) {
        if (flags!=lastFlags || bounces!=lastBounces || grid!=lastGrid) historyValid=false;
        if (std::abs(camera[17]-previous[17])>0.15f || camera[19]!=previous[19]) historyValid=false;
        const unsigned next=unsigned(rendered&1), prev=1-next;
        Params p{};
        p.scene=scene;
        p.sections=sectionTable.as<const Quad* const>();
        p.atlas=atlas.as<unsigned char>();
        p.atlasWidth=atlasWidth; p.atlasHeight=atlasHeight;
        p.emitters=emitterTable.as<Emitter>(); p.emitterCount=emitterCount;
        p.width=w; p.height=h; p.frame=int(rendered&0x7fffffffULL);
        p.flags=flags; p.bounces=bounces; p.photonGrid=grid;
        p.photonMask=photonCapacity-1;
        p.historyValid=historyValid ? 1 : 0;
        std::copy(camera.begin(),camera.end(),p.camera);
        std::copy(previous.begin(),previous.end(),p.previous);
        const bool usePhotons=(flags&2) && grid>0 && camera[17]>0.001f;
        if (usePhotons) {
            photons.reserve(gpu,photonCapacity*sizeof(PhotonCell));
            CU(cuMemsetD8Async(photons.get(),0,photonCapacity*sizeof(PhotonCell),gpu.stream));
            p.photons=photons.as<PhotonCell>();
        } else {
            p.flags &= ~2;
        }
        p.sample=sample.as<F4>();
        if (flags&8) {
            prepareDenoiser();
            p.albedo=albedo.as<F4>();
        }
        p.guide=guides[next].as<F4>(); p.prevGuide=guides[prev].as<F4>();
        p.history=histories[next].as<F4>(); p.prevHistory=histories[prev].as<F4>();
        p.output=reinterpret_cast<unsigned*>(out);
        upload(launchParams,&p,sizeof(p));
        if (usePhotons) OX(optixLaunch(pipeline,gpu.stream,launchParams.get(),sizeof(p),&tables[Photons],grid,grid,1));
        OX(optixLaunch(pipeline,gpu.stream,launchParams.get(),sizeof(p),&tables[Camera],w,h,1));
        OX(optixLaunch(pipeline,gpu.stream,launchParams.get(),sizeof(p),&tables[Resolve],w,h,1));
        if (flags&8) {
            denoise(histories[next]);
            OX(optixLaunch(pipeline,gpu.stream,launchParams.get(),sizeof(p),&tables[Display],w,h,1));
        }
        historyValid=true;
    } else {
        CU(cuMemsetD8Async(out,0,outputBytes,gpu.stream));
        if (!pbo) CU(cuMemsetD8Async(histories[rendered&1].get(),0,size_t(w)*h*sizeof(F4),gpu.stream));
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
    lastFlags=flags; lastBounces=bounces; lastGrid=grid;
    previous=camera;
    lastStandalone=!pbo;
    return lastMs;
}
void Renderer::readback(void* out,size_t capacity) {
    require(lastStandalone,"readback requires a completed render with glPbo=0");
    const size_t bytes=size_t(width)*height*4;
    require(capacity>=bytes,"readback buffer is too small");
    CU(cuMemcpyDtoH(out,standalone.get(),bytes));
}
void Renderer::readLinear(void* out,size_t capacity) {
    require(lastStandalone,"readLinear requires a completed render with glPbo=0");
    const size_t bytes=size_t(width)*height*sizeof(F4);
    require(capacity>=bytes,"linear readback buffer is too small");
    CU(cuMemcpyDtoH(out,histories[(rendered-1)&1].get(),bytes));
}
void Renderer::releasePbo(GLuint pbo) {
    const auto it=pbos.find(pbo);
    if (it==pbos.end()) return;
    CU(cuStreamSynchronize(gpu.stream));
    CU(cuGraphicsUnregisterResource(it->second));
    pbos.erase(it);
}

std::mutex apiMutex;
Renderer* active{};
template<class Fn> void jniCall(JNIEnv* env, Fn&& f) noexcept {
    try {
        std::lock_guard<std::mutex> guard(apiMutex);
        f();
    } catch (const std::exception& e) {
        if (!env->ExceptionCheck()) {
            jclass type=env->FindClass("java/lang/IllegalStateException");
            if (type) env->ThrowNew(type,e.what());
        }
    } catch (...) {
        if (!env->ExceptionCheck()) {
            jclass type=env->FindClass("java/lang/IllegalStateException");
            if (type) env->ThrowNew(type,"unknown native OptiX failure");
        }
    }
}
template<class Fn> void withRenderer(JNIEnv* env, Fn&& f) noexcept {
    jniCall(env,[&] {
        require(active!=nullptr,"SpectralGI has not been initialized");
        CurrentContext current(active->gpu.context);
        f(*active);
    });
}
void* direct(JNIEnv* env,jobject buffer,size_t required) {
    require(buffer!=nullptr,"native input must be a direct ByteBuffer");
    const auto capacity=env->GetDirectBufferCapacity(buffer);
    require(capacity>=0 && static_cast<uint64_t>(capacity)>=required,"direct ByteBuffer is too small");
    auto* data=env->GetDirectBufferAddress(buffer);
    require(data!=nullptr,"direct ByteBuffer has no address");
    return data;
}
} // namespace

extern "C" {
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_init(JNIEnv* env,jclass,jbyteArray code) {
    jniCall(env,[&] {
        require(!active,"SpectralGI has already been initialized");
        require(code!=nullptr,"PTX input is null");
        jsize n=env->GetArrayLength(code);
        require(n>0 && n<(64<<20),"invalid PTX size");
        std::string ptx(n,'\0');
        env->GetByteArrayRegion(code,0,n,reinterpret_cast<jbyte*>(ptx.data()));
        if (env->ExceptionCheck()) return;
        auto next=std::make_unique<Renderer>();
        try {
            next->gpu.open();
            CurrentContext current(next->gpu.context);
            try { next->initialize(ptx.data(),ptx.size()); }
            catch (...) { next.reset(); throw; }
            active=next.release();
        } catch (...) {
            if (next && next->gpu.context) {
                CurrentContext current(next->gpu.context);
                next.reset();
            }
            throw;
        }
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_atlas(JNIEnv* env,jclass,jint w,jint h,jobject buffer) {
    withRenderer(env,[&](Renderer& r) {
        require(w>0 && h>0 && w<=32768 && h<=32768 && uint64_t(w)*h<=(1ull<<28),"invalid RGBA atlas dimensions");
        auto* data=static_cast<const unsigned char*>(direct(env,buffer,size_t(w)*h*4));
        r.setAtlas(w,h,data);
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_section(JNIEnv* env,jclass,jint x,jint y,jint z,jobject buffer,jint count) {
    withRenderer(env,[&](Renderer& r) {
        require(count>=0 && count<=(1<<20),"invalid section quad count");
        auto* data=count ? static_cast<const Quad*>(direct(env,buffer,size_t(count)*sizeof(Quad))) : nullptr;
        r.setSection({x,y,z},data,unsigned(count));
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_remove(JNIEnv* env,jclass,jint x,jint y,jint z) {
    withRenderer(env,[&](Renderer& r) { r.remove({x,y,z}); });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_reset(JNIEnv* env,jclass) {
    withRenderer(env,[&](Renderer& r) { r.reset(); });
}
JNIEXPORT jdouble JNICALL Java_dev_spectralgi_NativeBridge_render(JNIEnv* env,jclass,jint pbo,jint w,jint h,jfloatArray source,jint flags,jint bounces,jint grid) {
    double ms=0;
    withRenderer(env,[&](Renderer& r) {
        require(w>0 && h>0 && uint64_t(w)*h<=(1u<<25),"invalid frame dimensions");
        require(bounces>=1 && bounces<=32 && grid>=0 && grid<=2048,"invalid bounce count or photon grid");
        require(source!=nullptr && env->GetArrayLength(source)>=20,"camera needs at least 20 floats");
        std::array<float,24> camera{};
        const int n=std::min<int>(env->GetArrayLength(source),camera.size());
        env->GetFloatArrayRegion(source,0,n,camera.data());
        if (!env->ExceptionCheck()) ms=r.render(GLuint(pbo),w,h,camera,flags,bounces,grid);
    });
    return ms;
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_readback(JNIEnv* env,jclass,jobject buffer) {
    withRenderer(env,[&](Renderer& r) {
        void* data=direct(env,buffer,1);
        r.readback(data,static_cast<size_t>(env->GetDirectBufferCapacity(buffer)));
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_readLinear(JNIEnv* env,jclass,jobject buffer) {
    withRenderer(env,[&](Renderer& r) {
        void* data=direct(env,buffer,1);
        r.readLinear(data,static_cast<size_t>(env->GetDirectBufferCapacity(buffer)));
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_releasePbo(JNIEnv* env,jclass,jint pbo) {
    withRenderer(env,[&](Renderer& r) { r.releasePbo(GLuint(pbo)); });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_close(JNIEnv* env,jclass) {
    jniCall(env,[&] {
        if (!active) return;
        CurrentContext current(active->gpu.context);
        delete std::exchange(active,nullptr);
    });
}
}
