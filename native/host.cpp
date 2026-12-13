#define WIN32_LEAN_AND_MEAN
#include <chrono>
#include <random>
#include "platform.h"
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
#include <condition_variable>
#include <thread>
#include <stdexcept>
#include <string>
#include <unordered_map>
#include <utility>
#include <vector>

static int optixUsers=0;
static std::string offlinePtxCode;     // offline.ptx (offline programs, separate module)
static float lookBloom=0, lookNight=0; // light look strengths (NativeBridge.look; 0 = off)
static TerrainFog terrainFog{};
static float tierDistance=0, coverageBand=0; static int tierBounces=3;   // distance tiers (NativeBridge.tiers)
static float lightRange=48;              // real-time light table radius (blocks; NativeBridge.tiers)
namespace offline {
void fitRgbTable(std::vector<float>& table);   // offline.cpp
struct CpuScene {
    std::vector<std::vector<Quad>> quads; std::vector<std::array<float,3>> offsets;
    std::vector<unsigned char> atlas; int atlasW=0, atlasH=0;
    std::vector<unsigned> spec, normal;
    std::vector<Emitter> emitters; std::vector<LightSlot> cells; int lightOrigin[3]{};
    std::vector<F4> env; std::vector<float> envCdf;
    std::vector<float> rgbTable, emitterCdf; std::vector<unsigned> emitterHash; unsigned hashMask=0;
    float camera[32]{}; int width=0, height=0, flags=0;
    OfflineParams settings{};
    std::vector<F4> hdri; int hdriW=0, hdriH=0;     // (layout must match offline.cpp)
    int atlasUvRows=0;
    float wavePhase[WAVE_PHASES]{};
};
void cpuStart(CpuScene&& scene,int threads,const std::string& dir);
void cpuStop();
void cpuRead(float* sum,float* sumSq,float* albedo,float* normal);
void lookImage(const float* rgb,int w,int h,float exposure,float bloom,float night,float* out);   // light look, CPU
void lookBloomWeightsHost(float bloom,float* eta);   // optics.cuh lookBloomWeights (bloom pyramid level weights)
int cpuPasses();
void cpuResumeAt(unsigned passes);
void cpuOverflow(unsigned* out);
size_t vertexBytes(); size_t visibleBytes(); size_t splatListBytes();
}
namespace {
using Key = std::array<int, 3>;
// Section keys with y >= 4096 hold the offline snapshot's entities (key y + 8192): the same place as the terrain
// section, a key of its own (the snapshot's terrain stays untouched when entities move).
constexpr int ENTITY_KEY_Y = 8192;
// Entity sections are keyed at the camera's section with y + ENTITY_KEY_Y (seen by shadow rays, reflections and
// bounces only: the game draws those entities) or y + 2 ENTITY_KEY_Y (traced entities: camera rays see them too).
inline bool tracedEntities(const Key& k) { return k[1] >= 3*ENTITY_KEY_Y/2; }
inline int keyY(const Key& k) { return tracedEntities(k) ? k[1]-2*ENTITY_KEY_Y : k[1] >= ENTITY_KEY_Y/2 ? k[1]-ENTITY_KEY_Y : k[1]; }
constexpr unsigned photonCapacity = 1u << 20;
constexpr std::size_t maxEmitters = 256;   // real-time light table (nearest first; the rest: BSDF hits only)
enum Program { Photons, Camera, Resolve, Display, EnvBake, EnvRows, EnvMarginal, Exposure, LightGrid, Walk, Finish, Restir, RestirGi, WalkGi, Miss, Hit, ProgramCount };
using CameraBlock = std::array<float, CAMERA_FLOATS>;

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
    double cx{}, cy{}, cz{};         // World-space face center (absolute).
    Key key{};                       // Section; surface.corner is local to it until the table is built.
    float minU{}, minV{}, maxU{}, maxV{};
    unsigned material{}, quad{};     // quad = index within its section
    unsigned outside{0xffffffffu};   // medium outside the face (0 air, water material word), 0xffffffff unknown
};
struct Section {
    Buffer quads, gas;
    OptixTraversableHandle handle{};
    std::vector<LocalEmitter> lights;
    unsigned instance{};             // OptixInstance::instanceId of the current IAS
    unsigned count{};                // quads
    Buffer previous;                 // traced entities: the quads' corners one frame ago (setSectionPrevious)
    unsigned previousQuads{};        // 0: none (the section's pixels then move with the camera only)
    uint64_t hash{};                 // FNV-1a of the quad data (detects real edits)
    std::vector<Quad> host;          // offline instance only: host copy for the CPU workers (Embree)
};
struct Position { float x, y, z; };
struct alignas(OPTIX_SBT_RECORD_ALIGNMENT) SbtHeader { char bytes[OPTIX_SBT_RECORD_HEADER_SIZE]; };

struct MappedPbo {
    CUgraphicsResource resource{};
    CUstream stream{};
    bool mapped{};
    size_t capacity{};
    CUdeviceptr map(CUgraphicsResource candidate, CUstream queue, size_t minimum) {
        resource = candidate;
        stream = queue;
        CU(cuGraphicsMapResources(1, &resource, stream));
        mapped = true;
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

#include "nrc.cuh"
static_assert(sizeof(NrcRecord)==15*sizeof(float));

// ------------------------------------------------------------ DLSS Ray Reconstruction
// ngxbridge.dll is built with MSVC (it links NVIDIA's NGX loader, which MinGW cannot) and sits
// next to this DLL together with nvngx_dlssd.dll. NGX takes CUDA texture objects over arrays.
struct NgxbInputs {
    unsigned long long color, output, depth, motion, diffuseAlbedo, specularAlbedo, normals, roughness;
    float jitterX, jitterY, frameMs, preExposure;
    int reset;
    unsigned renderWidth, renderHeight;
    float worldToView[16], viewToClip[16];
};
struct TexArray {
    CUarray array{};
    CUtexObject tex{};
    CUsurfObject surf{};     // Writable view for outputs (NGX requires read/write access there).
    int w{}, h{};
    size_t pixel{};
    void create(int width, int height, unsigned channels, bool surface) {
        destroy();
        CUDA_ARRAY3D_DESCRIPTOR d{};
        d.Width=width; d.Height=height; d.Format=CU_AD_FORMAT_FLOAT; d.NumChannels=channels;
        d.Flags=surface ? CUDA_ARRAY3D_SURFACE_LDST : 0;
        CU(cuArray3DCreate(&array,&d));
        CUDA_RESOURCE_DESC r{};
        r.resType=CU_RESOURCE_TYPE_ARRAY; r.res.array.hArray=array;
        CUDA_TEXTURE_DESC td{};
        td.addressMode[0]=td.addressMode[1]=CU_TR_ADDRESS_MODE_CLAMP;
        td.filterMode=CU_TR_FILTER_MODE_POINT;
        CU(cuTexObjectCreate(&tex,&r,&td,nullptr));
        if (surface) CU(cuSurfObjectCreate(&surf,&r));
        w=width; h=height; pixel=channels*sizeof(float);
    }
    // Copies the top-left width x height region between a tightly packed buffer and the array.
    void copy(CUdeviceptr linear, CUstream stream, bool toArray, int width, int height) const {
        CUDA_MEMCPY2D c{};
        if (toArray) {
            c.srcMemoryType=CU_MEMORYTYPE_DEVICE; c.srcDevice=linear; c.srcPitch=width*pixel;
            c.dstMemoryType=CU_MEMORYTYPE_ARRAY; c.dstArray=array;
        } else {
            c.srcMemoryType=CU_MEMORYTYPE_ARRAY; c.srcArray=array;
            c.dstMemoryType=CU_MEMORYTYPE_DEVICE; c.dstDevice=linear; c.dstPitch=width*pixel;
        }
        c.WidthInBytes=width*pixel; c.Height=height;
        CU(cuMemcpy2DAsync(&c,stream));
    }
    void destroy() {
        if (surf) cuSurfObjectDestroy(surf);
        if (tex) cuTexObjectDestroy(tex);
        if (array) cuArrayDestroy(array);
        surf=0; tex=0; array=nullptr;
    }
};
struct Dlss {
    HMODULE dll{};
    int (*init)(void*,void*,const wchar_t*,const wchar_t*){};
    int (*optimal)(unsigned,unsigned,int,unsigned*,unsigned*,unsigned*,unsigned*,unsigned*,unsigned*){};
    int (*create)(unsigned,unsigned,unsigned,unsigned,int){};
    int (*evaluate)(const NgxbInputs*){};
    void (*release)(){};
    void (*shutdown)(){};
    const char* (*message)(){};
    bool tried{}, ready{}, active{}, reset{true};
    int quality{-1}, outW{}, outH{}, renderW{}, renderH{}, minW{}, minH{}, maxW{}, maxH{};
    std::string status{"DLSS not requested"};
    TexArray color, diffuse, specular, normals, depth, motion, output;
};
// Row-major, row-vector (D3D style) matrices from the camera block.
static void cameraMatrices(const CameraBlock& c, float* view, float* clip) {
    const float f[3]={c[3],c[4],c[5]}, r[3]={c[6],c[7],c[8]}, u[3]={c[9],c[10],c[11]};
    const auto d=[&](const float* a) { return a[0]*c[0]+a[1]*c[1]+a[2]*c[2]; };
    const float m[16]={r[0],u[0],f[0],0, r[1],u[1],f[1],0, r[2],u[2],f[2],0, -d(r),-d(u),-d(f),1};
    const float t=c[12], a=c[13], zn=.05f, zf=1000.f;
    const float q[16]={1/(a*t),0,0,0, 0,1/t,0,0, 0,0,zf/(zf-zn),1, 0,0,-zn*zf/(zf-zn),0};
    std::copy(m,m+16,view);
    std::copy(q,q+16,clip);
}
// tests: SPECTRALGI_FOLIAGE=0 makes light rays test every leaf face again (scene.cuh foliageTested)
// tests: SPECTRALGI_LEAF=0 drops the leaf orientation of foliage texels (scene.cuh unpack, Bsdf::leaf)
static int leafOff() { static const int off=std::getenv("SPECTRALGI_LEAF") && std::getenv("SPECTRALGI_LEAF")[0]=='0' ? 1 : 0; return off; }
static int serOff() { static const int off=std::getenv("SPECTRALGI_SER") && std::getenv("SPECTRALGI_SER")[0]=='0' ? 1 : 0; return off; }
static int foliageOff() { static const int off=std::getenv("SPECTRALGI_FOLIAGE") && std::getenv("SPECTRALGI_FOLIAGE")[0]=='0' ? 1 : 0; return off; }
static float halton(unsigned i, unsigned base) {
    float f=1, r=0;
    for (; i; i/=base) { f/=base; r+=f*(i%base); }
    return r;
}
static void optixLog(unsigned level, const char* tag, const char* message, void*);

// SPECTRALGI_PROFILE=1: per-stage GPU times (events on the render stream), averaged over 120
// frames and printed to stderr. Synchronizes every frame, so only for measurements.
struct StageProfiler {
    bool on=GetEnvironmentVariableA("SPECTRALGI_PROFILE",nullptr,0)>0;
    std::array<CUevent,16> events{};
    std::array<const char*,16> names{};
    std::array<double,16> sum{};
    int count{}, frames{};
    void mark(CUstream stream,const char* name) {
        if (!on || count>=int(events.size())) return;
        if (!events[count]) CU(cuEventCreate(&events[count],CU_EVENT_DEFAULT));
        names[count]=name;
        CU(cuEventRecord(events[count++],stream));
    }
    void finish() {
        if (!on || count<2) { count=0; return; }
        CU(cuEventSynchronize(events[count-1]));
        for (int i=1;i<count;++i) { float ms=0; cuEventElapsedTime(&ms,events[i-1],events[i]); sum[i]+=ms; }
        if (++frames==120) {
            std::fprintf(stderr,"[SpectralGI] stage ms:");
            for (int i=1;i<count;++i) std::fprintf(stderr," %s %.3f",names[i],sum[i]/frames);
            std::fprintf(stderr,"\n");
            sum.fill(0); frames=0;
        }
        count=0;
    }
    ~StageProfiler() { for (auto e : events) if (e) cuEventDestroy(e); }
};

class Renderer {
public:
    Device gpu; // Must outlive every allocation and timer.
    void initialize(const char* ptx, std::size_t bytes);
    void setAtlas(int width, int height, const unsigned char* pixels);
    void updateAtlas(int x, int y, int width, int height, const unsigned char* pixels);
    void setSection(Key key, const Quad* quads, unsigned count);
    void setSectionPrevious(Key key, const float* positions, unsigned count);
    void remove(Key key);
    void reset();
    double render(GLuint pbo, int w, int h, const CameraBlock& camera, int flags, int bounces, int photonGrid);
    void setHdri(int w, int h, const float* rgb);
    // The normalised HDRI as the device uses it (snapshots carry it, so offline renders see the same sky).
    void setHdriNormalized(int w, int h, const F4* image);
    const std::vector<F4>& hdriImage(int& w, int& h) const { w=hdriWidth; h=hdriHeight; return hdriHost; }
    // Atlas rows per unit v: the block atlas height when entity textures are appended below it (0 = whole atlas).
    void setAtlasRows(int rows) { atlasUvRows=std::max(0,rows); lightsDirty=true; }
    // Medium around a point of the offline scene (keyframed cinema cameras; see mediumAt in offline.cuh).
    unsigned mediumAt(float x, float y, float z);
    void setPbr(int w, int h, const unsigned char* spec, const unsigned char* normal);
    float exposure() { collectReadbacks(); return previous[27]>0 ? previous[27] : exposureCache[0]; }
    // Display units per radiance unit for this frame (manual exposure, else the last read-back adapted one): the scale
    // of the DLSS pre-exposure and of the radiance cache's training units (same value within a frame).
    float displayScale(const CameraBlock& camera) const {
        const float e=camera[27]>0 ? camera[27] : (exposureCache[0]>0 ? exposureCache[0] : .83f);
        return std::clamp(e,1e-4f,1e8f);
    }
    // DLSS keeps its own history (the classic resolve does not run): -1 = not applicable.
    float historyLength() { collectReadbacks(); return lastDlss ? -1.f : exposureCache[2]; }
    int lightCount() const { return emitterCount; }
    void readback(void* out, size_t capacity, bool depth=false);
    void readLinear(void* out, size_t capacity);
    void releasePbo(GLuint pbo);
    // Java keeps the camera within ~1.5k blocks of a 1024-aligned origin and sends positions relative to it.
    void setOrigin(double x, double z);
    // Configures DLSS Ray Reconstruction for an output size (outW=0 disables it). Returns the
    // render size to use, or false (OptiX denoiser fallback) with a reason in dlssStatus().
    bool configureDlss(int outW, int outH, int quality, int* sizes);   // sizes: optimal w,h, min w,h, max w,h
    const std::string& dlssStatus() const { return dlss.status; }
    bool dlssActive() const { return dlss.active; }
    // Neural radiance cache training kernels (nrc.ptx, plain CUDA).
    void loadNrc(const char* ptx);
    // ---- offline renderer (a second instance holds the snapshot scene; integrators in offline.cuh)
    bool allEmitters{};                     // light table over every emitter, global power CDF, hash
    std::vector<Emitter> emitterHost;
    void initializeOffline();
    void prepareOffline(int w,int h,const OfflineParams& settings,const CameraBlock& camera,const CameraBlock& prev,bool reset);
    double renderOffline(int samples,int tileX,int tileY,int tileW,int tileH);
    void readOverflow(unsigned* out);
    void aovPass(bool setup);
    int offlinePasses() const { return int(offline.pass); }
    int offlineIteration() const { return bidirIterations; }
    void resumeOffline(const float* sum,const float* sumSq,const float* albedo,const float* normal,int pass,int iteration);
    std::string adaptiveSummary() const;
    void setAdaptiveWarm(int warm) { adaptiveWarm=warm; }
    void readOffline(float* sum,float* sumSq,float* albedo,float* normal,float* motion);
    // Ray Reconstruction post-process of cinema frames: the next prepareOffline shifts the film by (sx, sy) pixels (the
    // frame's jitter - .5) and, with guides, sums the specular albedo + roughness AOV (read with readSpecular).
    float filmShift[2]{}; bool rrGuides{};
    Buffer oSpecular;
    void setFilm(float sx,float sy,bool guides) { filmShift[0]=sx; filmShift[1]=sy; rrGuides=guides; }
    void readSpecular(float* out);
    // DLSS Ray Reconstruction on host frames (NGX row order: top row first): colour rgba (pre-exposed), diffuse /
    // specular albedo rgba, normal + roughness rgba (world), linear view depth, motion (render pixels, to the previous
    // frame) -> output rgba (pre-exposed). Input size must be the mode's optimal render size for the output size.
    void rrDenoise(int w,int h,int outW,int outH,int quality,const float* color,const float* diffuse,const float* specular,
                   const float* normals,const float* depth,const float* motion,float jitterX,float jitterY,const CameraBlock& camera,
                   float frameMs,float preExposure,bool reset,float* output);
    offline::CpuScene exportCpuScene();
    // Cinema: OptiX temporal denoiser on float RGB frames (flow from the motion AOV, previous denoised frame).
    void denoiseTemporal(int w,int h,const float* color,const float* albedo,const float* normal,const float* motion,
                         const float* previous,float* output,bool first);
    OptixDenoiser cinemaDenoiser{};
    int cinemaW{}, cinemaH{};
    // Cinema post: OptiX temporal denoiser with 2x upscaling (input w x h -> output 2w x 2h), its previous output kept here.
    void denoiseUpscale(int w,int h,const float* color,const float* albedo,const float* normal,const float* motion,float* output,bool first);
    OptixDenoiser upDenoiser{};
    int upW{}, upH{};
    Buffer uState, uScratch, uColor, uAlbedo, uNormal, uFlow, uAvg, uOut[2], uGuide[2];
    size_t uGuidePixel{};
    unsigned uFrame{};
    Buffer cState, cScratch, cColor, cAlbedo, cNormal, cFlow, cPrevious, cOutput, cGuide[2];
    size_t cGuidePixel{};
    unsigned cFrame{};
    void loadPost(const char* ptx) {
        CU(cuModuleLoadDataEx(&postModule,ptx,0,nullptr,nullptr));
        CU(cuModuleGetFunction(&postDisplay,postModule,"display"));
        CU(cuModuleGetFunction(&postExposure,postModule,"exposure"));
        CU(cuModuleGetFunction(&postBloomSource,postModule,"bloomSource"));
        CU(cuModuleGetFunction(&postBloomDown,postModule,"bloomDown"));
        CU(cuModuleGetFunction(&postBloomUp,postModule,"bloomUp"));
    }
    ~Renderer();
private:
    void* optixLibrary{};
    OptixDeviceContext optix{};
    OptixModule module{};
    std::array<OptixProgramGroup, ProgramCount> groups{};
    OptixPipeline pipeline{};
    std::array<OptixShaderBindingTable,Miss> tables{};
    Buffer sbtHeaders, launchParams, indices, vertices, scratch, instances, sectionTable, ias, emitterTable, atlas;
    Buffer sample, guides[2], histories[2], photons, standalone, compositeDepth;
    // Primary pass -> walk queue -> finish pass (the walk does not carry the primary pass's state).
    Buffer startQueue, startCounter, accum, accumDiffuse, pixelInfo;
    // ReSTIR DI (flag 256): temporal reservoirs, final reservoirs and primary surfaces (ping-pong), primary hits
    Buffer restirTemporal[2], restirFinal[2], restirGeom[2], restirNormal[2], restirHit;
    bool restirPrevOk{};        // last frame wrote final reservoirs for the current emitter table and size
    bool restirSpatial{};       // spatial reuse pass on (SPECTRALGI_RESTIR_MODE bit 16; off by default)
    // ReSTIR GI (flag 512): the walk's candidates, reservoirs (ping-pong), throughput up to the primary vertex
    Buffer giCandidate, giReservoir[2], giThroughput;
    bool giPrevOk{};            // last frame wrote GI reservoirs at this size with the same bounce count
    int giBounces{-1};
    CUevent ngxDone{};          // DLSS evaluation complete (recorded on the legacy stream, waited on by ours)
    CUevent ngxInputs{};        // DLSS inputs written (recorded on our stream, waited on by the legacy stream)
    Buffer env, envCdf, histogram, exposureState, hdri, lightCells, specAtlas, normalAtlas;
    Buffer lighting, reflectance, lightingHistories[2], resolved;
    Dlss dlss;
    StageProfiler profile;
    CUmodule nrcModule{};
    // Display / exposure CUDA kernels (post.ptx); the OptiX raygen versions are the fallback.
    CUmodule postModule{};
    CUfunction postDisplay{}, postExposure{}, postBloomSource{}, postBloomDown{}, postBloomUp{};
    void runDisplay(const Params& p,int outW,int outH,bool dlssPath);
    // Light look: bloom pyramid levels and their coarse-to-fine sums (half display size down).
    Buffer bloomLevel[LOOK_LEVELS], bloomSum[LOOK_LEVELS];   // float4 texels (aligned loads; w unused)
    Buffer displayHistory;
    unsigned turnFrames{};
    Buffer bloomFlag;                                        // != 0: some pixel above the bloom threshold this frame
    CUfunction nrcTrain{}, nrcAdam{}, nrcInfer{};
    Buffer nrcParams, nrcGrads, nrcMoment, nrcVariance, nrcRecords, nrcCount, nrcQueries, nrcQueryCount, nrcValid;
    int nrcSteps{};
    bool nrcResetPending{};
    void initNrc();
    bool lastDlss{};
    std::chrono::steady_clock::time_point lastFrameClock{};
    std::array<float,12> envKey{};
    bool envBaked{}, sceneChanged{}, terrainChanged{};
    int recentChange{};
    int hdriWidth{}, hdriHeight{}, pbrWidth{}, pbrHeight{};
    std::vector<F4> hdriHost;        // host copy of the normalised HDRI (snapshots, CPU workers)
    int atlasUvRows{};
    unsigned startDemand{};          // walk starts the previous frame asked for (read back with the exposure)
    Buffer bNow, bInst, bInst2, bProbe;
    // Asynchronous GPU->CPU copies: a slot is read only after its event completed, and never
    // overwritten while its copy may still be in flight.
    struct Readback { float* host{}; CUevent done{}; uint64_t frame{}; bool pending{}; };
    Readback exposureSlots[2];
    float exposureCache[3]{};
    uint64_t exposureCacheFrame{};
    uint64_t linearFrame=~0ull;      // Frame whose linear image is in `resolved` (classic path only).
    void collectReadbacks();
    int lightOrigin[3]{};
    bool lightGridDirty{true};
    float lightRangeUsed{-1};             // lightRange of the current table (a change rebuilds it)
    int staticFrames{};
    OptixDenoiser denoiser{};
    Buffer denoiseState, denoiseScratch, albedo, motion, flow, normalGuide, denoised[2], internalGuide[2];
    int denoiseWidth{}, denoiseHeight{}, prevWidth{}, prevHeight{};
    size_t guidePixelBytes{};
    bool temporalDenoiser{}, denoiseValid{};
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
    int outputWidth{}, outputHeight{};   // Size of the last frame's 8-bit output (display size with DLSS).
    Key nearLightCell{};
    CameraBlock previous{};          // Camera relative to the floating origin (as sent by Java).
    double originX{}, originZ{};     // Floating origin (blocks): device coordinates are world - origin.
    OptixPipeline offlinePipeline{};
    // Offline module (offline.ptx): path tracing and the GPU bidirectional integrators.
    static constexpr int OfflinePrograms=20;
    enum OfflineProgram { OPath, OBdpt, OAccumulate, OVcmLight, OVcmCamera, OSppmCamera, OSppmGrid, OSppmPhoton, OSppmUpdate,
                          OMltBootstrap, OMltChain, OMltPublish, OMediumAt, OGuideBuild, OTilePT, OTileBidir, OTileStats, OTileFold,
                          OReconFold, OTilePTRecon };
    Buffer bReconImage, bReconOwn;      // wavelength reconnection: splats and own estimates of path-traced pixels
    Buffer bReconStats;                 // its diagnostics counters (SPECTRALGI_RECON_STATS)
    Buffer bReconTile, bReconTileCount; // per tile: runs the reconnection / reconnected samples while deciding that
    unsigned reconStatsIter=0;
    // Adaptive integrator (mode 7): guide tables, sun-disc histogram, candidate statistics and the schedule state.
    Buffer gKeys, gAccC, gAccL, gAccP, gProbC, gProbL, gAlphaC, gAlphaL, gImp, gDiscAcc, gDiscProb, gCand, gTileMom, gPhot,
           gTileMode, gTileK, gTileList, gTileStats, gTileRel, gPtScratch, bCausticHead, bCausticNext, bCausticCount, bCausticMedium, bCausticMediumCount, bMediumHead,
           bCausticHead2, bCausticNext2;
    unsigned lastCausticPhotons=0;   // pure caustic photons stored by the last light pass (Adaptive)
    // Tile-local Adaptive state (offline mode 7): per 16x16 tile the decided mode (0 PT, 1 bidirectional) and the
    // path-tracing samples per pixel; costs per sample from timed launches.
    struct AdaptiveState {
        bool ready=false;
        int start=0;                 // global iteration this run (or resumed run) started at: the schedule is relative
        int tilesX=0, tilesY=0, imageIterations=0, nextBuild=1, vcmIterations=0, decisions=0, forced=-1, parity=0;
        double cPT=0, cBD=0;         // ms per path-traced CAMERA sample, per bidirectional pixel (light pass included), EMA
        double cOverhead=0;          // ms per iteration outside the GPU launches (host, queue, readbacks), EMA
        double lastStartMs=0;        // wall clock of the previous iteration's start (overhead measurement)
        double msGpu=0;              // GPU time of the previous iteration
        std::vector<double> ptIters, ptInvK;   // per tile: PT iterations in its statistics and their sum of 1/k
        bool caustics=false;         // PT tiles merge pure caustic photons (consistent setting) ...
        int causticEmpty=0;          // ... until 8 light passes in a row stored none (re-checked every 64 iterations)
        double causticPhotons=0;     // mean pure caustic photons per light pass (summary)
        double cCausticPath=0;       // ms per light path of a caustic-only light pass (EMA)
        double msFullPass=0;         // ms of a full (bidirectional) light pass (EMA), paths in fullPaths
        int fullPaths=0;
        double cBDcam=0;             // ms per bidirectional pixel, camera pass only (EMA)
        int nextMeasure=28, period=8;  // next measuring iteration (relative); image iterations between them (8..64)
        bool warm=false;               // started from the previous frame's state (cinema, offlineWarmAdaptive 1)
        float discAlpha=1.f;           // uniform share of the sun-disc mixture (1 = no disc table yet)
        // time accounting for the summary (render.txt): GPU ms of light passes, PT and bidirectional launches, the rest
        // of the GPU work, host overhead; image and measuring iterations separately
        double sumLight=0, sumPT=0, sumBD=0, sumGpu=0, sumMeasureGpu=0, sumOverhead=0, sumRecon=0; int timedImage=0, timedMeasure=0;
        // light paths per pass (0: one per merging pixel, the start), chosen jointly with the tiles (adaptiveDecide);
        // mean of 65536 / N over the path-traced iterations the statistics hold (their photon variance ~ 1 / N)
        int lightPaths=0; double invNSum=0; int invNCount=0;
        // camera-chain wavelength reconnection: the job's setting, path-traced samples counted with it, the share of them
        // that reconnected (checked once after 4 per pixel) and whether it was switched off for the rest of the job
        int reconSetting=-1; double reconPT=0, reconShare=-1; bool reconOff=false, reconCounting=false;
        // ... and per tile (decided at the same time): 1 = its path-traced pixels run the reconnection (empty: all do)
        std::vector<unsigned char> reconTile; std::vector<double> reconTileSamples; int reconTiles=0; bool listsDirty=false;
        std::vector<unsigned char> mode, k, lastMode, lastK;
        std::string log;
    } adaptive;
    void adaptiveIteration();
    void adaptiveDecide();
    bool useWaterBeam() const {
        const bool water=offline.cameraMedium?(offline.cameraMedium&255u)==3u:offlineCamera[19]>.5f;
        return water && offline.volumes && !(offline.ptcOff&(1|8|16));
    }
    size_t adaptiveLightFloor(size_t pixels, bool caustics) const;
    int adaptiveWarm=0;                // next offline job: 0 cold, 1 continue guides + tile decisions (no measuring), 2 guides only
    void launchOffline3(OfflineProgram program,unsigned w,unsigned h,unsigned d);    void vcmPass(float radius,int lightPaths,bool camera=true);
    OptixModule offlineModule{};
    OptixProgramGroup offlineGroups[OfflinePrograms+2]{};
    OptixShaderBindingTable offlineTables[OfflinePrograms]{};
    Buffer offlineRecord, offlineBlock, rgbTable, emitterCdf, emitterHash, oSum, oSumSq, oAlbedo, oNormal, oMotion;
    Buffer bScratch, bOverflow, bImage, bVertices, bCount, bPathHead, bPathNext, bGridHead, bGridNext, bVisible, bDirect, bTau, bPhi, bStats, bRmax,
           bMltF, bMltX, bMltMod, bMltBackup, bMltBackupMod, bMltCur, bMltFc, bMltIter, bMltLast, bMltRng, bMltSeed;
    int bidirIterations{}; bool mltReady{}; double mltTotal{}, mltBootSum{}, mltBootSq{}; int mltBootCount{};
    Buffer bMltLarge;
    void launchOffline(OfflineProgram program,unsigned w,unsigned h);
    void bidirIteration();
    // Launch block shared by every offline program (and the env / light-grid bakes of prepareOffline).
    Params offlineLaunch(int w,int h,const CameraBlock& camera) const;
    void fillShared(Params& p) const;
    OfflineParams offline{};
    int offlineW{}, offlineH{};
    CameraBlock offlineCamera{};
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
    void selectLights(const CameraBlock& camera);
    void invalidate(Key key);
    F4 emitterRadiance(const LocalEmitter& e) const;
    void launch(Program program, unsigned w, unsigned h);
    void sizeFrame(int w, int h, bool classic);
    void prepareDenoiser();
    void denoise(const Buffer& color, unsigned next, bool temporal);
};

static void optixLog(unsigned level, const char* tag, const char* message, void*) {
    // Warnings/errors reach the normal launcher log, including driver-side failures.
    static const unsigned verbose = []{ char v[8]{}; return GetEnvironmentVariableA("SPECTRALGI_OPTIX_LOG",v,sizeof(v))>0 ? unsigned(std::atoi(v)) : 2u; }();
    if (level <= verbose) std::fprintf(stderr, "[SpectralGI/OptiX %s] %s\n", tag, message);
}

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
                                const char* ptx, size_t bytes, char* log, size_t* logSize, OptixModule* module) {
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
    const unsigned threads = std::max(1u, std::min(32u, std::thread::hardware_concurrency()));
    std::vector<std::thread> pool;
    for (unsigned k = 0; k < threads; ++k) pool.emplace_back(worker);
    for (auto& t : pool) t.join();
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

void Renderer::initialize(const char* ptx, std::size_t bytes) {
    OX(optixInitWithHandle(&optixLibrary));
    ++optixUsers;                       // the offline instance shares the process-wide OptiX entry points
    OptixDeviceContextOptions options{};
    options.logCallbackFunction = optixLog;
    // SPECTRALGI_OPTIX_LOG=4 prints compile statistics (registers, spills, stack) per program.
    { char v[8]{}; options.logCallbackLevel = GetEnvironmentVariableA("SPECTRALGI_OPTIX_LOG",v,sizeof(v))>0 ? unsigned(std::atoi(v)) : 2u; }
    OX(optixDeviceContextCreate(gpu.context, &options, &optix));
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
    char log[8192]{};
    size_t logSize = sizeof(log);
    auto result = createModule(optix, &compiler, &stages, ptx, bytes, log, &logSize, &module);
    log[sizeof(log)-1] = 0;
    if (options.logCallbackLevel>=4 && log[0]) std::fprintf(stderr,"[SpectralGI/OptiX module] %s\n",log);
    checkOptix(result, "optixModuleCreate", log);
    std::array<OptixProgramGroupDesc, ProgramCount> desc{};
    const char* rays[] = {"__raygen__photons", "__raygen__camera", "__raygen__resolve", "__raygen__display",
                          "__raygen__envBake", "__raygen__envRows", "__raygen__envMarginal", "__raygen__exposure",
                          "__raygen__lightGrid", "__raygen__walk", "__raygen__finish", "__raygen__restir", "__raygen__restirGi",
                          "__raygen__walkGi"};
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
    if (options.logCallbackLevel>=4) for (int i=0; i<Miss; ++i) logLiveState(groups[i], pipeline, rays[i]);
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
    if (gpu.stream) cuStreamSynchronize(gpu.stream);
    if (nrcModule) cuModuleUnload(nrcModule);
    if (postModule) cuModuleUnload(postModule);
    for (TexArray* a : {&dlss.color,&dlss.diffuse,&dlss.specular,&dlss.normals,&dlss.depth,&dlss.motion,&dlss.output}) a->destroy();
    if (dlss.ready && dlss.shutdown) dlss.shutdown();
    if (dlss.dll) FreeLibrary(dlss.dll);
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
    if (offlinePipeline) optixPipelineDestroy(offlinePipeline);
    for (auto g : offlineGroups) if (g) optixProgramGroupDestroy(g);
    if (offlineModule) optixModuleDestroy(offlineModule);
    if (pipeline) optixPipelineDestroy(pipeline);
    for (auto group : groups) if (group) optixProgramGroupDestroy(group);
    if (module) optixModuleDestroy(module);
    if (optix) optixDeviceContextDestroy(optix);
    if (optixLibrary && --optixUsers==0) optixUninitWithHandle(optixLibrary);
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

// A rectangle of the atlas replaced in place: the next frame of an animated sprite (lava, fire, kelp, sea lanterns),
// uploaded as vanilla uploads it into its own atlas texture. Texel colours only: the emitter table (sampling
// probabilities; the radiance is read per texel) and the temporal history stay.
void Renderer::updateAtlas(int x, int y, int w, int h, const unsigned char* pixels) {
    if (cpuAtlas.empty() || w <= 0 || h <= 0 || x < 0 || y < 0 || x > atlasWidth - w || y > atlasHeight - h) return;
    const size_t row = size_t(w) * 4, bytes = row * size_t(h);
    for (int r = 0; r < h; ++r) std::memcpy(cpuAtlas.data() + 4 * (size_t(y + r) * atlasWidth + x), pixels + row * r, row);
    auto t = transfer(bytes);
    std::memcpy(t.data(), pixels, bytes);
    CUDA_MEMCPY2D c{};
    c.srcMemoryType = CU_MEMORYTYPE_HOST; c.srcHost = t.data(); c.srcPitch = row;
    c.dstMemoryType = CU_MEMORYTYPE_DEVICE; c.dstDevice = atlas.get(); c.dstPitch = size_t(atlasWidth) * 4;
    c.dstXInBytes = size_t(x) * 4; c.dstY = size_t(y); c.WidthInBytes = row; c.Height = size_t(h);
    CU(cuMemcpy2DAsync(&c, t.slot.stream));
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

static void gatherEmitter(Section& section, const Key& key, const Quad& q, unsigned index, unsigned& seen, bool everyFace) {
    const auto a = areaVector(q.v[0], q.v[1], q.v[2]);
    const auto b = areaVector(q.v[0], q.v[2], q.v[3]);
    const float nx=a.x+b.x, ny=a.y+b.y, nz=a.z+b.z;
    const float length=std::sqrt(nx*nx + ny*ny + nz*nz);
    if (length < 1e-6f) return;
    // Deterministic bounded reservoir for sections filled with emissive blocks (real time only: the offline instance
    // keeps every face, otherwise lamps outside the subset could never start a light path or photon).
    const unsigned limit = everyFace ? 0xffffffffu : 1024u;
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
    // Block faces are rectangles: corner v0 with edges toward v1 and v3 keeps the
    // winding (front normal) of the vanilla quad.
    const double ox=key[0]*16.0, oy=keyY(key)*16.0, oz=key[2]*16.0;
    // Sampled as the two traced triangles (fluids such as lava are not parallelograms).
    const float first=0.5f*std::sqrt(a.x*a.x+a.y*a.y+a.z*a.z), second=0.5f*std::sqrt(b.x*b.x+b.y*b.y+b.z*b.z);
    if (first+second < 1e-7f) return;
    e.corner={q.v[0].x, q.v[0].y, q.v[0].z, first+second};   // section-local; rebased in selectLights
    entry.key = key;
    e.diag={q.v[2].x-q.v[0].x, q.v[2].y-q.v[0].y, q.v[2].z-q.v[0].z, first/(first+second)};
    e.uv2={q.v[2].u-q.v[0].u, q.v[2].v-q.v[0].v, 0, 0};
    e.edgeU={q.v[1].x-q.v[0].x, q.v[1].y-q.v[0].y, q.v[1].z-q.v[0].z, q.v[0].u};
    e.edgeV={q.v[3].x-q.v[0].x, q.v[3].y-q.v[0].y, q.v[3].z-q.v[0].z, q.v[0].v};
    e.uv={q.v[1].u-q.v[0].u, q.v[1].v-q.v[0].v, q.v[3].u-q.v[0].u, q.v[3].v-q.v[0].v};
    const unsigned scaleBits=(q.material>>8)&255u;
    float tintBits;
    std::memcpy(&tintBits, &q.v[0].rgba, sizeof(float));
    e.info={scaleBits ? scaleBits*0.25f : 5.0f, ((q.material>>16)&1u) ? 1.0f : 0.0f, tintBits, 0};
    entry.material = q.material;
    entry.quad = index;
    // Medium outside the face, written by the mod into the four vertex alpha bytes (EmitterMedia.java): all 0 = air,
    // kind 3 + the three colour bytes of the water's material word = that water; anything else (vanilla 255) unknown.
    {
        const unsigned a0=q.v[0].rgba>>24, a1=q.v[1].rgba>>24, a2=q.v[2].rgba>>24, a3=q.v[3].rgba>>24;
        if (a0==0 && a1==0 && a2==0 && a3==0) entry.outside=0u;
        else if (a0==3) entry.outside=3u|(a1<<8)|(a2<<16)|(a3<<24);
        else entry.outside=0xffffffffu;
    }
    entry.cx=ox; entry.cy=oy; entry.cz=oz;
    entry.minU=entry.maxU=q.v[0].u;
    entry.minV=entry.maxV=q.v[0].v;
    for (const auto& v : q.v) {
        entry.cx+=0.25f*v.x; entry.cy+=0.25f*v.y; entry.cz+=0.25f*v.z;
        entry.minU=std::min(entry.minU, v.u); entry.maxU=std::max(entry.maxU, v.u);
        entry.minV=std::min(entry.minV, v.v); entry.maxV=std::max(entry.maxV, v.v);
    }
    if (slot == section.lights.size()) section.lights.push_back(entry);
    else section.lights[slot] = entry;
}

void Renderer::setSection(Key key, const Quad* data, unsigned count) {
    if (!count) { remove(key); return; }
    const size_t quadBytes = sizeof(Quad)*count;
    // Vanilla often rebuilds a section without changing it: an identical upload changes nothing
    // (no transfer, no GAS build, no IAS/light-table/reference invalidation).
    uint64_t hash = 1469598103934665603ull ^ count;
    for (size_t i=0;i<quadBytes;++i) hash=(hash^reinterpret_cast<const unsigned char*>(data)[i])*1099511628211ull;
    const auto old = sections.find(key);
    if (old != sections.end() && old->second.hash == hash) return;
    ensureIndices(count);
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
            if (material == 4 || (material == 5 && ((quad.material >> 16) & 1u))) flags = OPTIX_GEOMETRY_FLAG_NONE;
            if (material == 5) gatherEmitter(next, key, quad, q, emitterFaces, allEmitters);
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
    // A changed resident section near the camera (an edit, not vanilla's lazy first build or an
    // identical rebuild) caps the classic history for a few frames so its lighting settles.
    next.hash = hash;
    next.count = count;
    if (old != sections.end()) {
        float squared = 0;
        for (int axis=0; axis<3; ++axis) {
            const double eye = previous[axis] + (axis==0 ? originX : axis==2 ? originZ : 0.0);
            const double k = axis==1 ? keyY(key) : key[axis];
            const float d = float(std::max(0.0, std::abs(k*16.0 + 8.0 - eye) - 8.0));
            squared += d*d;
        }
        if (squared <= 48.0f*48.0f) recentChange = 8;
    }
    if (allEmitters) next.host.assign(data, data + count);      // offline: the CPU workers trace the same quads
    sections.insert_or_assign(key, std::move(next));
    invalidate(key);
}

// Where the corners of a traced entity section's quads were one frame ago (section-local, 12 floats per quad in the
// order of the quads just uploaded): the motion of entity pixels (pathtrace.cu previousPoint). Stored relative to
// the floating origin, like the rays.
void Renderer::setSectionPrevious(Key key, const float* positions, unsigned count) {
    const auto found = sections.find(key);
    if (found == sections.end()) return;
    Section& section = found->second;
    section.previousQuads = 0;
    if (!positions || !count || count != section.count) return;
    const size_t floats = size_t(count)*12;
    section.previous.reserve(gpu, floats*sizeof(float));
    auto stage = transfer(floats*sizeof(float));
    const float offset[3] = {float(key[0]*16.0-originX), keyY(key)*16.0f, float(key[2]*16.0-originZ)};
    auto* out = reinterpret_cast<float*>(stage.data());
    for (size_t i=0; i<floats; ++i) out[i] = positions[i]+offset[i%3];
    stage.to(section.previous.get(), 0, floats*sizeof(float));
    section.previousQuads = count;
}

void Renderer::invalidate(Key key) {
    sceneDirty = true;
    lightsDirty = true;
    sceneChanged = true;
    // (the game's own entities are invisible to primary rays; traced ones change what the camera sees)
    if (keyY(key)==key[1] || tracedEntities(key)) terrainChanged=true;
    // Section uploads (edits, and vanilla building sections lazily as they come into view)
    // no longer touch the real-time history: per-pixel depth/normal validation rejects
    // changed geometry, and changed lighting settles within the history cap.
}
void Renderer::remove(Key key) {
    if (sections.erase(key)) invalidate(key);
}
void Renderer::setOrigin(double x, double z) {
    if (x==originX && z==originZ) return;
    originX=x; originZ=z;
    // Every device position changes: transforms, lights, history and the cache's spatial encoding.
    sceneDirty=true; lightsDirty=true; historyValid=false; nrcResetPending=true;
}
void Renderer::reset() {
    sections.clear();
    nrcResetPending=true;             // a new world: the cache must not reuse the old one's light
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
    for (auto& [key, section] : sections) {
        OptixInstance i{};
        i.transform[0]=1; i.transform[5]=1; i.transform[10]=1;
        i.transform[3]=float(key[0]*16.0-originX);
        i.transform[7]=keyY(key)*16.0f;
        i.transform[11]=float(key[2]*16.0-originZ);
        i.instanceId = static_cast<unsigned>(pointers.size());
        section.instance = i.instanceId;
        // entity sections: secondary rays only (scene.cuh VIS_SECONDARY; offline rays use mask 255), unless traced
        i.visibilityMask=keyY(key)!=key[1] && !tracedEntities(key) ? 2u : 255u;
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

// Average emitted radiance over the whole face, matching what camera paths see on
// a hit: linear(texel) * scale * mask, with transparent cutout texels emitting nothing.
F4 Renderer::emitterRadiance(const LocalEmitter& e) const {
    // Used only for light-selection power; the device evaluates radiance per texel.
    const auto linear=[](float x) { return x*(x*(x*.305306f+.682171f)+.0125229f); };
    const unsigned m=e.material;
    const float scale=((m>>8)&255u) ? ((m>>8)&255u)*0.25f : 5.0f;
    const bool masked=(m>>16)&1u;
    float r=0,g=0,b=0;
    constexpr int n=6;
    const int rows=atlasUvRows>0 ? atlasUvRows : atlasHeight;   // the same texel lookup as atlasIndex()
    for (int j=0;j<n;++j) for (int i=0;i<n;++i) {
        float u=e.minU+(i+0.5f)/n*(e.maxU-e.minU);
        float v=e.minV+(j+0.5f)/n*(e.maxV-e.minV);
        int x=std::clamp(int(u*atlasWidth),0,atlasWidth-1);
        int y=std::clamp(int(v*rows),0,atlasHeight-1);
        const auto* p=cpuAtlas.data()+4*(size_t(y)*atlasWidth+x);
        float sr=p[0]/255.0f, sg=p[1]/255.0f, sb=p[2]/255.0f;
        float w=p[3] >= 96 ? 1.0f : 0.0f;
        if (masked) {
            float t=std::clamp((std::max({sr,sg,sb})-.55f)/.3f,0.0f,1.0f);
            w*=t*t*(3-2*t);
        }
        r+=w*linear(sr); g+=w*linear(sg); b+=w*linear(sb);
    }
    const float k=scale/(n*n);
    return {r*k, g*k, b*k, 0};
}
void Renderer::selectLights(const CameraBlock& camera) {
    Key cell{};
    for (int a=0;a<3;++a) cell[a]=int(std::floor(camera[a]/8));
    if (!lightsDirty && cell == nearLightCell && lightRange == lightRangeUsed) return;
    lightRangeUsed=lightRange;
    struct Candidate { float distance; const LocalEmitter* light; unsigned instance; };
    std::vector<Candidate> found;
    // Lamps of the whole traced region (lightRange from NativeBridge.tiers; 48 blocks at least and by default, light grid
    // level 1 at most): the far tier gets light sampling too (light grid level 1); the nearest maxEmitters are kept.
    const float range=std::clamp(lightRange,48.f,float(LIGHT_GRID/2*LIGHT_CELL*LIGHT_COARSE)-16.f);
    for (const auto& [key, section] : sections) {
        if (section.lights.empty()) continue;
        bool nearby = true;
        for (int a=0;a<3 && !allEmitters;++a) {
            const double eye=camera[a]+(a==0 ? originX : a==2 ? originZ : 0.0);   // world coordinates
            nearby &= std::abs((a==1 ? keyY(key) : key[a])*16.0+8.0-eye) < range+16.0;
        }
        if (!nearby) continue;
        for (const auto& l : section.lights) {
            const double x=l.cx-(camera[0]+originX), y=l.cy-camera[1], z=l.cz-(camera[2]+originZ);
            float squared=x*x+y*y+z*z;
            if (allEmitters || squared <= range*range) found.push_back({squared,&l,section.instance});
        }
    }
    // Emitters left out here are still found by BSDF sampling (MIS weight 1 there).
    if (!allEmitters && found.size() > maxEmitters) {
        std::nth_element(found.begin(),found.begin()+maxEmitters,found.end(),
                         [](const Candidate& a, const Candidate& b) { return a.distance < b.distance; });
        found.resize(maxEmitters);
    }
    std::vector<Emitter> list;
    list.reserve(found.size());
    for (const auto& c : found) {
        auto e=c.light->surface;
        e.corner.x=float(c.light->key[0]*16.0-originX+e.corner.x);
        e.corner.y=float(keyY(c.light->key)*16.0+e.corner.y);
        e.corner.z=float(c.light->key[2]*16.0-originZ+e.corner.z);
        const F4 r=emitterRadiance(*c.light);
        e.info.w=(.2126f*r.x+.7152f*r.y+.0722f*r.z)*e.corner.w;
        float instance, quad, outside;
        std::memcpy(&instance, &c.instance, sizeof(float));
        std::memcpy(&quad, &c.light->quad, sizeof(float));
        std::memcpy(&outside, &c.light->outside, sizeof(float));       // medium a light path starts in (bdpt.cuh)
        e.ident={instance, quad, outside, 0};
        list.push_back(e);
    }
    for (int a=0;a<3;++a) lightOrigin[a]=int(std::floor(camera[a]/LIGHT_CELL))-LIGHT_GRID/2;
    lightGridDirty=true;
    upload(emitterTable,list.data(),list.size()*sizeof(Emitter));
    if (allEmitters) {
        // Global light distribution: 95% by power + 5% uniform, so a dim face keeps a probability float can hold,
        // and (instance, quad) -> index. The float CDF is made strictly increasing (at least one ulp per face):
        // a face whose share rounds away would have probability 0 while light paths still need to start on it.
        std::vector<float> cdf(list.size());
        double total=0;
        for (const Emitter& e : list) total+=std::max(0.f,e.info.w);
        const double n=double(list.size());
        double acc=0;
        for (size_t i=0;i<list.size();++i) {
            acc+=(total>0 ? .95*std::max(0.f,list[i].info.w)/total+.05/n : 1.0/n);
            cdf[i]=float(acc);
            if (i>0 && !(cdf[i]>cdf[i-1])) cdf[i]=std::nextafter(cdf[i-1],2.f);
        }
        if (!cdf.empty()) {
            cdf.back()=1.f;
            for (size_t i=cdf.size()-1;i-->0;) if (!(cdf[i]<cdf[i+1])) cdf[i]=std::nextafter(cdf[i+1],-1.f);
            upload(emitterCdf,cdf.data(),cdf.size()*sizeof(float));
        }
        unsigned size=1; while (size<2*list.size()+2) size<<=1;
        // slots of (instance + 1, quad, index + 1): the full instance and quad ids (a packed key aliased after 4096 instances)
        std::vector<unsigned> table(3*size,0u);
        for (size_t i=0;i<list.size();++i) {
            unsigned inst, quad; std::memcpy(&inst,&list[i].ident.x,4); std::memcpy(&quad,&list[i].ident.y,4);
            unsigned x=inst*0x9e3779b9u^quad; x^=x>>16; x*=0x7feb352dU; x^=x>>15; x*=0x846ca68bU; x^=x>>16;
            unsigned slot=x&(size-1);
            while (table[3*slot]) slot=(slot+1)&(size-1);
            table[3*slot]=inst+1u; table[3*slot+1]=quad; table[3*slot+2]=unsigned(i)+1u;
        }
        upload(emitterHash,table.data(),table.size()*sizeof(unsigned));
        offline.hashMask=size-1;
        emitterHost=list;
    }
    emitterCount=static_cast<int>(list.size());
    nearLightCell=cell;
    lightsDirty=false;
    restirPrevOk=false;          // ReSTIR reservoirs name emitters by their index in this table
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
    OX(optixLaunch(pipeline,gpu.stream,launchParams.get(),sizeof(Params),&tables[program],w,h,1));
}
// Linear RGB, top row = zenith. Normalized so the clamped upper hemisphere averages
// like the procedural noon sky; the HDRI's own sun is clamped because Minecraft's
// time-of-day sun provides direct light and shadows.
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
    pbrWidth=w; pbrHeight=h;
    historyValid=false;
}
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
    if (outW<=0 || outH<=0) { dlss.active=false; dlss.status="DLSS off"; return false; }
    if (!dlss.tried) {
        dlss.tried=true;
        HMODULE self{};
        wchar_t path[MAX_PATH]{};
        GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS|GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                           reinterpret_cast<LPCWSTR>(&optixLog),&self);
        GetModuleFileNameW(self,path,MAX_PATH);
        std::wstring folder(path);
        folder=folder.substr(0,folder.find_last_of(L"\\/"));
        dlss.dll=LoadLibraryW((folder+L"\\ngxbridge.dll").c_str());
        if (!dlss.dll) { dlss.status="ngxbridge.dll not found"; return false; }
        const auto get=[&](auto& fn,const char* name) {
            fn=reinterpret_cast<std::remove_reference_t<decltype(fn)>>(reinterpret_cast<void*>(GetProcAddress(dlss.dll,name)));
            return fn!=nullptr;
        };
        if (!(get(dlss.init,"ngxb_init") && get(dlss.optimal,"ngxb_optimal") && get(dlss.create,"ngxb_create") &&
              get(dlss.evaluate,"ngxb_evaluate") && get(dlss.release,"ngxb_release") && get(dlss.shutdown,"ngxb_shutdown") &&
              get(dlss.message,"ngxb_message"))) { dlss.status="ngxbridge.dll is incomplete"; return false; }
        const std::wstring logs=folder+L"\\ngx";
        CreateDirectoryW(logs.c_str(),nullptr);
        dlss.ready=dlss.init(gpu.context,gpu.stream,folder.c_str(),logs.c_str())!=0;
        dlss.status=dlss.message();
        if (!dlss.ready) return false;
    }
    if (!dlss.ready) return false;
    const auto report=[&] {
        const int v[6]={dlss.renderW,dlss.renderH,dlss.minW,dlss.minH,dlss.maxW,dlss.maxH};
        std::copy(v,v+6,sizes);
    };
    if (dlss.active && outW==dlss.outW && outH==dlss.outH && quality==dlss.quality) { report(); return true; }
    unsigned optW=0,optH=0,minW=0,minH=0,maxW=0,maxH=0;
    CU(cuStreamSynchronize(gpu.stream));
    dlss.active=false;
    if (!dlss.optimal(unsigned(outW),unsigned(outH),quality,&optW,&optH,&minW,&minH,&maxW,&maxH) || !optW || !optH) {
        dlss.status=dlss.message();
        return false;
    }
    // Ray Reconstruction accepts no smaller render size within a mode (Performance spans its optimum
    // up to native, Ultra Performance only its optimum), so frame-time control switches modes
    // (Java side) and every feature renders at its mode's optimum.
    minW=maxW=optW; minH=maxH=optH;
    const unsigned w=optW, h=optH;
    if (!dlss.create(w,h,unsigned(outW),unsigned(outH),quality)) { dlss.status=dlss.message(); return false; }
    const size_t pixels=size_t(w)*h;
    // Inputs are written by the camera pass through surfaces; NGX reads them as textures.
    dlss.color.create(w,h,4,true); dlss.diffuse.create(w,h,4,true); dlss.specular.create(w,h,4,true);
    dlss.normals.create(w,h,4,true); dlss.depth.create(w,h,1,true); dlss.motion.create(w,h,2,true);
    dlss.output.create(outW,outH,4,true);
    (void)pixels;
    dlss.active=true; dlss.reset=true;
    dlss.outW=outW; dlss.outH=outH; dlss.quality=quality; dlss.renderW=int(optW); dlss.renderH=int(optH);
    dlss.minW=int(minW); dlss.minH=int(minH); dlss.maxW=int(maxW); dlss.maxH=int(maxH);
    dlss.status="DLSS Ray Reconstruction "+std::to_string(optW)+"x"+std::to_string(optH)+" -> "+
                std::to_string(outW)+"x"+std::to_string(outH);
    report();
    return true;
}
double Renderer::render(GLuint pbo,int w,int h,const CameraBlock& camera,int flags,int bounces,int grid) {
    // Reuse the previous frame's timing fence before submitting another trace. Letting
    // three frames queue up delayed the budget signal and bunched GL presentation.
    static const int inFlight=std::getenv("SPECTRALGI_INFLIGHT")?
        std::clamp(std::atoi(std::getenv("SPECTRALGI_INFLIGHT")),1,3):1;
    Timer& timer=timers[rendered%inFlight];
    if (timer.submitted) {
        // Also bounds frames in flight. Never report an estimate derived from CPU submission time.
        CU(cuEventSynchronize(timer.end));
        float ms=0;
        CU(cuEventElapsedTime(&ms,timer.start,timer.end));
        lastMs=ms;
        timer.submitted=false;
    }
    CU(cuEventRecord(timer.start,gpu.stream));
    // DLSS replaces the OptiX denoiser in real-time frames at its configured render size.
    const bool useDlss=dlss.active && (flags&8) && !(flags&32) && w>=dlss.minW && h>=dlss.minH && w<=dlss.maxW && h<=dlss.maxH;
    sizeFrame(w,h,!useDlss);
    rebuildScene();
    selectLights(camera);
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
        standalone.reserve(gpu,2*outputBytes);
        out=standalone.get();
    }
    // The depth plane follows the colour image when the PBO has room for it (Java allocates 8 B/pixel).
    const bool depthPlane=!pbo || mapping.capacity>=2*outputBytes;
    lastStandalone=false;
    if (scene) {
        // Path depth and the radiance cache (128) only change how much light arrives, not where things are: the history
        // (and DLSS's) carries over and adapts (dispersion changes colours across edges: it still resets). Resetting it on every such change made the
        // Adaptive picture preset (which tunes the depth every few seconds) flicker and smear, worst at 3x upscaling.
        // The reference mode (32) accumulates one exact estimate: any change of settings starts it again.
        const bool exact=((flags|lastFlags)&32)!=0;
        if ((exact?(flags!=lastFlags || bounces!=lastBounces):((flags^lastFlags)&~128)!=0) || grid!=lastGrid || useDlss!=lastDlss) historyValid=false;
        lastDlss=useDlss;
        if (std::abs(camera[17]-previous[17])>0.15f || camera[19]!=previous[19]) historyValid=false;
        const unsigned next=unsigned(rendered&1), prev=1-next;
        Params p{};
        p.scene=scene;
        p.sections=sectionTable.as<const Quad* const>();
        p.entityInstance=~0u;
        for (const auto& [key, section] : sections) if (tracedEntities(key) && section.previousQuads) {
            p.entityPrevious=section.previous.as<const float>(); p.entityInstance=section.instance;
        }
        p.atlas=atlas.as<unsigned char>();
        p.atlasWidth=atlasWidth; p.atlasHeight=atlasHeight; p.atlasUvHeight=atlasUvRows;
        p.emitters=emitterTable.as<Emitter>(); p.emitterCount=emitterCount;
        p.lightCells=lightCells.as<LightSlot>();
        std::copy(lightOrigin,lightOrigin+3,p.lightOrigin);
        if (pbrWidth==atlasWidth && pbrHeight==atlasHeight && pbrWidth>0) {
            p.specAtlas=specAtlas.as<unsigned>(); p.normalAtlas=normalAtlas.as<unsigned>();
        }
        wavePhases(originX,originZ,camera[18],p.wavePhase); p.foliageOff=foliageOff(); p.leafOff=leafOff(); p.serOff=serOff();   // waves: world position (floating origin) + time, in double
        // Static = same camera block, resolution and scene as last frame. Real time ignores the wave
        // phase (animated water keeps its own short history); reference accumulation must restart.
        bool still=historyValid && !sceneChanged && prevWidth==w && prevHeight==h;
        for (int i=0;i<CAMERA_FLOATS && still;++i)
            if ((i!=18 || (flags&32)) && camera[i]!=previous[i]) still=false;
        if ((flags&8) && !(flags&32)) {
            // Small daylight changes and moving secondary-only entities don't change primary depth.
            // Never reuse display pixels across a camera move, an edit, or an NGX history reset.
            static const char* setting=std::getenv("SPECTRALGI_STILL");
            static const bool settle=!setting || *setting!='0';
            const bool fixedEye=settle && historyValid && (!useDlss || !dlss.reset) && !terrainChanged && prevWidth==w && prevHeight==h &&
                  std::equal(camera.begin(),camera.begin()+3,previous.begin()) &&
                  std::equal(camera.begin()+23,camera.end(),previous.begin()+23) &&
                  std::abs(camera[14]-previous[14])<.01f && std::abs(camera[15]-previous[15])<.01f &&
                  std::abs(camera[16]-previous[16])<.01f && camera[19]<.5f;
            const bool sameView=std::equal(camera.begin()+3,camera.begin()+14,previous.begin()+3);
            if (useDlss) still=fixedEye && sameView;
            // During pure rotation the same reprojection holds at every depth, even
            // across holes in foliage. Never use it for a translation or a zoom.
            const bool turn=fixedEye && !sameView && std::abs(camera[12]-previous[12])<1e-5f &&
                std::abs(camera[13]-previous[13])<1e-5f &&
                std::equal(camera.begin()+3,camera.begin()+12,previous.begin()+3,
                           [](float a,float b) { return std::abs(a-b)<.01f; });
            turnFrames=turn?turnFrames+1:0;
        } else turnFrames=0;
        staticFrames=still ? staticFrames+1 : 0;
        sceneChanged=terrainChanged=false;
        p.staticFrames=staticFrames;
        p.photonCell=.24f;
        p.historyCap=recentChange>0 ? 8.f : 1e9f;
        if (recentChange>0) --recentChange;
        p.env=env.as<F4>(); p.envCdf=envCdf.as<float>();
        if (hdriWidth>0) { p.hdri=hdri.as<F4>(); p.hdriWidth=hdriWidth; p.hdriHeight=hdriHeight; }
        p.histogram=histogram.as<unsigned>(); p.exposure=exposureState.as<float>();
        p.width=w; p.height=h; p.frame=int(rendered&0x7fffffffULL);
        p.flags=flags; p.bounces=bounces; p.photonGrid=grid;
        p.tierDistance=tierDistance; p.tierBounces=tierBounces; p.coverageBand=coverageBand;
        p.photonMask=photonCapacity-1;
        p.historyValid=historyValid ? 1 : 0;
        std::copy(camera.begin(),camera.end(),p.camera);
        std::copy(previous.begin(),previous.end(),p.previous);
        // Same condition as the device (photonCoverage / __raygen__photons): sun above the horizon.
        const float sunLength=std::sqrt(camera[14]*camera[14]+camera[15]*camera[15]+camera[16]*camera[16]);
        const bool usePhotons=(flags&2) && !(flags&32) && grid>0 && camera[17]>0.001f &&
                              sunLength>0 && camera[15]/sunLength>.025f;
        if (usePhotons) {
            photons.reserve(gpu,photonCapacity*sizeof(PhotonCell));
            CU(cuMemsetD8Async(photons.get(),0,photonCapacity*sizeof(PhotonCell),gpu.stream));
            p.photons=photons.as<PhotonCell>();
        } else {
            p.flags &= ~2;
        }
        p.sample=sample.as<F4>();
        if ((flags&8) && !useDlss) {
            prepareDenoiser();
            p.albedo=albedo.as<F4>();
        }
        const bool useNrc=(flags&128) && !(flags&32) && (flags&1) && bounces>=3 && nrcTrain;
        if (useNrc) {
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
        if ((flags&8) && !(flags&32)) p.fog=terrainFog;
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
            p.dlssPreExposure=displayScale(camera);
        } else p.dlssPreExposure=1.f;
        p.guide=guides[next].as<F4>(); p.prevGuide=guides[prev].as<F4>();
        p.motion=motion.as<F4>();
        // Flow and world normals are only consumed by the temporal denoiser model.
        if ((flags&8) && temporalDenoiser) { p.flow=flow.as<float>(); p.normalGuide=normalGuide.as<F4>(); }
        p.prevWidth=prevWidth; p.prevHeight=prevHeight;
        if ((flags&8) && !useDlss) p.denoised=denoised[next].as<F4>();
        p.history=histories[next].as<F4>(); p.prevHistory=histories[prev].as<F4>();
        p.lighting=lighting.as<F4>(); p.reflectance=reflectance.as<F4>();
        p.lightingHistory=lightingHistories[next].as<F4>(); p.prevLightingHistory=lightingHistories[prev].as<F4>();
        p.resolved=resolved.as<F4>();
        p.output=reinterpret_cast<unsigned*>(out);
        compositeDepth.reserve(gpu,size_t(w)*h*sizeof(float)*(useDlss?2:1));
        p.compositeDepth=compositeDepth.as<float>();
        // At least 2.5 starts per pixel (glass/water pixels split into several; a prism pixel can need 4). The previous
        // frame's demand comes back with the exposure readback: the queue grows to 1.25x of it (up to 6 per pixel),
        // so only the frame in which the demand first exceeds the capacity loses starts.
        const size_t pixelsWH=size_t(w)*h;
        const unsigned startCapacity=unsigned(std::min<size_t>(6*pixelsWH,std::max<size_t>(pixelsWH*5/2,size_t(startDemand)*5/4)));
        startQueue.reserve(gpu,size_t(startCapacity)*sizeof(PathStart));
        startCounter.reserve(gpu,sizeof(unsigned));
        accum.reserve(gpu,size_t(w)*h*sizeof(F4));
        pixelInfo.reserve(gpu,size_t(w)*h*sizeof(PixelInfo));
        CU(cuMemsetD8Async(startCounter.get(),0,sizeof(unsigned),gpu.stream));
        CU(cuMemsetD8Async(accum.get(),0,size_t(w)*h*sizeof(F4),gpu.stream));
        p.starts=startQueue.as<PathStart>(); p.startCount=startCounter.as<unsigned>(); p.startCapacity=startCapacity;
        p.accum=accum.as<F4>(); p.pixelInfo=pixelInfo.as<PixelInfo>();
        if (!useDlss) {
            accumDiffuse.reserve(gpu,size_t(w)*h*sizeof(F4));
            CU(cuMemsetD8Async(accumDiffuse.get(),0,size_t(w)*h*sizeof(F4),gpu.stream));
            p.accumDiffuse=accumDiffuse.as<F4>();
        }
        if (depthPlane) p.outputDepth=reinterpret_cast<float*>(out+outputBytes);
        // ReSTIR DI buffers (real time only); the previous frame's reservoirs count if they were written at this size,
        // for this emitter table, with a valid history
        const bool useRestir=(flags&256) && !(flags&32);
        // ReSTIR GI needs GI with at least two scattering vertices (x2 does light sampling)
        const bool useGi=(flags&512) && !(flags&32) && (flags&1) && bounces>=2;
        if (!useGi) p.flags&=~512;
        if (useRestir || useGi) {
            const size_t px=size_t(w)*h;
            restirHit.reserve(gpu,px*16);
            for (int i=0;i<2;++i) { restirGeom[i].reserve(gpu,px*sizeof(F4)); restirNormal[i].reserve(gpu,px*sizeof(F4)); }
            p.restirHit=restirHit.as<unsigned>();
            p.restirGeom=restirGeom[next].as<F4>(); p.restirPrevGeom=restirGeom[prev].as<F4>();
            p.restirNormal=restirNormal[next].as<F4>(); p.restirPrevNormal=restirNormal[prev].as<F4>();
        }
        if (useGi) {
            const size_t px=size_t(w)*h;
            giCandidate.reserve(gpu,px*sizeof(ReservoirGI));
            for (int i=0;i<2;++i) giReservoir[i].reserve(gpu,px*sizeof(ReservoirGI));
            giThroughput.reserve(gpu,px*sizeof(F4));
            CU(cuMemsetD8Async(giThroughput.get(),0,px*sizeof(F4),gpu.stream));
            p.giCandidate=giCandidate.as<ReservoirGI>(); p.giThroughput=giThroughput.as<F4>();
            p.giCurrent=giReservoir[next].as<ReservoirGI>(); p.giPrev=giReservoir[prev].as<ReservoirGI>();
            // a changed bounce count changes x2's radiance: the previous reservoirs do not carry over
            p.giPrevValid=giPrevOk && historyValid && prevWidth==w && prevHeight==h && giBounces==bounces ? 1 : 0;
            auto envf=[](const char* n,double d) { const char* v=std::getenv(n); return v?std::atof(v):d; };
            // default 3: temporal + spatial reuse of previous-frame reservoirs (pairwise MIS), 1 neighbour within 16 px,
            // confidence cap 20. GPU at 853x533 (gallery): GI pass .38 ms without reuse, .89 temporal, 1.28 + 1 neighbour,
            // 1.70 + 2, 2.18 + 3; the walk +.1 ms. Per-frame error (GiCheck room) .82 temporal, .51 + 1, .45 + 2, .43 + 3.
            static const int giMode=int(envf("SPECTRALGI_GI_MODE",3));
            static const float giCap=float(envf("SPECTRALGI_GI_CAP",20)), giRadius=float(envf("SPECTRALGI_GI_RADIUS",16));
            static const int giNeigh=int(envf("SPECTRALGI_GI_NEIGH",1));
            p.giMode=giMode; p.giCap=giCap; p.giRadius=giRadius; p.giNeighbours=std::clamp(giNeigh,0,8);
            giBounces=bounces;
        }
        if (useRestir) {
            const size_t px=size_t(w)*h;
            // default 12: temporal reuse with the unbiased 1/Z normalisation. Measured (RestirCheck, night floor, 32 lamps,
            // per-frame L1 error of the raw radiance vs a 2000-frame reference): RIS .478 / temporal .357 with walls,
            // .402 / .294 open; adding spatial reuse made it worse in both (.392 / .330, also with the temporal input
            // taken before it), visibility reuse darkened the image 5-12%. Both stay available as test bits (16, 1|2).
            static const int restirMode=std::getenv("SPECTRALGI_RESTIR_MODE")?std::atoi(std::getenv("SPECTRALGI_RESTIR_MODE")):12;
            for (int i=0;i<2;++i) { restirTemporal[i].reserve(gpu,px*sizeof(ReservoirDI)); restirFinal[i].reserve(gpu,px*sizeof(ReservoirDI)); }
            p.restirTemporal=restirTemporal[next].as<ReservoirDI>();
            // without spatial reuse the temporal reservoirs are the final ones (no spatial pass)
            restirSpatial=(restirMode&16)!=0;
            p.restirFinal=(restirSpatial?restirFinal[next]:restirTemporal[next]).as<ReservoirDI>();
            // the next frame's temporal reuse reads this frame's temporal reservoirs (mode 32) or its final ones
            p.restirPrev=((restirMode&32) || !restirSpatial?restirTemporal[prev]:restirFinal[prev]).as<ReservoirDI>();
            p.restirPrevValid=restirPrevOk && historyValid && prevWidth==w && prevHeight==h ? 1 : 0;
            p.restirMode=restirMode;
            auto envf=[](const char* n,double d) { const char* v=std::getenv(n); return v?std::atof(v):d; };
            static const int cand=int(envf("SPECTRALGI_RESTIR_CAND",4)), neigh=int(envf("SPECTRALGI_RESTIR_NEIGH",4));
            static const float radius=float(envf("SPECTRALGI_RESTIR_RADIUS",24)), cap=float(envf("SPECTRALGI_RESTIR_CAP",20));
            p.restirCandidates=std::clamp(cand,1,32); p.restirNeighbours=std::clamp(neigh,0,8);
            p.restirRadius=radius; p.restirCap=cap;
        } else p.flags&=~256;
        upload(launchParams,&p,sizeof(p));
        profile.mark(gpu.stream,"start");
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
            launch(EnvMarginal,1,1);
            envKey=key; envBaked=true;
        }
        profile.mark(gpu.stream,"env");
        if (lightGridDirty) {
            launch(LightGrid,LIGHT_GRID,LIGHT_GRID*LIGHT_GRID*LIGHT_LEVELS);
            lightGridDirty=false;
        }
        if (usePhotons) launch(Photons,grid,grid);
        profile.mark(gpu.stream,"lights+photons");
        launch(Camera,w,h);
        profile.mark(gpu.stream,"camera");
        if (useRestir) { if (restirSpatial) launch(Restir,w,h); restirPrevOk=true; profile.mark(gpu.stream,"restir"); }
        else restirPrevOk=false;
        // Two builds of the walk: the ReSTIR GI bookkeeping in every path cost 0.8 ms (water view, 853x533) with GI off.
        launch(useGi?WalkGi:Walk,startCapacity,1);
        profile.mark(gpu.stream,"walk");
        if (useGi) { launch(RestirGi,w,h); giPrevOk=true; profile.mark(gpu.stream,"restir-gi"); }
        else giPrevOk=false;
        // The cache learns and predicts radiance in display units (x the current exposure): its relative loss has an
        // absolute floor (.01), so in raw units every night scene (radiance ~1e-6) sat far below it - the cache could not
        // tell moonlight from no light, and the dark-adapted eye showed its error as light in a sealed room.
        float nrcScale=displayScale(camera);
        if (useNrc && nrcInfer) {
            // Complete radiance before the finish pass applies the terrain fade and DLSS pre-exposure.
            CUdeviceptr P=nrcParams.get(), Q=nrcQueries.get(), QC=nrcQueryCount.get(), S=accum.get();
            void* args[]={&P,&Q,&QC,&S,&nrcScale};
            const unsigned queries=std::min<unsigned>(unsigned(w)*unsigned(h),NRC_QUERY_CAPACITY);
            CU(cuLaunchKernel(nrcInfer,(queries+127)/128,1,1,128,1,1,0,gpu.stream,args,nullptr));
            profile.mark(gpu.stream,"nrc-infer");
        }
        launch(Finish,w,h);
        profile.mark(gpu.stream,"finish");
        if (useNrc) {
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
        if (!useDlss) { launch(Resolve,w,h); linearFrame=rendered; }   // DLSS meters exposure in Display
        profile.mark(gpu.stream,"resolve");
        if (useDlss) {
            NgxbInputs in{};
            in.color=dlss.color.tex; in.output=dlss.output.surf; in.depth=dlss.depth.tex; in.motion=dlss.motion.tex;
            in.diffuseAlbedo=dlss.diffuse.tex; in.specularAlbedo=dlss.specular.tex;
            in.normals=dlss.normals.tex; in.roughness=dlss.normals.tex;
            // NGX wants the projection jitter: rays start at pixel + j, so the image content moves by
            // -(j - 0.5) relative to the pixel grid (NVIDIA's CUDA RR sample converts it the same way).
            // (Measured: static-image frame-to-frame change 0.70 vs 11.5 with the opposite sign.)
            // Inputs are stored top down (NGX convention), so the vertical jitter changes sign.
            in.jitterX=.5f-p.jitter[0]; in.jitterY=p.jitter[1]-.5f;
            static const int jitterFlip=std::getenv("SPECTRALGI_JITTER_FLIP")?std::atoi(std::getenv("SPECTRALGI_JITTER_FLIP")):0;   // tests
            if (jitterFlip&1) in.jitterX=-in.jitterX;
            if (jitterFlip&2) in.jitterY=-in.jitterY;
            // Real time between frames (not the CUDA time of an earlier frame).
            const auto now=std::chrono::steady_clock::now();
            const float delta=lastFrameClock.time_since_epoch().count()
                ? std::chrono::duration<float,std::milli>(now-lastFrameClock).count() : 16.f;
            lastFrameClock=now;
            in.frameMs=std::clamp(delta,1.f,200.f); in.preExposure=p.dlssPreExposure;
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
            static const bool ngxPre=!std::getenv("SPECTRALGI_NGX_PRE") || std::atoi(std::getenv("SPECTRALGI_NGX_PRE"))!=0;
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
            static const int ngxSync=std::getenv("SPECTRALGI_NGX_SYNC")?std::atoi(std::getenv("SPECTRALGI_NGX_SYNC")):1;
            if (evaluated && ngxSync==1) {
                if (!ngxDone) CU(cuEventCreate(&ngxDone,CU_EVENT_DISABLE_TIMING));
                CU(cuEventRecord(ngxDone,CU_STREAM_LEGACY));
                CU(cuStreamWaitEvent(gpu.stream,ngxDone,0));
            } else if (evaluated && ngxSync==2) CU(cuCtxSynchronize());
            profile.mark(gpu.stream,"dlss-eval");
            if (evaluated) runDisplay(p,dlss.outW,dlss.outH,true);
            else {
                // This frame has no defined DLSS output: show the vanilla frame (alpha 0), then the
                // next frames use the OptiX denoiser.
                dlss.status=dlss.message();
                dlss.active=false;
                std::fprintf(stderr,"[SpectralGI] %s; falling back to the OptiX denoiser\n",dlss.status.c_str());
                CU(cuMemsetD8Async(out,0,depthPlane?2*outputBytes:outputBytes,gpu.stream));
            }
            profile.mark(gpu.stream,"display");
        } else if (flags&8) {
            denoise(resolved,next,historyValid);
            runDisplay(p,w,h,false);
            profile.mark(gpu.stream,"optix-denoise+display");
        }
        if (postExposure) {
            CUdeviceptr bins=histogram.get(), state=exposureState.get();
            float ev=camera[26];   // C_EV
            void* args[]={&bins,&state,&ev};
            CU(cuLaunchKernel(postExposure,1,1,1,32,1,1,0,gpu.stream,args,nullptr));
        } else launch(Exposure,1,1);
        static const bool exposureLog=std::getenv("SPECTRALGI_EXPOSURE_LOG")!=nullptr;   // measurement only (synchronises)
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
            CU(cuMemcpyDtoHAsync(slot.host+3,startCounter.get(),sizeof(unsigned),gpu.stream));   // walk-queue demand
            CU(cuEventRecord(slot.done,gpu.stream));
            slot.frame=rendered; slot.pending=true;
        }
        profile.mark(gpu.stream,"exposure");
        profile.finish();
        historyValid=true;
    } else {
        CU(cuMemsetD8Async(out,0,depthPlane?2*outputBytes:outputBytes,gpu.stream));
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
    lastFlags=flags; lastBounces=bounces; lastGrid=grid;
    previous=camera;
    lastStandalone=!pbo;
    outputWidth=useDlss ? dlss.outW : w; outputHeight=useDlss ? dlss.outH : h;
    return lastMs;
}
void Renderer::readback(void* out,size_t capacity,bool depth) {
    require(lastStandalone,"readback requires a completed render with glPbo=0");
    const size_t bytes=size_t(outputWidth)*outputHeight*(depth?8:4);
    require(capacity>=bytes,"readback buffer is too small");
    CU(cuMemcpyDtoH(out,standalone.get(),bytes));
}

// ---------------------------------------------------------------- offline renderer
// Scene, atlases, lights, sky, wave phases: what every launch on this instance shares.
void Renderer::fillShared(Params& p) const {
    p.scene=scene; p.sections=sectionTable.as<const Quad* const>();
    p.atlas=atlas.as<unsigned char>(); p.atlasWidth=atlasWidth; p.atlasHeight=atlasHeight; p.atlasUvHeight=atlasUvRows;
    p.emitters=emitterTable.as<Emitter>(); p.emitterCount=emitterCount;
    p.lightCells=lightCells.as<LightSlot>();
    std::copy(lightOrigin,lightOrigin+3,p.lightOrigin);
    if (pbrWidth==atlasWidth && pbrHeight==atlasHeight && pbrWidth>0) { p.specAtlas=specAtlas.as<unsigned>(); p.normalAtlas=normalAtlas.as<unsigned>(); }
    p.env=env.as<F4>(); p.envCdf=envCdf.as<float>();
    if (hdriWidth>0) { p.hdri=hdri.as<F4>(); p.hdriWidth=hdriWidth; p.hdriHeight=hdriHeight; }
}
Params Renderer::offlineLaunch(int w,int h,const CameraBlock& camera) const {
    Params p{};
    fillShared(p);
    wavePhases(originX,originZ,camera[18],p.wavePhase); p.foliageOff=foliageOff(); p.leafOff=leafOff(); p.serOff=serOff();
    p.width=w; p.height=h; p.flags=1|(offline.strict?32:0); p.bounces=12;
    std::copy(camera.begin(),camera.end(),p.camera);
    std::copy(camera.begin(),camera.end(),p.previous);
    p.offline=offlineBlock.as<OfflineParams>();
    return p;
}
void Renderer::initializeOffline() {
    if (offlinePipeline) return;
    require(!offlinePtxCode.empty(),"offline.ptx has not been loaded");
    OptixModuleCompileOptions compiler{};
    compiler.maxRegisterCount=registerLimit();
    compiler.optLevel=OPTIX_COMPILE_OPTIMIZATION_LEVEL_3;
    compiler.debugLevel=OPTIX_COMPILE_DEBUG_LEVEL_NONE;
    OptixPipelineCompileOptions stages{};
    stages.traversableGraphFlags=OPTIX_TRAVERSABLE_GRAPH_FLAG_ALLOW_SINGLE_LEVEL_INSTANCING;
    stages.numPayloadValues=1; stages.numAttributeValues=2;
    stages.pipelineLaunchParamsVariableName="params";
    stages.usesPrimitiveTypeFlags=OPTIX_PRIMITIVE_TYPE_FLAGS_TRIANGLE;
    char log[8192]{}; size_t logSize=sizeof(log);
    checkOptix(createModule(optix,&compiler,&stages,offlinePtxCode.data(),offlinePtxCode.size(),log,&logSize,&offlineModule),
               "optixModuleCreate (offline)",log);
    const char* names[OfflinePrograms]={"__raygen__offline","__raygen__bdpt","__raygen__accumulate","__raygen__vcmLight",
        "__raygen__vcmCamera","__raygen__sppmCamera","__raygen__sppmGrid","__raygen__sppmPhoton","__raygen__sppmUpdate",
        "__raygen__mltBootstrap","__raygen__mltChain","__raygen__mltPublish","__raygen__mediumAt","__raygen__guideBuild",
        "__raygen__tilePT","__raygen__tileBidir","__raygen__tileStats","__raygen__tileFold","__raygen__reconFold","__raygen__tilePTRecon"};
    OptixProgramGroupDesc desc[OfflinePrograms+2]{};
    for (int k=0;k<OfflinePrograms;++k) { desc[k].kind=OPTIX_PROGRAM_GROUP_KIND_RAYGEN; desc[k].raygen.module=offlineModule; desc[k].raygen.entryFunctionName=names[k]; }
    desc[OfflinePrograms].kind=OPTIX_PROGRAM_GROUP_KIND_MISS;
    desc[OfflinePrograms+1].kind=OPTIX_PROGRAM_GROUP_KIND_HITGROUP;
    desc[OfflinePrograms+1].hitgroup.moduleAH=offlineModule; desc[OfflinePrograms+1].hitgroup.entryFunctionNameAH="__anyhit__trace";
    OptixProgramGroupOptions groupOptions{};
    for (int k=0;k<OfflinePrograms+2;++k) {
        logSize=sizeof(log);
        checkOptix(optixProgramGroupCreate(optix,&desc[k],1,&groupOptions,log,&logSize,&offlineGroups[k]),"optixProgramGroupCreate (offline)",log);
    }
    OptixPipelineLinkOptions link{}; link.maxTraceDepth=1;
    logSize=sizeof(log);
    checkOptix(optixPipelineCreate(optix,&stages,&link,offlineGroups,OfflinePrograms+2,log,&logSize,&offlinePipeline),"optixPipelineCreate (offline)",log);
    OptixStackSizes stack{};
    for (auto g : offlineGroups) OX(optixUtilAccumulateStackSizes(g,&stack,offlinePipeline));
    if (std::getenv("SPECTRALGI_OPTIX_LOG") && std::atoi(std::getenv("SPECTRALGI_OPTIX_LOG"))>=4)
        for (int k=0;k<OfflinePrograms;++k) logLiveState(offlineGroups[k],offlinePipeline,names[k]);
    unsigned traversal{}, state{}, continuation{};
    OX(optixUtilComputeStackSizes(&stack,1,0,0,&traversal,&state,&continuation));
    OX(optixPipelineSetStackSize(offlinePipeline,traversal,state,continuation,2));
    std::array<SbtHeader,OfflinePrograms+2> records{};
    for (int k=0;k<OfflinePrograms+2;++k) OX(optixSbtRecordPackHeader(offlineGroups[k],&records[k]));
    upload(offlineRecord,records.data(),sizeof(records));
    for (int k=0;k<OfflinePrograms;++k) {
        auto& tb=offlineTables[k];
        tb.raygenRecord=offlineRecord.get()+k*sizeof(SbtHeader);
        tb.missRecordBase=offlineRecord.get()+OfflinePrograms*sizeof(SbtHeader);
        tb.missRecordCount=1; tb.missRecordStrideInBytes=sizeof(SbtHeader);
        tb.hitgroupRecordBase=offlineRecord.get()+(OfflinePrograms+1)*sizeof(SbtHeader);
        tb.hitgroupRecordCount=1; tb.hitgroupRecordStrideInBytes=sizeof(SbtHeader);
    }
    std::vector<float> table;
    offline::fitRgbTable(table);
    upload(rgbTable,table.data(),table.size()*sizeof(float));
    allEmitters=true;
}
void Renderer::prepareOffline(int w,int h,const OfflineParams& settings,const CameraBlock& camera,const CameraBlock& prev,bool reset) {
    initializeOffline();
    const size_t bytes=size_t(w)*h*sizeof(F4);
    if (reset || w!=offlineW || h!=offlineH) {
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
    const unsigned mask=offline.hashMask, pass=offline.pass;
    offline=settings;
    offline.hashMask=mask; offline.pass=pass;
    offlineCamera=camera;
    rebuildScene();
    selectLights(camera);
    offline.hashMask=offline.hashMask?offline.hashMask:0;
    std::copy(prev.begin(),prev.end(),offline.prevCamera);
    // Environment table, light grid: the real-time programs on this instance's scene.
    offlineBlock.reserve(gpu,sizeof(OfflineParams));
    Params p=offlineLaunch(w,h,camera);
    p.offline=nullptr;
    upload(launchParams,&p,sizeof(p));
    launch(EnvBake,ENV_W,ENV_H); launch(EnvRows,ENV_H,1); launch(EnvMarginal,1,1);
    envBaked=false;                       // the real-time key does not describe this bake
    launch(LightGrid,LIGHT_GRID,LIGHT_GRID*LIGHT_GRID*LIGHT_LEVELS);
    lightGridDirty=false;
    {   // bounding sphere of the scene's GEOMETRY (infinite lights emit light paths from its disc). From the quads
        // themselves, not the 16^3 section boxes: the entity section packs every entity within 48 blocks into one key
        // (and test scenes put large quads into one section), so geometry outside its box was outside the disc's reach -
        // a low sun's disc then cut through it and light paths started INSIDE a pool, in air (3.9x red, measured).
        double lo[3]={1e30,1e30,1e30}, hi[3]={-1e30,-1e30,-1e30};
        for (const auto& [key, section] : sections) {
            double o[3];
            for (int a=0;a<3;++a) o[a]=(a==1?keyY(key):key[a])*16.0-(a==0?originX:a==2?originZ:0.0);
            if (section.host.empty()) {
                for (int a=0;a<3;++a) { lo[a]=std::min(lo[a],o[a]); hi[a]=std::max(hi[a],o[a]+16.0); }
                continue;
            }
            for (const Quad& q : section.host) for (int k=0;k<4;++k) {
                const double p[3]={o[0]+q.v[k].x,o[1]+q.v[k].y,o[2]+q.v[k].z};
                for (int a=0;a<3;++a) { lo[a]=std::min(lo[a],p[a]); hi[a]=std::max(hi[a],p[a]); }
            }
        }
        if (lo[0]>hi[0]) for (int a=0;a<3;++a) { lo[a]=-1; hi[a]=1; }
        double r2=0; for (int a=0;a<3;++a) { offline.sceneCenter[a]=float(.5*(lo[a]+hi[a])); r2+=.25*(hi[a]-lo[a])*(hi[a]-lo[a]); }
        offline.sceneRadius=float(std::sqrt(r2)*1.01+1.0);
    }
    offline.rgbTable=rgbTable.as<float>();
    offline.emitterCdf=emitterCount>0?emitterCdf.as<float>():nullptr;
    offline.emitterHash=emitterCount>0?emitterHash.as<unsigned>():nullptr;
    offline.sum=oSum.as<F4>(); offline.sumSq=oSumSq.as<F4>(); offline.albedo=oAlbedo.as<F4>(); offline.normal=oNormal.as<F4>();
    offline.motion=oMotion.as<F4>();
    offline.filmShift[0]=filmShift[0]; offline.filmShift[1]=filmShift[1];
    if (rrGuides && oSpecular.size()<bytes) { oSpecular.reserve(gpu,bytes); CU(cuMemsetD8Async(oSpecular.get(),0,bytes,gpu.stream)); }
    offline.specular=rrGuides?oSpecular.as<F4>():nullptr;
    CU(cuStreamSynchronize(gpu.stream));
}
void Renderer::readSpecular(float* out) {
    const size_t bytes=size_t(offlineW)*offlineH*sizeof(F4);
    if (!out) return;
    if (!rrGuides || oSpecular.size()<bytes) { std::fill(out,out+4*size_t(offlineW)*offlineH,0.f); return; }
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
    require(offlinePipeline && offlineW>0,"offline renderer is not prepared");
    if (offline.integrator>=2) {
        CUevent start{}, end{};
        CU(cuEventCreate(&start,CU_EVENT_DEFAULT)); CU(cuEventCreate(&end,CU_EVENT_DEFAULT));
        CU(cuEventRecord(start,gpu.stream));
        bidirIteration();
        CU(cuEventRecord(end,gpu.stream)); CU(cuEventSynchronize(end));
        float ms=0; CU(cuEventElapsedTime(&ms,start,end));
        cuEventDestroy(start); cuEventDestroy(end);
        // passes: iterations (BPT/VCM/PPM/SPPM); PSSMLT: mutations per pixel (the CPU chains' unit)
        if (offline.integrator==6) offline.pass=int(mltTotal/std::max(1,offlineW*offlineH));
        else if (offline.integrator==7) offline.pass=unsigned(adaptive.imageIterations);   // samples in the image
        else ++offline.pass;
        return ms;
    }
    offline.samplesPerLaunch=std::max(1,samples);
    offline.tileX=tileX; offline.tileY=tileY; offline.tileW=tileW; offline.tileH=tileH;
    upload(offlineBlock,&offline,sizeof(offline));
    const Params p=offlineLaunch(offlineW,offlineH,offlineCamera);
    upload(launchParams,&p,sizeof(p));
    CUevent start{}, end{};
    CU(cuEventCreate(&start,CU_EVENT_DEFAULT)); CU(cuEventCreate(&end,CU_EVENT_DEFAULT));
    CU(cuEventRecord(start,gpu.stream));
    OX(optixLaunch(offlinePipeline,gpu.stream,launchParams.get(),sizeof(Params),&offlineTables[OPath],unsigned(tileW),unsigned(tileH),1));
    CU(cuEventRecord(end,gpu.stream));
    CU(cuEventSynchronize(end));
    float ms=0; CU(cuEventElapsedTime(&ms,start,end));
    cuEventDestroy(start); cuEventDestroy(end);
    if (tileX+tileW>=offlineW && tileY+tileH>=offlineH) offline.pass+=unsigned(std::max(1,samples));
    return ms;
}

void Renderer::launchOffline3(OfflineProgram program,unsigned w,unsigned h,unsigned d) {
    upload(offlineBlock,&offline,sizeof(offline));
    OX(optixLaunch(offlinePipeline,gpu.stream,launchParams.get(),sizeof(Params),&offlineTables[program],w,h,d));
}
void Renderer::launchOffline(OfflineProgram program,unsigned w,unsigned h) {
    upload(offlineBlock,&offline,sizeof(offline));
    OX(optixLaunch(offlinePipeline,gpu.stream,launchParams.get(),sizeof(Params),&offlineTables[program],w,h,1));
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
    bOverflow.reserve(gpu,16);
    if (it==0) CU(cuMemsetD32Async(bOverflow.get(),0,4,gpu.stream));
    offline.overflow=bOverflow.as<unsigned>();
    // PSSMLT film area: the image grown by the pixel filter's radius (bidir::Camera::filmArea)
    offline.filmArea=(W+2.f*(offline.filterRadius>.5f?offline.filterRadius:0.f))*(H+2.f*(offline.filterRadius>.5f?offline.filterRadius:0.f));
    auto tiles=[&](OfflineProgram prog) {
        for (int ty=0;ty<H;ty+=512) for (int tx=0;tx<W;tx+=512) {
            offline.tileX=tx; offline.tileY=ty;
            launchOffline(prog,unsigned(std::min(512,W-tx)),unsigned(std::min(512,H-ty)));
        }
    };
    auto chunks=[&](OfflineProgram prog,int count) {
        for (int base=0;base<count;base+=262144) { offline.tileX=base; launchOffline(prog,unsigned(std::min(262144,count-base)),1); }
    };
    auto grid=[&](unsigned entries) {
        unsigned size=1; while (size<entries*2+16) size<<=1;
        bGridHead.reserve(gpu,size_t(size)*4); CU(cuMemsetD32Async(bGridHead.get(),0xffffffffu,size,gpu.stream));
        offline.gridHead=bGridHead.as<unsigned>(); offline.gridMask=size-1;
    };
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
        static Buffer dbg;   // SPECTRALGI_BIDIR_DEBUG: light-sampling statistics of the camera paths (bdpt.cuh directLight)
        static const bool debug=std::getenv("SPECTRALGI_BIDIR_DEBUG")!=nullptr;
        if (debug) { if (it==0) { dbg.reserve(gpu,64*4); CU(cuMemsetD32Async(dbg.get(),0,64,gpu.stream)); } offline.techStats=dbg.as<float>(); }
        if (debug && (it==200 || it==2000)) {
            float s[12]; CU(cuMemcpyDtoHAsync(s,dbg.get(),48,gpu.stream)); CU(cuStreamSynchronize(gpu.stream));
            std::fprintf(stderr,"[bidir debug] it %d emitters n %.0f; sun n %.0f lum %.4g mis %.4g pdf %.4g; env n %.0f lum %.4g mis %.4g pdf %.4g\n",it,
                         s[0],s[4],s[5]/std::max(1.f,s[4]),s[6]/std::max(1.f,s[4]),s[7]/std::max(1.f,s[4]),s[8],s[9]/std::max(1.f,s[8]),s[10]/std::max(1.f,s[8]),s[11]/std::max(1.f,s[8]));
        }
        if (mode==2) tiles(OBdpt);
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
            bVisible.reserve(gpu,size_t(pixels)*vpb); bRmax.reserve(gpu,4); bGridNext.reserve(gpu,size_t(pixels)*4);
            offline.emitted=0.f;
        }
        offline.visible=reinterpret_cast<void*>(bVisible.get());
        offline.sppmDirect=bDirect.as<F4>(); offline.sppmTau=bTau.as<F4>(); offline.sppmPhi=bPhi.as<F4>(); offline.sppmStats=bStats.as<F4>();
        offline.sppmNow=bNow.as<F4>(); offline.sppmInst=bInst.as<F4>(); offline.sppmInst2=bInst2.as<F4>();
        offline.rmaxBits=bRmax.as<unsigned>(); offline.gridNext=bGridNext.as<unsigned>();
        CU(cuMemsetD32Async(bRmax.get(),0,1,gpu.stream));
        tiles(OSppmCamera);
        unsigned rbits=0; CU(cuMemcpyDtoHAsync(&rbits,bRmax.get(),4,gpu.stream)); CU(cuStreamSynchronize(gpu.stream));
        float rmax=0; std::memcpy(&rmax,&rbits,4);
        offline.gridCell=2.f*std::max(rmax,1e-5f);
        for (int a=0;a<3;++a) offline.gridLo[a]=offline.sceneCenter[a]-offline.sceneRadius;
        grid(unsigned(pixels));
        launchOffline(OSppmGrid,unsigned(W),unsigned(H));
        offline.photons=std::min(pixels,1<<20);
        chunks(OSppmPhoton,offline.photons);
        offline.emitted+=float(offline.photons);
        launchOffline(OSppmUpdate,unsigned(W),unsigned(H));
    } else if (mode==6) {
        const int groups=8, chains=8192, dims=256;
        offline.groups=groups; offline.mltDims=dims;
        if (!mltReady) {
            const int boot=std::max(65536,std::min(pixels,1<<20));
            bMltF.reserve(gpu,size_t(boot)*4);
            offline.mltF=bMltF.as<float>(); offline.chains=boot;
            chunks(OMltBootstrap,boot);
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
        chunks(OMltChain,chains);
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
// VCM (or PPM with bidirMode 2) light pass + camera pass into bImage (the caller accumulates).
void Renderer::vcmPass(float radius,int lightPaths,bool camera) {
    const int W=offlineW, H=offlineH;
    const size_t f4=size_t(W)*H*sizeof(F4);
    auto tiles=[&](OfflineProgram prog) {
        for (int ty=0;ty<H;ty+=512) for (int tx=0;tx<W;tx+=512) {
            offline.tileX=tx; offline.tileY=ty;
            launchOffline(prog,unsigned(std::min(512,W-tx)),unsigned(std::min(512,H-ty)));
        }
    };
    auto chunks=[&](OfflineProgram prog,int count) {
        for (int base=0;base<count;base+=262144) { offline.tileX=base; launchOffline(prog,unsigned(std::min(262144,count-base)),1); }
    };
    auto grid=[&](unsigned entries) {
        unsigned size=1; while (size<entries*2+16) size<<=1;
        bGridHead.reserve(gpu,size_t(size)*4); CU(cuMemsetD32Async(bGridHead.get(),0xffffffffu,size,gpu.stream));
        offline.gridHead=bGridHead.as<unsigned>(); offline.gridMask=size-1;
        if (offline.ptCaustics) {       // pure caustic photons chained apart (path-traced tiles of the Adaptive integrator)
            bCausticHead.reserve(gpu,size_t(size)*4); CU(cuMemsetD32Async(bCausticHead.get(),0xffffffffu,size,gpu.stream));
            bCausticNext.reserve(gpu,size_t(entries)*4); bCausticCount.reserve(gpu,4); CU(cuMemsetD32Async(bCausticCount.get(),0,1,gpu.stream));
            offline.causticHead=bCausticHead.as<unsigned>(); offline.causticNext=bCausticNext.as<unsigned>(); offline.causticCount=bCausticCount.as<unsigned>();
            // the coarse grid of the same photons (cell 8 radius: merges widened to the pixel footprint, up to 4 radius)
            static const bool footprint=!std::getenv("SPECTRALGI_FOOTPRINT") || std::atoi(std::getenv("SPECTRALGI_FOOTPRINT"))!=0;
            if (footprint) {
                bCausticHead2.reserve(gpu,size_t(size)*4); CU(cuMemsetD32Async(bCausticHead2.get(),0xffffffffu,size,gpu.stream));
                bCausticNext2.reserve(gpu,size_t(entries)*4);
                offline.causticHead2=bCausticHead2.as<unsigned>(); offline.causticNext2=bCausticNext2.as<unsigned>();
                offline.causticCell2=8.f*offline.radius;
            } else { offline.causticHead2=nullptr; offline.causticNext2=nullptr; }
            // medium ones in a list as long as the vertex store (none is ever dropped while the store holds them)
            bCausticMedium.reserve(gpu,size_t(entries)*4); bCausticMediumCount.reserve(gpu,4); CU(cuMemsetD32Async(bCausticMediumCount.get(),0,1,gpu.stream));
            offline.causticMedium=bCausticMedium.as<unsigned>(); offline.causticMediumCount=bCausticMediumCount.as<unsigned>(); offline.causticMediumCapacity=entries;
            // their grid for volume merging (cell 2 mediumRadius, set by the caller), same hash size
            if (offline.mediumRadius>0.f) {
                bMediumHead.reserve(gpu,size_t(size)*4); CU(cuMemsetD32Async(bMediumHead.get(),0xffffffffu,size,gpu.stream));
                offline.mediumHead=bMediumHead.as<unsigned>(); offline.mediumCell=2.f*offline.mediumRadius;
            } else offline.mediumHead=nullptr;
        } else { offline.causticHead=nullptr; offline.causticNext=nullptr; offline.causticCount=nullptr; offline.causticMedium=nullptr; offline.causticMediumCount=nullptr; offline.causticMediumCapacity=0; offline.mediumHead=nullptr;
                 offline.causticHead2=nullptr; offline.causticNext2=nullptr; }
    };
    // caustic-only passes (bidirMode 4) store a few vertices per path at most
    const unsigned capacity=std::max(offline.vertexCapacity,unsigned(lightPaths)*(offline.bidirMode==4?2u:12u));
    const size_t vb=offline::vertexBytes();
    bVertices.reserve(gpu,size_t(capacity)*vb); bCount.reserve(gpu,4); bPathHead.reserve(gpu,size_t(lightPaths)*4);
    bPathNext.reserve(gpu,size_t(capacity)*4); bGridNext.reserve(gpu,size_t(capacity)*4);
    CU(cuMemsetD32Async(bCount.get(),0,1,gpu.stream));
    offline.vertices=bVertices.get()?reinterpret_cast<void*>(bVertices.get()):nullptr;
    offline.vertexCount=bCount.as<unsigned>(); offline.vertexCapacity=capacity;
    offline.pathHead=bPathHead.as<unsigned>(); offline.pathNext=bPathNext.as<unsigned>(); offline.gridNext=bGridNext.as<unsigned>();
    offline.lightPaths=lightPaths; offline.radius=radius; offline.gridCell=2.f*radius;
    for (int a=0;a<3;++a) offline.gridLo[a]=offline.sceneCenter[a]-offline.sceneRadius;
    grid(capacity);
    chunks(OVcmLight,lightPaths);
    // The vertex buffer must hold every light vertex of the iteration: on overflow grow it and redo the
    // light pass (its splats are discarded with the image), so no strategy silently loses vertices.
    for (int retry=0; retry<4; ++retry) {
        unsigned used=0; CU(cuMemcpyDtoHAsync(&used,bCount.get(),4,gpu.stream));
        if (offline.causticCount) CU(cuMemcpyDtoHAsync(&lastCausticPhotons,bCausticCount.get(),4,gpu.stream));
        CU(cuStreamSynchronize(gpu.stream));
        if (used<=offline.vertexCapacity) break;
        const unsigned grown=std::max(offline.vertexCapacity*2u,used+used/4u);
        bVertices.reserve(gpu,size_t(grown)*vb); bPathNext.reserve(gpu,size_t(grown)*4); bGridNext.reserve(gpu,size_t(grown)*4);
        offline.vertices=reinterpret_cast<void*>(bVertices.get()); offline.pathNext=bPathNext.as<unsigned>(); offline.gridNext=bGridNext.as<unsigned>();
        offline.vertexCapacity=grown;
        CU(cuMemsetD32Async(bCount.get(),0,1,gpu.stream));
        CU(cuMemsetD8Async(bImage.get(),0,f4,gpu.stream));
        unsigned zero=0; CU(cuMemcpyHtoDAsync(bOverflow.get()+4,&zero,4,gpu.stream));     // these drops were undone
        grid(grown);
        chunks(OVcmLight,lightPaths);
    }
    if (camera) tiles(OVcmCamera);
}

size_t Renderer::adaptiveLightFloor(size_t pixels,bool caustics) const {
    const size_t normal=std::clamp<size_t>(pixels,32768,262144);
    // The within-iteration differences include the randomized choice of beam slices.
    // Attributing all of it to camera noise starves the photon map: more photons also
    // reduce this term. Raise only the underwater PT floor, with an absolute cap.
    if (!caustics || !useWaterBeam()) return normal;
    static const int multiple=std::getenv("SPECTRALGI_BEAM_FLOOR")?
        std::clamp(std::atoi(std::getenv("SPECTRALGI_BEAM_FLOOR")),1,8):6;
    return std::max(normal,std::min<size_t>(pixels*size_t(multiple),786432));
}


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
void Renderer::adaptiveIteration() {
    const int W=offlineW, H=offlineH, pixels=W*H, it=bidirIterations;
    const size_t f4=size_t(pixels)*sizeof(F4);
    constexpr unsigned Slots=1u<<17;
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
    const bool compatible=!A.ready && A.decisions>0 && A.forced<0 && gKeys.get() && A.tilesX==(W+15)/16 && A.tilesY==(H+15)/16;
    const bool warm=compatible && adaptiveWarm==1, keepGuides=compatible && adaptiveWarm==2;
    if (warm) {
        AdaptiveState keep=std::move(A);
        A=AdaptiveState{};
        A.ready=true; A.warm=true; A.start=it; A.nextBuild=it+1; A.imageIterations=0;
        A.tilesX=keep.tilesX; A.tilesY=keep.tilesY; A.mode=std::move(keep.mode); A.k=std::move(keep.k);
        A.cPT=keep.cPT; A.cBD=keep.cBD; A.caustics=keep.caustics; A.causticPhotons=keep.causticPhotons;
        A.cCausticPath=keep.cCausticPath; A.msFullPass=keep.msFullPass; A.fullPaths=keep.fullPaths; A.cBDcam=keep.cBDcam;
        A.decisions=keep.decisions; A.discAlpha=keep.discAlpha; A.period=8; A.nextMeasure=8; A.log=keep.log;
        A.cOverhead=keep.cOverhead;
        const size_t T0=size_t(A.tilesX)*A.tilesY;
        A.ptIters.assign(T0,0.0); A.ptInvK.assign(T0,0.0);
        CU(cuMemsetD32Async(gCand.get(),0,size_t(2)*pixels*CAND_STRIDE,gpu.stream));
        gPhot.reserve(gpu,size_t(pixels)*PHOTON_STATS*4); CU(cuMemsetD32Async(gPhot.get(),0,size_t(pixels)*PHOTON_STATS,gpu.stream));
        CU(cuMemsetD32Async(gTileMom.get(),0,T0*2*ADAPT_MOMENTS,gpu.stream));
        A.lightPaths=keep.lightPaths;
        CU(cuMemsetD8Async(bImage.get(),0,f4,gpu.stream));
    }
    if (!A.ready) {
        const int resumedImage=it>0?int(offline.pass):0;      // a resumed job keeps counting its image iterations
        const float keptDisc=A.discAlpha;
        A=AdaptiveState{};
        A.ready=true; A.start=it; A.nextBuild=it+1; A.imageIterations=resumedImage;
        // A resumed job continues the merging radius schedule (one merging pass per iteration, near enough: the radius
        // keeps shrinking across pauses, so the estimate stays consistent; restarting it put large-radius blur into
        // every resumed segment).
        A.vcmIterations=it;
        // tests: 2 all PT (with caustic merging), 5 all PT without it, 3 / 4 all bidirectional (BPT-style / VCM)
        if (offline.adaptiveMerging>=2) A.forced=offline.adaptiveMerging==2 || offline.adaptiveMerging==5?0:1;
        A.tilesX=(W+15)/16; A.tilesY=(H+15)/16;
        const int T=A.tilesX*A.tilesY;
        A.mode.assign(size_t(T),1); A.k.assign(size_t(T),1);
        A.ptIters.assign(size_t(T),0.0); A.ptInvK.assign(size_t(T),0.0);
        if (!keepGuides) {
        gKeys.reserve(gpu,Slots*4); CU(cuMemsetD32Async(gKeys.get(),0,Slots,gpu.stream));
        for (Buffer* b : {&gAccC,&gAccL,&gAccP}) { b->reserve(gpu,size_t(Slots)*GUIDE_STRIDE*4); CU(cuMemsetD32Async(b->get(),0,size_t(Slots)*GUIDE_STRIDE,gpu.stream)); }
        for (Buffer* b : {&gProbC,&gProbL}) { b->reserve(gpu,size_t(Slots)*GUIDE_BINS*4); CU(cuMemsetD32Async(b->get(),0,size_t(Slots)*GUIDE_BINS,gpu.stream)); }
        const float one=1.f; unsigned oneBits; std::memcpy(&oneBits,&one,4);
        for (Buffer* b : {&gAlphaC,&gAlphaL}) { b->reserve(gpu,Slots*4); CU(cuMemsetD32Async(b->get(),oneBits,Slots,gpu.stream)); }
        gImp.reserve(gpu,Slots*4); CU(cuMemsetD32Async(gImp.get(),0,Slots,gpu.stream));
        gDiscAcc.reserve(gpu,GUIDE_DISC*GUIDE_DISC*4); CU(cuMemsetD32Async(gDiscAcc.get(),0,GUIDE_DISC*GUIDE_DISC,gpu.stream));
        }
        gDiscProb.reserve(gpu,GUIDE_DISC*GUIDE_DISC*4);
        gCand.reserve(gpu,size_t(2)*pixels*CAND_STRIDE*4); CU(cuMemsetD32Async(gCand.get(),0,size_t(2)*pixels*CAND_STRIDE,gpu.stream));
        gPhot.reserve(gpu,size_t(pixels)*PHOTON_STATS*4); CU(cuMemsetD32Async(gPhot.get(),0,size_t(pixels)*PHOTON_STATS,gpu.stream));
        gTileMom.reserve(gpu,size_t(T)*2*ADAPT_MOMENTS*4); CU(cuMemsetD32Async(gTileMom.get(),0,size_t(T)*2*ADAPT_MOMENTS,gpu.stream));
        gTileMode.reserve(gpu,size_t(T)); gTileK.reserve(gpu,size_t(T)); gTileList.reserve(gpu,size_t(T)*4); gTileStats.reserve(gpu,size_t(T)*ADAPT_STATS*4);
        gTileRel.reserve(gpu,size_t(T)*4);
        gPtScratch.reserve(gpu,4*f4);        // per pixel: running sums of the path tracer's k samples (__raygen__tilePT)
        bImage.reserve(gpu,f4); CU(cuMemsetD8Async(bImage.get(),0,f4,gpu.stream));
        A.discAlpha=keepGuides?keptDisc:1.f;
    }
    offline.discAlpha=A.discAlpha;       // (offlineBegin replaces the whole parameter block)
    const int T=A.tilesX*A.tilesY, local=it-A.start;
    offline.guideKeys=gKeys.as<unsigned>(); offline.guideMask=Slots-1;
    offline.guideAccC=gAccC.as<float>(); offline.guideAccL=gAccL.as<float>(); offline.guideAccP=gAccP.as<float>();
    offline.guideProbC=gProbC.as<float>(); offline.guideProbL=gProbL.as<float>();
    offline.guideAlphaC=gAlphaC.as<float>(); offline.guideAlphaL=gAlphaL.as<float>(); offline.guideImp=gImp.as<float>();
    offline.discAcc=gDiscAcc.as<float>(); offline.discProb=offline.discAlpha<1.f?gDiscProb.as<float>():nullptr;
    offline.candStats=gCand.as<float>(); offline.tileStats=gTileStats.as<float>(); offline.tileMoments=gTileMom.as<float>();
    offline.photonStats=gPhot.as<float>(); offline.ptScratch=gPtScratch.as<F4>();
    offline.tileRel=A.decisions>0?gTileRel.as<float>():nullptr;      // relMSE weights once tile brightness is known
    // diagnostics (SPECTRALGI_ADAPT_DIAG): 1 no directional guides, 2 no sun-disc guiding
    static const int adaptDiag=std::getenv("SPECTRALGI_ADAPT_DIAG")?std::atoi(std::getenv("SPECTRALGI_ADAPT_DIAG")):0;
    offline.guide=(adaptDiag&1)?0:1; offline.guideTrain=local<256?1:0; offline.ptTrainLight=0;   // importons only from bidirectional pixels
    // Path-traced guide training (SPECTRALGI_GUIDE_MODE): 0 mean (default), 1 second moment (variance-aware, Rath et al.
    // 2020), 2 second moment without the throughput factor; all with the relMSE weight. Measured (median per-pixel error,
    // equal time): room mean .029 / second moment .033-.0335, pools equal: with the caustic light owned by the photon
    // estimators the guide only sees smooth indirect light, which the square root flattens.
    static const int guideMode=std::getenv("SPECTRALGI_GUIDE_MODE")?std::atoi(std::getenv("SPECTRALGI_GUIDE_MODE")):0;
    offline.guideSecondMoment=guideMode;
    static const int ptcOff=std::getenv("SPECTRALGI_PTC_OFF")?std::atoi(std::getenv("SPECTRALGI_PTC_OFF")):0;
    offline.ptcOff=ptcOff;
    offline.image=bImage.as<F4>();
    offline.tilesX=A.tilesX; offline.tilesY=A.tilesY;
    // camera-chain wavelength reconnection: per-pixel splat and own-estimate images (cleared by every fold). Its program
    // costs ~13% per path-traced sample where nothing reconnects (fogged cellar), and the light paths' extra splitting
    // serves nobody there: after 4 path-traced samples per pixel, a job whose samples reconnected less than 0.5% of the
    // time runs without it (water seen from air with water dispersion is all it handles)
    static const double reconPerTile=std::getenv("SPECTRALGI_RECON_TILE")?std::atof(std::getenv("SPECTRALGI_RECON_TILE")):-1.0;
    if (A.reconSetting<0) A.reconSetting=offline.reconnect;
    offline.reconnect=A.reconOff?0:A.reconSetting;
    if (offline.reconnect) {
        if (bReconImage.size()<2*f4) {        // splats of the even and of the odd samples (reconFold: within variance)
            bReconImage.reserve(gpu,2*f4); bReconOwn.reserve(gpu,f4);
            CU(cuMemsetD8Async(bReconImage.get(),0,2*f4,gpu.stream)); CU(cuMemsetD8Async(bReconOwn.get(),0,f4,gpu.stream));
        }
        offline.reconImage=bReconImage.as<F4>(); offline.reconOwn=bReconOwn.as<F4>();
        // counters (recon.cuh reconStat): [1] reconnected samples decides the share; all of them with SPECTRALGI_RECON_STATS
        if (bReconStats.size()<32) bReconStats.reserve(gpu,32);
        if (!A.reconCounting) { CU(cuMemsetD8Async(bReconStats.get(),0,32,gpu.stream)); A.reconCounting=true; }
        static const bool stats=std::getenv("SPECTRALGI_RECON_STATS")!=nullptr;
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
    std::vector<unsigned char> mode(static_cast<size_t>(T)), k(static_cast<size_t>(T),1);
    bool measuring=false, decideAfter=false;
    // Measuring iterations add nothing to the image (their samples only feed the statistics), so a sample budget is a
    // fixed number of image iterations however the schedule below adapts. Path tracing is measured with 2 samples per
    // pixel: their spread within the iteration separates the per-sample variance from the shared part (wavelengths,
    // photons), which decides how many samples per iteration pay off.
    if (A.forced>=0) {
        std::fill(mode.begin(),mode.end(),(unsigned char)A.forced);
        static const int kForce=std::getenv("SPECTRALGI_ADAPT_KFORCE")?std::clamp(std::atoi(std::getenv("SPECTRALGI_ADAPT_KFORCE")),1,ADAPT_MAX_K):1;   // tests
        std::fill(k.begin(),k.end(),(unsigned char)kForce);
    }
    else if (!A.warm && local<4) { std::fill(mode.begin(),mode.end(),(unsigned char)1); measuring=true; }
    else if (!A.warm && local<20) { std::fill(mode.begin(),mode.end(),(unsigned char)0); std::fill(k.begin(),k.end(),(unsigned char)2); measuring=true; decideAfter=local==19; }
    else if (!A.warm && local>=A.nextMeasure) {
        measuring=true;
        A.nextMeasure=local+1+A.period;
        for (int t=0;t<T;++t) {
            const int tx=t%A.tilesX, ty=t/A.tilesX;
            mode[size_t(t)]=((tx+ty)&1)==A.parity?(unsigned char)(1-A.mode[size_t(t)]):(unsigned char)2;
            k[size_t(t)]=2;
        }
        decideAfter=A.parity==1; A.parity^=1;
    } else { mode=A.mode; k=A.k; }
    for (int t=0;t<T;++t) {
        if (mode[size_t(t)]!=0) k[size_t(t)]=1;
        else { A.ptIters[size_t(t)]+=1.0; A.ptInvK[size_t(t)]+=1.0/std::max(1,int(k[size_t(t)])); }
    }
    auto tilePixels=[&](int t) { return double(std::min(16,W-16*(t%A.tilesX))*std::min(16,H-16*(t/A.tilesX))); };
    std::vector<unsigned> listPT, listBD;
    // Count the live pixels of edge tiles, not padded launch threads. Camera
    // costs feed both the mode decision and the per-tile sample count.
    double ptSamples=0, ptPixels=0, bdPixels=0;
    for (int t=0;t<T;++t) {
        if (mode[size_t(t)]==0) {
            listPT.push_back(unsigned(t)); ptPixels+=tilePixels(t); ptSamples+=tilePixels(t)*k[size_t(t)];
            if (offline.reconTileCount) A.reconTileSamples[size_t(t)]+=double(k[size_t(t)])*tilePixels(t);
        }
        else if (mode[size_t(t)]==1) { listBD.push_back(unsigned(t)); bdPixels+=tilePixels(t); }
    }
    // path-traced tiles: those that run the wavelength reconnection first, then the plain ones; each group by samples per
    // pixel, most first (the launch of sample j covers the prefix of the group's tiles with k > j)
    auto runsRecon=[&](unsigned t) { return offline.reconImage!=nullptr && (!offline.tileRecon || A.reconTile[t]!=0); };
    std::stable_sort(listPT.begin(),listPT.end(),[&](unsigned a,unsigned b) { const bool ra=runsRecon(a), rb=runsRecon(b); return ra!=rb?ra:k[a]>k[b]; });
    const size_t nRecon=size_t(std::count_if(listPT.begin(),listPT.end(),runsRecon));
    std::vector<unsigned> listPTj[2];       // tiles per sample index: [0] with the reconnection, [1] plain
    for (size_t i=0;i<listPT.size();++i) {
        auto& v=listPTj[i<nRecon?0:1];
        for (int j=0;j<int(k[listPT[i]]);++j) { if (int(v.size())<=j) v.push_back(0); ++v[size_t(j)]; }
    }
    std::vector<unsigned> lists(listPT); lists.insert(lists.end(),listBD.begin(),listBD.end());
    // upload only what changed (most image iterations repeat the previous tile setup)
    if (mode!=A.lastMode || k!=A.lastK || A.listsDirty) {
        upload(gTileMode,mode.data(),mode.size()); upload(gTileK,k.data(),k.size());
        if (!lists.empty()) upload(gTileList,lists.data(),lists.size()*4);
        A.lastMode=mode; A.lastK=k; A.listsDirty=false;
    }
    offline.tileMode=gTileMode.as<unsigned char>(); offline.tileK=gTileK.as<unsigned char>();
    offline.measureOnly=measuring?1:0;
    // ---- caustic merging in path-traced tiles (consistent setting; forced 2 = all PT with it, 5 = all PT without)
    const bool consistent=offline.adaptiveMerging==1 || offline.adaptiveMerging==2 || offline.adaptiveMerging==4;
    const bool causticAllowed=offline.adaptiveMerging==1 || offline.adaptiveMerging==2;
    if (causticAllowed && (local==0 || (!A.caustics && local%64==0))) { A.caustics=true; A.causticEmpty=0; }
    const bool ptCaustics=causticAllowed && A.caustics && !listPT.empty();
    offline.ptCaustics=ptCaustics?1:0;
    offline.causticOwned=consistent?1:0;
    // ---- launches, timed: light pass (shared by bidirectional tiles and the PT tiles' caustic merging), PT, bidirectional
    CUevent ev[5]{}, evGroup{};             // evGroup: after the path-traced tiles with the reconnection
    for (auto& e : ev) CU(cuEventCreate(&e,CU_EVENT_DEFAULT));
    CU(cuEventCreate(&evGroup,CU_EVENT_DEFAULT));
    CU(cuEventRecord(ev[0],gpu.stream));
    const size_t mergePixels=size_t(bdPixels+(ptCaustics?ptPixels:0.0));
    // Light paths per pass: start at the camera-specific floor, until adaptiveDecide chooses a count
    // for the path-traced tiles' photon estimators (bidirectional tiles keep at least the per-pixel count);
    // SPECTRALGI_LIGHT_SCALE scales it (tests), SPECTRALGI_LIGHT_FIXED=1 keeps the per-pixel rule (A/B tests)
    static const double lightScale=std::getenv("SPECTRALGI_LIGHT_SCALE")?std::atof(std::getenv("SPECTRALGI_LIGHT_SCALE")):1.0;
    const size_t perPixel=adaptiveLightFloor(mergePixels,ptCaustics);
    const size_t chosen=A.lightPaths>0?std::max<size_t>(size_t(A.lightPaths),perPixel):perPixel;
    const int passPaths=int(std::clamp<double>(double(chosen)*lightScale,4096.0,1048576.0));
    if (ptCaustics && !listPT.empty()) { A.invNSum+=65536.0/passPaths; ++A.invNCount; }
    if (!listBD.empty() || ptCaustics) {
        offline.bidirMode=listBD.empty()?4:offline.adaptiveMerging==0 || offline.adaptiveMerging==3?3:1;
        const float radius=offline.mergeRadius*std::pow(float(A.vcmIterations+1),.5f*(offline.mergeAlpha-1.f));
        // volume merging (water vertices of PT tiles): 3x the surface radius, shrinking as a 3D kernel (r^3 ~ i^(alpha-1))
        // 6 (2026-11-29; was 3): coast view at 60 s, twin relMSE 3: .0365, 4: .0273, 6: .0213, 12: .0161 with the same
        // regional means; larger radii shrink slowly (i^((alpha-1)/3)) and keep shafts of light blurred longer
        // Broaden very small underwater kernels, up to a half-block at iteration one.
        // Preserve already larger user radii and the same decreasing radius schedule.
        static const float overrideScale=std::getenv("SPECTRALGI_VOL_SCALE")?float(std::atof(std::getenv("SPECTRALGI_VOL_SCALE"))):0.f;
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
    CU(cuEventRecord(ev[1],gpu.stream));
    if (!listPT.empty()) {
        // one launch per sample index (each thread takes ONE sample): with all k samples in one thread's loop, threads
        // raced into their next sample while others were deep in the previous one, and the large reconnection block ran
        // with few active lanes (coast, all tiles path-traced: per-sample cost x1.53 at k = 2, x1.95 at k = 4 with the
        // reconnection, x1.18 at k = 2 without it). Group 0: tiles with the reconnection, 1: plain tiles.
        for (int g=0;g<2;++g) {
            offline.tileList=gTileList.as<unsigned>()+(g?nRecon:0);
            for (size_t j=0;j<listPTj[g].size();++j) {
                offline.ptSample=int(j);
                launchOffline3(g==0?OTilePTRecon:OTilePT,16,16,listPTj[g][j]);
            }
            if (g==0) CU(cuEventRecord(evGroup,gpu.stream));
        }
        offline.ptSample=0;
        if (offline.reconImage) launchOffline(OReconFold,unsigned(W),unsigned(H));   // reconnected lanes -> estimates
    }
    CU(cuEventRecord(ev[2],gpu.stream));
    if (!listBD.empty()) {
        offline.tileList=gTileList.as<unsigned>()+listPT.size();
        launchOffline3(OTileBidir,16,16,unsigned(listBD.size()));
    }
    CU(cuEventRecord(ev[3],gpu.stream));
    launchOffline(OAccumulate,unsigned(W),unsigned(H));
    launchOffline(OTileFold,unsigned(T),1);            // per-iteration tile means -> their moments
    CU(cuEventRecord(ev[4],gpu.stream)); CU(cuEventSynchronize(ev[4]));
    float msLight=0, msPT=0, msBD=0, msAll=0;
    CU(cuEventElapsedTime(&msLight,ev[0],ev[1])); CU(cuEventElapsedTime(&msPT,ev[1],ev[2])); CU(cuEventElapsedTime(&msBD,ev[2],ev[3]));
    CU(cuEventElapsedTime(&msAll,ev[0],ev[4]));
    // the path-traced tiles with the reconnection separately (their launches and samples; the rest is the plain tiles
    // and the fold)
    float msRecon=0; double reconSamples=0;
    if (!listPT.empty()) {
        CU(cuEventElapsedTime(&msRecon,ev[1],evGroup));
        for (size_t i=0;i<nRecon;++i) reconSamples+=tilePixels(int(listPT[i]))*k[listPT[i]];
    }
    A.msGpu=msAll;
    if (measuring) { A.sumMeasureGpu+=msAll; ++A.timedMeasure; }
    else { A.sumLight+=msLight; A.sumPT+=msPT; A.sumBD+=msBD; A.sumGpu+=msAll; A.sumRecon+=msRecon; ++A.timedImage; }
    A.sumOverhead+=A.cOverhead;
    for (auto& e : ev) cuEventDestroy(e);
    cuEventDestroy(evGroup);
    offline.ptCaustics=0;
    auto ema=[](double& v,double x) { v=v>0?.8*v+.2*x:x; };
    // The light pass is charged to the pixels it serves, each mode at the cost of what it needs: path-traced tiles a
    // caustic-only pass (measured whenever one runs alone, per light path), bidirectional tiles the rest of the full
    // pass. (Charging by pixel share made a measuring iteration's full VCM pass for two bidirectional tiles look like
    // path-tracing cost: PT measured 2.3x its real per-sample cost and lost every decision.)
    if (ptCaustics && listBD.empty() && msLight>0) ema(A.cCausticPath,msLight/passPaths);
    double ptLight=0;
    if (ptCaustics) ptLight=listBD.empty()?msLight:std::min<double>(msLight,A.cCausticPath*passPaths*ptPixels/double(mergePixels));
    const double bdLight=std::max(0.0,double(msLight)-ptLight);
    const double bdShare=msLight>0?bdLight/msLight:0.0;
    // costs per sample only from launches over enough tiles: a launch over a handful of tiles is dominated by its
    // fixed overhead (6 PT tiles measured 5x the per-sample cost of a full-frame PT launch)
    const size_t minTiles=std::min<size_t>(size_t(T),std::max<size_t>(8,size_t(T)/8));
    // (camera samples only: the caustic light pass is a per-iteration cost of the PT tiles, shared by their k samples)
    if (ptSamples>0 && listPT.size()>=minTiles) ema(A.cPT,msPT/ptSamples);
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
                    if (n>=2.0*tilePixels(t)) { A.reconTile[size_t(t)]=double(cnt[size_t(t)])>=reconPerTile*n && cnt[size_t(t)]>0?1:0; qualified+=A.reconTile[size_t(t)]; }
                    A.reconTiles+=A.reconTile[size_t(t)];
                }
                A.reconOff=qualified==0;
                if (A.reconOff) A.reconTiles=0;
                else { upload(bReconTile,A.reconTile.data(),size_t(T)); A.listsDirty=true; }
            }
            std::fprintf(stderr,"[SpectralGI] adaptive: %.2f%% of the path-traced samples reconnected - wavelength reconnection %s %d of %d tiles\n",
                         100.0*A.reconShare,A.reconOff?"off for this job:":"in",A.reconTiles,T);
        }
    }
    static const bool debugIt=std::getenv("SPECTRALGI_ADAPT_DEBUG")!=nullptr;
    if (debugIt && (measuring || A.imageIterations%32==0))
        std::fprintf(stderr,"[SpectralGI] adaptive it %d%s: light %.2f ms (%d paths), PT %.2f ms (%zu tiles, %.0f samples, %.4g us each; reconnection %.2f ms, %zu tiles, %.0f samples, %.4g us each), BD %.2f ms (%zu tiles), all %.2f ms, cPT %.4g us\n",
                     local,measuring?" (measuring)":"",msLight,passPaths,msPT,listPT.size(),ptSamples,ptSamples>0?1e3*msPT/ptSamples:0.0,
                     msRecon,nRecon,reconSamples,reconSamples>0?1e3*msRecon/reconSamples:0.0,msBD,listBD.size(),msAll,A.cPT*1e3);
    if (!listBD.empty() && listBD.size()>=minTiles) {
        ema(A.cBD,(msBD+msLight*bdShare)/bdPixels);
        ema(A.cBDcam,msBD/bdPixels);
    }
    if (!listBD.empty() && msLight>0) { ema(A.msFullPass,msLight); A.fullPaths=passPaths; }
    offline.measureOnly=0; offline.tileList=nullptr;
    if (!measuring) A.imageIterations++;
    // ---- guides for the next iterations (frozen until then)
    if (offline.guideTrain && it+1>=A.nextBuild) {
        A.nextBuild=local<16?it+2:it+9;
        const unsigned chunk=1u<<16;
        for (unsigned base=0;base<Slots;base+=chunk) { offline.tileX=int(base); launchOffline(OGuideBuild,chunk,1); }
        // sun disc: CDF over the bins inside the disc (uniform floor) when enough light paths were scored
        std::vector<float> acc(GUIDE_DISC*GUIDE_DISC);
        CU(cuMemcpyDtoHAsync(acc.data(),gDiscAcc.get(),acc.size()*4,gpu.stream)); CU(cuStreamSynchronize(gpu.stream));
        double total=0; int inside=0, scored=0;
        auto in=[](int b) { const float x=-1.f+2.f*(b%GUIDE_DISC+.5f)/GUIDE_DISC, y=-1.f+2.f*(b/GUIDE_DISC+.5f)/GUIDE_DISC; return x*x+y*y<=1.f; };
        for (int b=0;b<GUIDE_DISC*GUIDE_DISC;++b) { if (in(b)) { ++inside; total+=acc[size_t(b)]; scored+=acc[size_t(b)]>0.f; } }
        if (total>0 && scored>=16) {
            std::vector<float> cdf(acc.size()); double c=0;
            for (int b=0;b<GUIDE_DISC*GUIDE_DISC;++b) {
                if (in(b)) c+=(1.0-GUIDE_FLOOR)*acc[size_t(b)]/total+GUIDE_FLOOR/inside;
                cdf[size_t(b)]=float(c);
            }
            for (float& v : cdf) v=float(v/c);
            upload(gDiscProb,cdf.data(),cdf.size()*4);
            if (!(adaptDiag&2)) offline.discAlpha=A.discAlpha=.3f;
        }
    }
    if (decideAfter) adaptiveDecide();
}
std::string Renderer::adaptiveSummary() const {
    if (offline.integrator!=7 || !adaptive.ready) return std::string();
    const AdaptiveState& A=adaptive;
    int bd=0; double kSum=0; int pt=0;
    for (size_t t=0;t<A.mode.size();++t) {
        const int m=A.forced>=0?A.forced:A.mode[t];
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
                    if (A.forced>=0?A.forced:A.mode[t]) std::fprintf(f,"B "); else std::fprintf(f,"%d ",int(A.k[t]));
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
                      " %d measuring iterations, %.1f ms GPU each (%.1f%% of GPU time)",
                      A.sumGpu/n,A.sumLight/n,A.sumPT/n,A.sumRecon/n,A.sumBD/n,all>0?A.sumOverhead/all:0.0,A.timedMeasure,
                      A.timedMeasure?A.sumMeasureGpu/A.timedMeasure:0.0,100.0*A.sumMeasureGpu/std::max(1e-9,A.sumMeasureGpu+A.sumGpu));
    }
    char recon[160]="";
    if (A.reconSetting>0) {
        if (A.reconShare<0) std::snprintf(recon,sizeof(recon),"; wavelength reconnection on (share not measured yet)");
        else if (A.reconOff) std::snprintf(recon,sizeof(recon),"; wavelength reconnection off (%.1f%% of path-traced samples reconnected)",100.0*A.reconShare);
        else std::snprintf(recon,sizeof(recon),"; wavelength reconnection in %d of %d tiles (%.1f%% of path-traced samples reconnected)",
                           A.reconTiles,A.tilesX*A.tilesY,100.0*A.reconShare);
    }
    return std::string(line)+(A.log.empty()?"no decision yet":A.log)+times+recon;
}
void Renderer::adaptiveDecide() {
    AdaptiveState& A=adaptive;
    const int T=A.tilesX*A.tilesY;
    launchOffline(OTileStats,unsigned(T),1);
    std::vector<float> s(size_t(T)*ADAPT_STATS);
    CU(cuMemcpyDtoHAsync(s.data(),gTileStats.get(),s.size()*4,gpu.stream)); CU(cuStreamSynchronize(gpu.stream));
    {   // relMSE weights of the guide training: 1 / tile brightness, floored at 5% of the mean tile brightness
        double mean=0; int n=0;
        for (int t=0;t<T;++t) { const float m=s[ADAPT_STATS*size_t(t)+4]; if (m>0.f && std::isfinite(m)) { mean+=m; ++n; } }
        mean=n?mean/n:0.0;
        std::vector<float> rel(size_t(T),1.f);
        if (mean>0) for (int t=0;t<T;++t) {
            const double m=s[ADAPT_STATS*size_t(t)+4];
            rel[size_t(t)]=float(mean/std::max(std::isfinite(m)?m:0.0,.05*mean));   // relative to the mean (O(1) values)
        }
        upload(gTileRel,rel.data(),rel.size()*4);
    }
    if (!(A.cPT>0) || !(A.cBD>0)) return;
    // ---- Joint allocation (v3). Per iteration the image's error is R = sum over tiles of R_t (relative MSE of one
    // iteration estimate, summed over the tile's pixels) and its cost C = fixed overhead + sum of tile costs; at a fixed
    // render time the error is ~ R C. A tile's choice changes R C by about C dR + R dC, so each tile takes the option with
    // the smaller R_t / R + c_t / C, and the path tracer's samples per iteration minimise V_Z + V_e / k against
    // k x (sample cost): k = sqrt(V_e C / (R c_sample)) - the shared part V_Z of its variance (the iteration's
    // wavelengths, photons, splats) is not reduced by more samples, the fixed costs are amortised by them. One rule for
    // every mix of tiles (the old k rule switched between two formulas at 10% bidirectional tiles and jumped there).
    // The light pass is a per-iteration cost of N light paths (caustic-only rate) and the photon estimators' share of
    // the path tracer's shared variance is A / N (per tile, measured: __raygen__tileStats [15], N in units of 65536):
    // N is chosen with the tiles, minimising the same (sum R)(C) (v4; before, one light path per merging pixel - the
    // pass took ~5% of an iteration and doubling it cut the relMSE of a sunlit sea by a third).
    const double fullExtra=A.msFullPass>0?std::max(0.0,A.msFullPass-(A.caustics?A.cCausticPath*A.fullPaths:0.0)):0.0;
    static const bool lightFixed=std::getenv("SPECTRALGI_LIGHT_FIXED")&&std::atoi(std::getenv("SPECTRALGI_LIGHT_FIXED"))!=0;
    const bool chooseN=A.caustics && A.cCausticPath>0 && A.invNCount>0 && !lightFixed;
    const double cUnit=A.cCausticPath*65536.0;                       // ms per 65536 light paths
    const double invN=A.invNCount>0?A.invNSum/A.invNCount:1.0;       // mean 65536 / N of the measured iterations
    const double pathFloor=double(adaptiveLightFloor(size_t(offlineW)*offlineH,A.caustics));
    double Nsel=(A.lightPaths>0?A.lightPaths:pathFloor)/65536.0;
    struct Model { bool ptOk, bdOk, valid; double VZ, Ve, RBD, P, Aph; };
    std::vector<Model> md(static_cast<size_t>(T));
    for (int t=0;t<T;++t) {
        const float* v=s.data()+ADAPT_STATS*size_t(t);
        Model& m=md[size_t(t)];
        m.P=std::max(1.0,double(v[14]));
        const double relPT=v[0], relBD=v[1], nPT=v[2], nBD=v[3];
        // at least 4 measured iterations per pixel in BOTH modes: with 1-2 (a warm-started frame's first measuring
        // iterations) the mean test below fired at random and flipped hundreds of tiles back and forth
        m.valid=nPT>=4 && nBD>=4 && relPT>=0 && relBD>=0 && std::isfinite(relPT) && std::isfinite(relBD);
        const double iters=A.ptIters[size_t(t)], invK=iters>0?A.ptInvK[size_t(t)]/iters:1.0;
        // per-sample (within-iteration) and shared parts of the path tracer's iteration variance
        m.Ve=v[12]>0 && std::isfinite(v[12])?double(v[12]):std::max(0.0,relPT)/std::max(1e-6,invK);
        m.VZ=std::max(0.0,relPT-m.Ve*invK);
        // the photon part of the shared variance (A / N), the rest (wavelengths, ...) does not depend on N
        m.Aph=chooseN && std::isfinite(v[15])?std::min(double(v[15]),m.VZ/invN):0.0;
        m.VZ=std::max(0.0,m.VZ-m.Aph*invN);
        m.RBD=std::max(0.0,relBD);
        m.ptOk=m.bdOk=true;
        if (!m.valid) continue;
        // Means must agree within their errors (standard errors from the spread of per-iteration TILE means: pixels
        // of a tile share wavelengths and photons); the mode significantly darker (z > 3) is missing rare large
        // contributions, so its variance is not to be trusted: it is out for this decision ...
        const double z=(double(v[6])-v[5])/std::sqrt(std::max(1e-30,double(v[7])+v[8]));
        // ... by more than 5% (a merging radius blurs light by a few percent, which is not missing light)
        const double gap=std::abs(double(v[6])-v[5]), scale=.05*std::max<double>(std::max(v[5],v[6]),1e-12);
        // "Path tracing darker" is evidence of missing light only against an unbiased bidirectional mode (the unbiased
        // setting's BPT-style tiles) or while the PT tiles merge no caustic photons. With merging, bidirectional tiles are
        // VCM, whose blur brightens dark tiles next to bright caustics, and the PT tiles own the caustic paths through
        // their photon estimators: 240 s references (forced PT / BPT / VCM, cherry grove + aquarium, 2026-12-04) put the
        // truth at the PT tile mean in all 8 tiles the test had flagged (VCM up to +33%), and each flagged tile cost a
        // full VCM light pass per iteration (image error +5%).
        const bool ptDarkTest=!(offline.adaptiveMerging==1 && A.caustics);
        if (z>3 && gap>scale) { if (ptDarkTest) m.ptOk=false; }
        else if (z<-3 && gap>scale) m.bdOk=false;
        // (v[9], v[10]: dominance of the largest sample in the second moment; measured, not used: it also flagged the
        // moderately heavy-tailed indirect light of a sunlit room, where path tracing is the best choice)
        // caustics: more than 10% of the tile's light merged from photons that passed a specular event since they were
        // emitted, while the PT tiles do not merge caustic photons themselves (none found): the path tracer reaches
        // that light only by hitting a small source through the specular chain (heavy tails few samples do not show)
        if (offline.adaptiveMerging==1 && v[11]>.1f && !A.caustics) m.ptOk=false;
        // path tracing has to prove itself with at least 16 samples per pixel (its heavy tails hide in few samples)
        if (v[13]<16) m.ptOk=m.ptOk && A.mode[size_t(t)]==0;
    }
    static const bool debugModel=std::getenv("SPECTRALGI_ADAPT_DEBUG")!=nullptr;
    if (debugModel) {
        double sVZ=0, sVe=0, sA=0, sBD=0, sRel=0; int nv=0, nOkPT=0, nOkBD=0;
        for (int t=0;t<T;++t) {
            const Model& m=md[size_t(t)]; const float* v=s.data()+ADAPT_STATS*size_t(t);
            sVZ+=m.VZ; sVe+=m.Ve; sA+=m.Aph; sBD+=m.RBD; sRel+=v[0]; nv+=m.valid; nOkPT+=m.ptOk; nOkBD+=m.bdOk;
        }
        std::fprintf(stderr,"[SpectralGI] adaptive model: sum relPT %.4g = VZ %.4g + Ve/k (Ve %.4g) + photon A %.4g / N; sum RBD %.4g; valid %d, PT ok %d, BD ok %d; cPT %.4g us, cBD %.4g us, overhead %.3g ms\n",
                     sRel,sVZ,sVe,sA,sBD,nv,nOkPT,nOkBD,A.cPT*1e3,A.cBD*1e3,A.cOverhead);
    }
    std::vector<unsigned char> mode=A.mode; std::vector<double> kk(static_cast<size_t>(T),1.0);
    for (int t=0;t<T;++t) kk[size_t(t)]=std::max(1,int(A.k[size_t(t)]));
    auto ptVar=[&](int t,double k) { return md[size_t(t)].VZ+md[size_t(t)].Aph/Nsel+md[size_t(t)].Ve/k; };
    const double lightFallback=A.caustics && !chooseN?A.cCausticPath:0.0;   // per PT pixel while N is not chosen
    auto ptCost=[&](int t,double k) { return md[size_t(t)].P*(k*A.cPT+lightFallback); };
    int toBD=0, toPT=0;
    for (int round=0;round<4;++round) {
        double pixelsBD=0; int nPT=0;
        for (int t=0;t<T;++t) { if (mode[size_t(t)]) pixelsBD+=md[size_t(t)].P; else ++nPT; }
        // bidirectional cost per pixel with the full light pass's FIXED extra cost (over a caustic-only pass) shared by
        // the bidirectional tiles there are: a handful of them must pay for a whole VCM light pass every iteration
        const double cBD=A.cBDcam>0 && A.msFullPass>0?std::max(A.cBD,A.cBDcam+fullExtra/(pixelsBD>0?pixelsBD:std::min(256.0,double(offlineW)*offlineH))):A.cBD;
        // light paths: minimise (R_rest + A / N)(C_rest + cUnit N) over N (units of 65536: 0.5 .. 16)
        if (chooseN && nPT>0) {
            double Rrest=0, Aall=0, Crest=A.cOverhead;
            for (int t=0;t<T;++t) {
                if (mode[size_t(t)]==0) { const Model& m=md[size_t(t)]; Rrest+=m.VZ+m.Ve/kk[size_t(t)]; Aall+=m.Aph; Crest+=ptCost(t,kk[size_t(t)]); }
                else { Rrest+=md[size_t(t)].RBD; Crest+=md[size_t(t)].P*cBD; }
            }
            auto score=[&](double n) { return (Rrest+Aall/n)*(Crest+cUnit*n); };
            // never fewer than one light path per merging pixel (the rule before v4): measured on real scenes the photon
            // part was 2-5% of the path tracer's iteration variance (its sun-glint tails dominate), so the cheap count
            // only went down; more paths pay off where caustic photons carry the image (pools, glass)
            const double nMin=pathFloor/65536.0;
            Nsel=std::max(Nsel,nMin);
            static const bool debugN=std::getenv("SPECTRALGI_ADAPT_DEBUG")!=nullptr;
            if (debugN && round==0) std::fprintf(stderr,"[SpectralGI] adaptive N model: Rrest %.4g, A %.4g (A/N %.4g at N %.3g), C rest %.4g ms, light %.4g ms per unit, invN %.4g\n",
                                                  Rrest,Aall,Aall/Nsel,Nsel,Crest,cUnit,invN);
            double best=Nsel, bestScore=score(Nsel);
            for (int j=-2;j<=8;++j) {
                const double n=std::ldexp(1.0,j)*.5;              // 0.125 .. 128 x 0.5 -> clamped below
                if (n<nMin || n>16.0) continue;
                const double sc=score(n);
                if (sc<bestScore*.97) { best=n; bestScore=sc; }       // 3% hysteresis against the count in force
            }
            Nsel=best;
        }
        double R=0, C=A.cOverhead+(chooseN?cUnit*Nsel:0.0);
        for (int t=0;t<T;++t) {
            if (mode[size_t(t)]==0) { R+=ptVar(t,kk[size_t(t)]); C+=ptCost(t,kk[size_t(t)]); }
            else { R+=md[size_t(t)].RBD; C+=md[size_t(t)].P*cBD; }
        }
        if (!(R>0) || !(C>0)) break;
        toBD=toPT=0;
        for (int t=0;t<T;++t) {
            const Model& m=md[size_t(t)];
            static const double kMax=std::getenv("SPECTRALGI_ADAPT_KMAX")?std::clamp(std::atof(std::getenv("SPECTRALGI_ADAPT_KMAX")),1.0,double(ADAPT_MAX_K)):double(ADAPT_MAX_K);   // tests
            const double k=std::clamp(std::sqrt(std::max(0.0,m.Ve)*C/(R*m.P*A.cPT)),1.0,kMax);
            if (!m.valid) { if (mode[size_t(t)]==0) kk[size_t(t)]=k; continue; }
            const double sPT=m.ptOk?ptVar(t,k)/R+ptCost(t,k)/C:1e30, sBD=m.bdOk?m.RBD/R+m.P*cBD/C:1e30;
            // hysteresis against the decision in force: to path tracing at 1.25x, back to bidirectional at 1.1x
            unsigned char next=A.mode[size_t(t)];
            if (next==1 && sPT*1.25<sBD) next=0; else if (next==0 && sBD*1.1<sPT) next=1;
            if (!m.ptOk) next=1; else if (!m.bdOk) next=0;
            mode[size_t(t)]=next;
            if (next==0) kk[size_t(t)]=k;
            if (next!=A.mode[size_t(t)]) (next?++toBD:++toPT);
        }
    }
    // ---- Global check (v0.1). The rounds above are a fixed-point iteration on the multiplier mu = R / C: a minimiser of
    // R C minimises R + mu C for mu = R* / C* (AM-GM), and R + mu C splits into independent per-tile choices - but the
    // iteration only reaches the fixed point next to the configuration in force, and with discrete modes there can be
    // several. Here mu is scanned over 2^-9 .. 2^9 times the multiplier found, for each light-path count and each cost
    // regime of the bidirectional tiles (none; their full rate; the camera rate plus the light pass's set-up cost), each
    // candidate polished once with its own R / C, with the same per-tile hysteresis; every candidate is scored with
    // the exact model, and the best one replaces the fixed point if it is 10% better (the statistics are noisy: at 3% it
    // replaced the fixed point at nearly every decision of a lake view). (PRISM, papers/adaptive: the scan
    // is within 0.2% of brute force over all assignments; a plain fixed point was 18% off on average.)
    {
        // Opt-in (SPECTRALGI_ADAPT_SCAN=1): on the two game scenes tried (coast, lake; 60 s) it rarely differed from the
        // fixed point and the image error stayed within run-to-run noise (relMSE .0271 / .0243 and .0056 / .0064 without /
        // with) - the measured variances are too noisy for its extra freedom to pay yet.
        static const bool scanOn=std::getenv("SPECTRALGI_ADAPT_SCAN")&&std::atoi(std::getenv("SPECTRALGI_ADAPT_SCAN"))!=0;
        static const double kTop=std::getenv("SPECTRALGI_ADAPT_KMAX")?std::clamp(std::atof(std::getenv("SPECTRALGI_ADAPT_KMAX")),1.0,double(ADAPT_MAX_K)):double(ADAPT_MAX_K);
        const bool setup=A.cBDcam>0 && A.msFullPass>0;
        auto total=[&](const std::vector<unsigned char>& mo,const std::vector<double>& ks,double N,double& R,double& C) {
            R=0; C=A.cOverhead+(chooseN?cUnit*N:0.0);
            double pixBD=0;
            for (int t=0;t<T;++t) {
                const Model& m=md[size_t(t)];
                if (mo[size_t(t)]==0) { R+=m.VZ+m.Aph/N+m.Ve/ks[size_t(t)]; C+=m.P*(ks[size_t(t)]*A.cPT+lightFallback); }
                else { R+=m.RBD; pixBD+=m.P; }
            }
            if (pixBD>0) C+=setup?std::max(pixBD*A.cBD,pixBD*A.cBDcam+fullExtra):pixBD*A.cBD;
            return R*C;
        };
        double RA=0, CA=0;
        const double FA=total(mode,kk,Nsel,RA,CA);
        if (scanOn && FA>0 && std::isfinite(FA) && RA>0 && CA>0) {
            std::vector<double> Ns;
            const double nFloor=pathFloor/65536.0;
            if (chooseN) for (int j=-2;j<=8;++j) { const double n=std::ldexp(1.0,j)*.5; if (n>=nFloor && n<=16.0) Ns.push_back(n); }
            if (Ns.empty()) Ns.push_back(Nsel);
            std::vector<unsigned char> mo(static_cast<size_t>(T)), bestMode;
            std::vector<double> ks(static_cast<size_t>(T)), bestK;
            double bestF=FA, bestN=Nsel;
            for (int regime=0;regime<3;++regime) {
                if (regime==2 && !setup) continue;
                const double cb=regime==2?A.cBDcam:A.cBD;
                for (int step=-12;step<=12;++step) for (double N : Ns) {
                    double mu=RA/CA*std::exp2(.75*step);
                    for (int polish=0;polish<2;++polish) {
                        for (int t=0;t<T;++t) {
                            const Model& m=md[size_t(t)];
                            const double k=std::clamp(std::sqrt(std::max(0.0,m.Ve)/(mu*m.P*A.cPT)),1.0,kTop);
                            const bool was=A.mode[size_t(t)]==0;
                            bool pt=was;
                            if (m.valid) {
                                const double sPT=m.VZ+m.Aph/N+m.Ve/k+mu*(m.P*(k*A.cPT+lightFallback)), sBD=m.RBD+mu*m.P*cb;
                                if (!m.ptOk) pt=false; else if (!m.bdOk || regime==0) pt=true;
                                else pt=was?!(sBD*1.1<sPT):sPT*1.25<sBD;
                            }
                            mo[size_t(t)]=pt?0:1; ks[size_t(t)]=k;
                        }
                        double R=0, C=0;
                        const double F=total(mo,ks,N,R,C);
                        if (F<bestF) { bestF=F; bestMode=mo; bestK=ks; bestN=N; }
                        if (!(R>0) || !(C>0)) break;
                        mu=R/C;
                    }
                }
            }
            if (!bestMode.empty() && bestF<.90*FA) {
                mode=bestMode; kk=bestK; if (chooseN) Nsel=bestN;
                toBD=toPT=0;
                for (int t=0;t<T;++t) if (mode[size_t(t)]!=A.mode[size_t(t)]) (mode[size_t(t)]?++toBD:++toPT);
                std::fprintf(stderr,"[SpectralGI] adaptive: global scan replaced the fixed point (model error x cost %.4g -> %.4g, %.1f%% better)\n",
                             FA,bestF,100.0*(1.0-bestF/FA));
            } else if (debugModel) std::fprintf(stderr,"[SpectralGI] adaptive: global scan confirms the fixed point (best %.4g vs %.4g)\n",bestF,FA);
        }
    }
    double kMean=0; int nk=0;
    for (int t=0;t<T;++t) {
        A.mode[size_t(t)]=mode[size_t(t)];
        if (mode[size_t(t)]) { A.k[size_t(t)]=1; continue; }
        // round to whole samples, keeping the current k while the optimum stays within half a sample of it
        int k=int(std::lround(kk[size_t(t)]));
        if (std::abs(kk[size_t(t)]-A.k[size_t(t)])<.5+1e-9 && A.k[size_t(t)]>=1) k=A.k[size_t(t)];
        A.k[size_t(t)]=(unsigned char)std::clamp(k,1,ADAPT_MAX_K);
        kMean+=A.k[size_t(t)]; ++nk;
    }
    if (debugModel && nk<T && T-nk<=8) {       // a few bidirectional tiles: why (cost model or a disqualified PT)
        double R=0; for (int t=0;t<T;++t) R+=A.mode[size_t(t)]?md[size_t(t)].RBD:ptVar(t,std::max(1,int(A.k[size_t(t)])));
        for (int t=0;t<T;++t) if (A.mode[size_t(t)]) {
            const Model& m=md[size_t(t)]; const float* v=s.data()+ADAPT_STATS*size_t(t);
            std::fprintf(stderr,"[SpectralGI] adaptive BD tile %d: valid %d ptOk %d bdOk %d, share of R: PT %.3g (VZ %.3g Ve %.3g) BD %.3g, means PT %.4g BD %.4g (se2 %.3g %.3g), PT spp %.0f\n",
                         t,m.valid,m.ptOk,m.bdOk,ptVar(t,1.0)/R,m.VZ/R,m.Ve/R,m.RBD/R,v[5],v[6],v[7],v[8],v[13]);
        }
    }
    ++A.decisions;
    const int lastPaths=A.lightPaths;
    if (chooseN) A.lightPaths=int(std::clamp(std::lround(Nsel*65536.0),32768L,1048576L));
    // stable decisions measure less often (8 -> 16 -> 32 -> 64 image iterations between measuring ones), any change
    // returns to 8: measuring iterations are pure overhead once every tile has settled
    A.period=toBD+toPT==0?std::min(64,2*A.period):8;
    int bd=0; for (unsigned char m : A.mode) bd+=m;
    char line[256];
    std::snprintf(line,sizeof(line),"decision %d: %d/%d tiles bidirectional (%+d / -%d), path-traced tiles %.2f samples/iteration, %d light paths per pass%s",
                  A.decisions,bd,T,toBD,toPT,nk?kMean/nk:0.0,A.lightPaths>0?A.lightPaths:int(pathFloor),chooseN?" (chosen)":"");
    A.log=line;
    if (toBD+toPT>0 || A.lightPaths!=lastPaths) std::fprintf(stderr,"[SpectralGI] adaptive %s\n",line);
}
// Denoiser AOVs and cinema flow for runs whose estimator is not the GPU path tracer (bidirectional integrators,
// CPU-only renders): the path tracer's first-hit albedo, normal and motion (4 samples per pixel) are written to the
// AOV buffers; its colour goes to scratch sums and never mixes with the image estimate.
void Renderer::aovPass(bool setup) {
    if (setup) {
        offlineBlock.reserve(gpu,sizeof(OfflineParams));
        const Params p=offlineLaunch(offlineW,offlineH,offlineCamera);
        upload(launchParams,&p,sizeof(p));
    }
    const size_t f4=size_t(offlineW)*offlineH*sizeof(F4);
    F4* keepSum=offline.sum; F4* keepSq=offline.sumSq;
    const unsigned keepPass=offline.pass;
    bScratch.reserve(gpu,2*f4); CU(cuMemsetD8Async(bScratch.get(),0,2*f4,gpu.stream));
    offline.sum=bScratch.as<F4>(); offline.sumSq=reinterpret_cast<F4*>(bScratch.get()+f4);
    // 32 samples per pixel (4 launches of 8, distinct seeds): the denoisers' albedo / normal guides through wavy water
    // and glass were visibly noisy at 4 and the denoiser kept that noise as "detail"
    const int spl=offline.samplesPerLaunch; offline.samplesPerLaunch=8;
    for (int round=0;round<4;++round) {
        offline.pass=unsigned(8*round);
        for (int ty=0;ty<offlineH;ty+=512) for (int tx=0;tx<offlineW;tx+=512) {
            offline.tileX=tx; offline.tileY=ty;
            launchOffline(OPath,unsigned(std::min(512,offlineW-tx)),unsigned(std::min(512,offlineH-ty)));
        }
    }
    offline.samplesPerLaunch=spl; offline.sum=keepSum; offline.sumSq=keepSq; offline.pass=keepPass;
    CU(cuStreamSynchronize(gpu.stream));
}
unsigned Renderer::mediumAt(float x,float y,float z) {
    initializeOffline();
    rebuildScene();                       // (only the geometry is needed: no lights, no settings)
    bProbe.reserve(gpu,4);
    offline.probe[0]=x; offline.probe[1]=y; offline.probe[2]=z; offline.probeResult=bProbe.as<unsigned>();
    offlineBlock.reserve(gpu,sizeof(OfflineParams));
    const Params p=offlineLaunch(1,1,offlineCamera);
    upload(launchParams,&p,sizeof(p));
    launchOffline(OMediumAt,1,1);
    unsigned m=0; CU(cuMemcpyDtoHAsync(&m,bProbe.get(),4,gpu.stream)); CU(cuStreamSynchronize(gpu.stream));
    offline.probeResult=nullptr;
    return m;
}
void Renderer::readOverflow(unsigned* out) {
    for (int k=0;k<4;++k) out[k]=0;
    if (bOverflow.get()) { CU(cuMemcpyDtoH(out,bOverflow.get(),16)); }
}
// Resume of a paused job: the sums it had reached, its pass count and iteration index (seeds and radius schedules
// continue from there, so no random numbers repeat); the Adaptive state starts over (its guides retrain).
void Renderer::resumeOffline(const float* sum,const float* sumSq,const float* albedo,const float* normal,int pass,int iteration) {
    const size_t bytes=size_t(offlineW)*offlineH*sizeof(F4);
    if (sum) CU(cuMemcpyHtoD(oSum.get(),sum,bytes));
    if (sumSq) CU(cuMemcpyHtoD(oSumSq.get(),sumSq,bytes));
    if (albedo) CU(cuMemcpyHtoD(oAlbedo.get(),albedo,bytes));
    if (normal) CU(cuMemcpyHtoD(oNormal.get(),normal,bytes));
    offline.pass=unsigned(std::max(0,pass)); bidirIterations=std::max(0,iteration);
    adaptive.ready=false; mltReady=false;
    if (offline.integrator==7) adaptive.imageIterations=pass;   // set again when the Adaptive state starts
}
void Renderer::readOffline(float* sum,float* sumSq,float* albedo,float* normal,float* motion) {
    const size_t bytes=size_t(offlineW)*offlineH*sizeof(F4);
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
    c.quads.resize(sections.size()); c.offsets.resize(sections.size());
    for (const auto& [key, section] : sections) {
        c.quads[section.instance]=section.host;
        c.offsets[section.instance]={float(key[0]*16.0-originX),keyY(key)*16.0f,float(key[2]*16.0-originZ)};
    }
    c.atlas=cpuAtlas; c.atlasW=atlasWidth; c.atlasH=atlasHeight; c.atlasUvRows=atlasUvRows;
    if (hdriWidth>0) { c.hdri=hdriHost; c.hdriW=hdriWidth; c.hdriH=hdriHeight; }
    wavePhases(originX,originZ,offlineCamera[18],c.wavePhase);
    auto down=[&](auto& vec,const Buffer& b,size_t count) {
        vec.resize(count);
        if (count && b.get()) CU(cuMemcpyDtoH(vec.data(),b.get(),count*sizeof(vec[0])));
    };
    if (pbrWidth==atlasWidth && pbrHeight==atlasHeight && pbrWidth>0) {
        down(c.spec,specAtlas,size_t(pbrWidth)*pbrHeight); down(c.normal,normalAtlas,size_t(pbrWidth)*pbrHeight);
    }
    c.emitters=emitterHost;
    down(c.cells,lightCells,size_t(LIGHT_SLOTS)*LIGHT_CELLS);
    std::copy(lightOrigin,lightOrigin+3,c.lightOrigin);
    down(c.env,env,size_t(ENV_W)*ENV_H); down(c.envCdf,envCdf,size_t(ENV_CDF));
    down(c.rgbTable,rgbTable,size_t(32)*32*32*3);   // RGB_TABLE_RES^3 x 3 (spectrum.cuh)
    if (emitterCount>0) { down(c.emitterCdf,emitterCdf,size_t(emitterCount)); down(c.emitterHash,emitterHash,size_t(3*(offline.hashMask+1))); }
    c.hashMask=offline.hashMask;
    std::copy(offlineCamera.begin(),offlineCamera.end(),c.camera);
    c.width=offlineW; c.height=offlineH; c.flags=1|(offline.strict?32:0);
    c.settings=offline;
    return c;
}
// The display-size pass as a plain CUDA kernel (16x16 blocks); falls back to the OptiX raygen.
// Same layout as post.cu's LookArgs / DisplayArgs.
struct LookArgs {
    float bloom,night; unsigned long long bloomSum; int gw,gh; unsigned long long bloomAny;
};
struct DisplayArgs {
    unsigned long long dlssTex; const F4* denoised; const F4* albedo; unsigned* histogram; const float* exposureState;
    float manual; unsigned* output; float* outputDepth; const float* compositeDepth; int width,height,outW,outH;
    LookArgs look;
    float dlssScale;
    unsigned long long diffuseTex, specularTex;
    int reflected, staticFrames;
    const PixelInfo* pixels;
    unsigned long long* still;
    TurnResolve turn;
    TerrainFog fog;
};
// SPECTRALGI_METER=reflected: the old metering of reflected luminance (tests).
static bool meterReflected() {
    static const bool v=[]{ const char* e=std::getenv("SPECTRALGI_METER"); return e && std::string(e)=="reflected"; }();
    return v;
}
void Renderer::runDisplay(const Params& p,int outW,int outH,bool dlssPath) {
    if (!postDisplay) { launch(Display,unsigned(outW),unsigned(outH)); return; }
    DisplayArgs a{dlssPath ? p.dlssOutput : 0ull,p.denoised,p.albedo,p.histogram,p.exposure,p.camera[27],
                  p.output,p.outputDepth,p.compositeDepth,p.width,p.height,outW,outH,{},dlssPath ? p.dlssPreExposure : 1.f,
                  dlssPath ? (unsigned long long)dlss.diffuse.tex : 0ull,dlssPath ? (unsigned long long)dlss.specular.tex : 0ull,
                  meterReflected() ? 1 : 0,0,p.pixelInfo,nullptr,{},p.fog};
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
    a.look.bloom=lookBloom; a.look.night=lookNight;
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
        a.look.bloomSum=bloomSum[0].get(); a.look.gw=dw[0]; a.look.gh=dh[0]; a.look.bloomAny=any;
        profile.mark(gpu.stream,"bloom");
    }
    void* args[]={&a};
    CU(cuLaunchKernel(postDisplay,unsigned(outW+15)/16,unsigned(outH+15)/16,1,16,16,1,0,gpu.stream,args,nullptr));
}
void Renderer::collectReadbacks() {
    for (Readback& slot : exposureSlots) {
        if (!slot.pending || cuEventQuery(slot.done)!=CUDA_SUCCESS) continue;
        if (slot.frame>=exposureCacheFrame) {
            std::memcpy(exposureCache,slot.host,sizeof(exposureCache)); exposureCacheFrame=slot.frame;
            std::memcpy(&startDemand,slot.host+3,sizeof(unsigned));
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
    static const bool rawSample=std::getenv("SPECTRALGI_READ_SAMPLE")!=nullptr;
    CU(cuMemcpyDtoH(out,(rawSample?accum:resolved).get(),bytes));
}
void Renderer::releasePbo(GLuint pbo) {
    const auto it=pbos.find(pbo);
    if (it==pbos.end()) return;
    CU(cuStreamSynchronize(gpu.stream));
    CU(cuGraphicsUnregisterResource(it->second));
    pbos.erase(it);
}

// Radiance RGBE (.hdr): flat and adaptive run-length scanlines, "-Y H +X W" layout.
std::vector<float> readHdr(const std::wstring& path,int& width,int& height) {
    FILE* file=_wfopen(path.c_str(),L"rb");
    require(file!=nullptr,"cannot open HDRI file");
    std::unique_ptr<FILE,int(*)(FILE*)> guard(file,&std::fclose);
    char line[512];
    require(std::fgets(line,sizeof(line),file) && std::strncmp(line,"#?",2)==0,"not a Radiance HDR file");
    bool rgbe=true;
    while (std::fgets(line,sizeof(line),file) && line[0]!='\n' && line[0]!='\r')
        if (std::strncmp(line,"FORMAT=",7)==0) rgbe=std::strstr(line,"32-bit_rle_rgbe")!=nullptr;
    require(rgbe,"only 32-bit_rle_rgbe HDR files are supported");
    require(std::fgets(line,sizeof(line),file) && std::sscanf(line,"-Y %d +X %d",&height,&width)==2,
            "unsupported HDR orientation (expected -Y H +X W)");
    require(width>0 && height>0 && width<=16384 && height<=16384,"invalid HDR dimensions");
    std::vector<float> out(size_t(width)*height*3);
    std::vector<unsigned char> row(size_t(width)*4);
    for (int y=0;y<height;++y) {
        int c0=std::fgetc(file),c1=std::fgetc(file),c2=std::fgetc(file),c3=std::fgetc(file);
        require(c3!=EOF,"truncated HDR file");
        if (c0==2 && c1==2 && ((c2<<8)|c3)==width && width>=8 && width<32768) {
            for (int ch=0;ch<4;++ch) for (int x=0;x<width;) {
                int count=std::fgetc(file);
                require(count!=EOF && count!=0,"corrupt HDR run");
                if (count>128) {
                    count-=128;
                    int value=std::fgetc(file);
                    require(value!=EOF && x+count<=width,"corrupt HDR run");
                    while (count--) row[size_t(x++)*4+ch]=static_cast<unsigned char>(value);
                } else {
                    require(x+count<=width,"corrupt HDR run");
                    while (count--) {
                        int value=std::fgetc(file);
                        require(value!=EOF,"truncated HDR file");
                        row[size_t(x++)*4+ch]=static_cast<unsigned char>(value);
                    }
                }
            }
        } else {
            row[0]=static_cast<unsigned char>(c0); row[1]=static_cast<unsigned char>(c1);
            row[2]=static_cast<unsigned char>(c2); row[3]=static_cast<unsigned char>(c3);
            require(std::fread(row.data()+4,1,row.size()-4,file)==row.size()-4,"truncated HDR file");
        }
        for (int x=0;x<width;++x) {
            const unsigned char* p=row.data()+size_t(x)*4;
            const float f=p[3] ? std::ldexp(1.0f,int(p[3])-136) : 0.0f;
            float* o=out.data()+3*(size_t(y)*width+x);
            o[0]=p[0]*f; o[1]=p[1]*f; o[2]=p[2]*f;
        }
    }
    return out;
}

std::mutex apiMutex;
Renderer* active{};
std::string pipelinePtx;          // kept for the offline instance (same module)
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


// ---- Intel Open Image Denoise (photo mode), loaded at run time from the extracted natives directory.
struct Oidn {
    HMODULE dll{};
    void* (*newDevice)(int){}; void (*commitDevice)(void*){}; void* (*newBuffer)(void*,size_t){};
    void (*writeBuffer)(void*,size_t,size_t,const void*){}; void (*readBuffer)(void*,size_t,size_t,void*){};
    void* (*newFilter)(void*,const char*){};
    void (*setFilterImage)(void*,const char*,void*,int,size_t,size_t,size_t,size_t,size_t){};
    void (*setFilterBool)(void*,const char*,bool){}; void (*commitFilter)(void*){}; void (*executeFilter)(void*){};
    int (*getDeviceError)(void*,const char**){};
    void (*releaseBuffer)(void*){}; void (*releaseFilter)(void*){}; void (*releaseDevice)(void*){};
    void* device{};
    void load() {
        if (dll) return;
        HMODULE self{};
        GetModuleHandleExA(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS|GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                           reinterpret_cast<LPCSTR>(&Oidn::loadStatic),&self);
        char path[MAX_PATH]{}; GetModuleFileNameA(self,path,MAX_PATH);
        std::string dir(path); dir=dir.substr(0,dir.find_last_of("\\/")+1);
        dll=LoadLibraryExA((dir+"OpenImageDenoise.dll").c_str(),nullptr,LOAD_WITH_ALTERED_SEARCH_PATH);
        require(dll!=nullptr,"OpenImageDenoise.dll not found next to spectralgi.dll");
        auto get=[&](auto& fn,const char* name) { fn=reinterpret_cast<std::remove_reference_t<decltype(fn)>>(GetProcAddress(dll,name)); require(fn!=nullptr,name); };
        get(newDevice,"oidnNewDevice"); get(commitDevice,"oidnCommitDevice"); get(newBuffer,"oidnNewBuffer");
        get(writeBuffer,"oidnWriteBuffer"); get(readBuffer,"oidnReadBuffer"); get(newFilter,"oidnNewFilter");
        get(setFilterImage,"oidnSetFilterImage"); get(setFilterBool,"oidnSetFilterBool"); get(commitFilter,"oidnCommitFilter");
        get(executeFilter,"oidnExecuteFilter"); get(getDeviceError,"oidnGetDeviceError");
        get(releaseBuffer,"oidnReleaseBuffer"); get(releaseFilter,"oidnReleaseFilter"); get(releaseDevice,"oidnReleaseDevice");
        device=newDevice(0);               // default: CUDA if available, else CPU
        require(device!=nullptr,"OIDN device creation failed");
        commitDevice(device);
        check();
    }
    static void loadStatic() {}
    void check() {
        const char* message=nullptr;
        if (getDeviceError(device,&message)) throw std::runtime_error(std::string("OIDN: ")+(message?message:"error"));
    }
    // color/albedo/normal/output: float RGB (3 floats per pixel); albedo/normal may be null.
    void denoise(int w,int h,const float* color,const float* albedo,const float* normal,float* output) {
        load();
        const size_t bytes=size_t(w)*h*3*sizeof(float);
        void* bc=newBuffer(device,bytes); void* bo=newBuffer(device,bytes);
        void* ba=albedo?newBuffer(device,bytes):nullptr; void* bn=normal?newBuffer(device,bytes):nullptr;
        writeBuffer(bc,0,bytes,color);
        if (ba) writeBuffer(ba,0,bytes,albedo);
        if (bn) writeBuffer(bn,0,bytes,normal);
        // Auxiliary images are prefiltered by their own filters first (OIDN's recommended final-frame setup), then the
        // beauty filter treats them as clean (cleanAux): noisy guides (water waves, glass, the AOV pass's finite
        // samples) are otherwise kept as "detail" - fine grain and spectral colour speckles survived in water.
        auto prefilter=[&](const char* name,void* buffer) {
            void* f=newFilter(device,"RT");
            setFilterImage(f,name,buffer,3,size_t(w),size_t(h),0,0,0);
            setFilterImage(f,"output",buffer,3,size_t(w),size_t(h),0,0,0);
            commitFilter(f); executeFilter(f); check();
            releaseFilter(f);
        };
        if (ba) prefilter("albedo",ba);
        if (ba && bn) prefilter("normal",bn);
        void* filter=newFilter(device,"RT");
        setFilterImage(filter,"color",bc,3,size_t(w),size_t(h),0,0,0);
        if (ba) setFilterImage(filter,"albedo",ba,3,size_t(w),size_t(h),0,0,0);
        if (ba && bn) setFilterImage(filter,"normal",bn,3,size_t(w),size_t(h),0,0,0);
        setFilterImage(filter,"output",bo,3,size_t(w),size_t(h),0,0,0);
        setFilterBool(filter,"hdr",true);
        if (ba) setFilterBool(filter,"cleanAux",true);
        commitFilter(filter); executeFilter(filter);
        check();
        readBuffer(bo,0,bytes,output);
        releaseFilter(filter);
        for (void* b : {bc,bo,ba,bn}) if (b) releaseBuffer(b);
    }
};
Oidn oidn;
// ---- offline renderer JNI (own instance and lock, so a queue thread does not stall the game's frames)
std::mutex offlineMutex;
Renderer* offlineActive{};
template<class Fn> void withOffline(JNIEnv* env, Fn&& f) noexcept {
    try {
        std::lock_guard<std::mutex> guard(offlineMutex);
        if (!offlineActive) {
            require(!pipelinePtx.empty(),"SpectralGI has not been initialized");
            auto next=std::make_unique<Renderer>();
            next->gpu.open();
            CurrentContext current(next->gpu.context);
            next->initialize(pipelinePtx.data(),pipelinePtx.size());
            next->initializeOffline();
            offlineActive=next.release();
        }
        CurrentContext current(offlineActive->gpu.context);
        f(*offlineActive);
    } catch (const std::exception& e) {
        if (!env->ExceptionCheck()) { jclass type=env->FindClass("java/lang/IllegalStateException"); if (type) env->ThrowNew(type,e.what()); }
    } catch (...) {
        if (!env->ExceptionCheck()) { jclass type=env->FindClass("java/lang/IllegalStateException"); if (type) env->ThrowNew(type,"unknown offline failure"); }
    }
}
CameraBlock readCamera(JNIEnv* env,jfloatArray values) {
    CameraBlock c{};
    if (!values) return c;
    const jsize n=std::min<jsize>(env->GetArrayLength(values),CAMERA_FLOATS);
    env->GetFloatArrayRegion(values,0,n,c.data());
    return c;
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
        pipelinePtx=ptx;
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
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_atlasRegion(JNIEnv* env,jclass,jint x,jint y,jint w,jint h,jobject buffer) {
    withRenderer(env,[&](Renderer& r) {
        require(w>0 && h>0 && w<=32768 && h<=32768 && x>=0 && y>=0,"invalid atlas region");
        auto* data=static_cast<const unsigned char*>(direct(env,buffer,size_t(w)*h*4));
        r.updateAtlas(x,y,w,h,data);
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_section(JNIEnv* env,jclass,jint x,jint y,jint z,jobject buffer,jint count) {
    withRenderer(env,[&](Renderer& r) {
        require(count>=0 && count<=(1<<20),"invalid section quad count");
        auto* data=count ? static_cast<const Quad*>(direct(env,buffer,size_t(count)*sizeof(Quad))) : nullptr;
        r.setSection({x,y,z},data,unsigned(count));
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_sectionPrevious(JNIEnv* env,jclass,jint x,jint y,jint z,jobject buffer,jint count) {
    withRenderer(env,[&](Renderer& r) {
        require(count>=0 && count<=(1<<20),"invalid section quad count");
        auto* data=count ? static_cast<const float*>(direct(env,buffer,size_t(count)*12*sizeof(float))) : nullptr;
        r.setSectionPrevious({x,y,z},data,unsigned(count));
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
        CameraBlock camera{};
        const int n=std::min<int>(env->GetArrayLength(source),camera.size());
        env->GetFloatArrayRegion(source,0,n,camera.data());
        if (!env->ExceptionCheck()) ms=r.render(GLuint(pbo),w,h,camera,flags,bounces,grid);
    });
    return ms;
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_hdri(JNIEnv* env,jclass,jstring path) {
    withRenderer(env,[&](Renderer& r) {
        require(path!=nullptr,"HDRI path is null");
        const jchar* chars=env->GetStringChars(path,nullptr);
        require(chars!=nullptr,"HDRI path is unreadable");
        std::wstring name(reinterpret_cast<const wchar_t*>(chars),size_t(env->GetStringLength(path)));
        env->ReleaseStringChars(path,chars);
        int w=0,h=0;
        auto pixels=readHdr(name,w,h);
        r.setHdri(w,h,pixels.data());
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_pbrAtlas(JNIEnv* env,jclass,jint w,jint h,jobject spec,jobject normal) {
    withRenderer(env,[&](Renderer& r) {
        require(w>0 && h>0 && w<=32768 && h<=32768 && uint64_t(w)*h<=(1ull<<28),"invalid PBR atlas dimensions");
        const size_t bytes=size_t(w)*h*4;
        r.setPbr(w,h,static_cast<const unsigned char*>(direct(env,spec,bytes)),
                 static_cast<const unsigned char*>(direct(env,normal,bytes)));
    });
}
JNIEXPORT jfloat JNICALL Java_dev_spectralgi_NativeBridge_historyLength(JNIEnv* env,jclass) {
    float value=0;
    withRenderer(env,[&](Renderer& r) { value=r.historyLength(); });
    return value;
}
JNIEXPORT jint JNICALL Java_dev_spectralgi_NativeBridge_lightCount(JNIEnv* env,jclass) {
    int value=0;
    withRenderer(env,[&](Renderer& r) { value=r.lightCount(); });
    return value;
}
JNIEXPORT jfloat JNICALL Java_dev_spectralgi_NativeBridge_exposure(JNIEnv* env,jclass) {
    float value=0;
    withRenderer(env,[&](Renderer& r) { value=r.exposure(); });
    return value;
}
// Light look strengths (post.cu display): bloom of strong light and the night look of weak light, 0 = off. Global (no
// renderer needed); read by every display pass.
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_look(JNIEnv*,jclass,jfloat bloom,jfloat night) {
    lookBloom=std::isfinite(bloom) ? std::clamp(float(bloom),0.f,4.f) : 0.f;
    lookNight=std::isfinite(night) ? std::clamp(float(night),0.f,1.f) : 0.f;
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_terrainFog(JNIEnv*,jclass,jfloat start,jfloat end,jboolean sphere,
                                                                    jfloat r,jfloat g,jfloat b,jfloat alpha,jfloat aerial) {
    terrainFog={};
    if (!(end>start) || !std::isfinite(start) || !std::isfinite(end)) return;
    terrainFog={start,1.f/(end-start),std::clamp(alpha,0.f,1.f),aerial,{r,g,b},sphere!=JNI_FALSE};
}
// Distance tiers of the real-time camera paths (Params.tierDistance): beyond `distance` blocks at most `bounces`
// scattering vertices; band = width of the coverage fade before camera[C_RADIUS]. Global like the light look.
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_tiers(JNIEnv*,jclass,jfloat distance,jint bounces,jfloat band,jfloat lights) {
    tierDistance=std::isfinite(distance) ? std::max(0.f,float(distance)) : 0.f;
    tierBounces=std::clamp(int(bounces),1,12);
    coverageBand=std::isfinite(band) ? std::max(0.f,float(band)) : 0.f;
    lightRange=std::isfinite(lights) ? std::clamp(float(lights),48.f,1024.f) : 48.f;
}
// Light look for photos and cinema frames (CPU, no renderer needed): linear radiance (3 floats per pixel) at an
// exposure -> display-relative linear colour with the same bloom and night look as the real-time display.
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_lookImage(JNIEnv* env,jclass,jfloatArray rgb,jint w,jint h,
                                                                  jfloat exposure,jfloat bloom,jfloat night,jfloatArray out) {
    const jsize n=rgb ? env->GetArrayLength(rgb) : 0;
    if (w<=0 || h<=0 || uint64_t(w)*h*3>uint64_t(n) || !out || env->GetArrayLength(out)<jsize(uint64_t(w)*h*3)) {
        jclass type=env->FindClass("java/lang/IllegalArgumentException");
        if (type) env->ThrowNew(type,"lookImage: invalid size");
        return;
    }
    std::vector<float> in(size_t(w)*h*3), result(size_t(w)*h*3);
    env->GetFloatArrayRegion(rgb,0,jsize(in.size()),in.data());
    try { offline::lookImage(in.data(),w,h,exposure,bloom,night,result.data()); }
    catch (const std::exception& e) {
        jclass type=env->FindClass("java/lang/IllegalStateException");
        if (type) env->ThrowNew(type,e.what());
        return;
    }
    env->SetFloatArrayRegion(out,0,jsize(result.size()),result.data());
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_readback(JNIEnv* env,jclass,jobject buffer) {
    withRenderer(env,[&](Renderer& r) {
        void* data=direct(env,buffer,1);
        r.readback(data,static_cast<size_t>(env->GetDirectBufferCapacity(buffer)));
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_readbackFrame(JNIEnv* env,jclass,jobject buffer) {
    withRenderer(env,[&](Renderer& r) {
        void* data=direct(env,buffer,1);
        r.readback(data,static_cast<size_t>(env->GetDirectBufferCapacity(buffer)),true);
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_readLinear(JNIEnv* env,jclass,jobject buffer) {
    withRenderer(env,[&](Renderer& r) {
        void* data=direct(env,buffer,1);
        r.readLinear(data,static_cast<size_t>(env->GetDirectBufferCapacity(buffer)));
    });
}
JNIEXPORT jintArray JNICALL Java_dev_spectralgi_NativeBridge_dlss(JNIEnv* env,jclass,jint outW,jint outH,jint quality) {
    jintArray result=nullptr;
    withRenderer(env,[&](Renderer& r) {
        int sizes[6]{};
        if (!r.configureDlss(outW,outH,quality,sizes)) return;
        result=env->NewIntArray(6);
        jint values[6];
        for (int i=0;i<6;++i) values[i]=sizes[i];
        if (result) env->SetIntArrayRegion(result,0,6,values);
    });
    return result;
}

// Offline rendering without the real-time renderer (title screen): only the programs the offline instance compiles.
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineSetup(JNIEnv* env,jclass,jbyteArray pipeline,jbyteArray programs) {
    if (!pipeline || !programs) return;
    auto bytes=[&](jbyteArray a) {
        const jsize n=env->GetArrayLength(a);
        std::string s(size_t(n),'\0');
        env->GetByteArrayRegion(a,0,n,reinterpret_cast<jbyte*>(s.data()));
        return s;
    };
    std::string p=bytes(pipeline), o=bytes(programs);
    std::lock_guard<std::mutex> guard(offlineMutex);
    if (pipelinePtx.empty()) pipelinePtx=p;
    offlinePtxCode=o;
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlinePtx(JNIEnv* env,jclass,jbyteArray code) {
    if (!code) return;
    const jsize n=env->GetArrayLength(code);
    std::string ptx(size_t(n),'\0');
    env->GetByteArrayRegion(code,0,n,reinterpret_cast<jbyte*>(ptx.data()));
    std::lock_guard<std::mutex> guard(offlineMutex);
    offlinePtxCode=ptx;
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineReset(JNIEnv* env,jclass) {
    withOffline(env,[&](Renderer& r) { r.reset(); });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineSection(JNIEnv* env,jclass,jint x,jint y,jint z,jobject quads,jint count) {
    withOffline(env,[&](Renderer& r) {
        require(count>=0,"negative quad count");
        if (count==0) { r.remove(Key{x,y,z}); return; }           // a recorded deletion (cinema replay)
        const auto* data=static_cast<const Quad*>(direct(env,quads,size_t(count)*sizeof(Quad)));
        r.setSection(Key{x,y,z},data,unsigned(count));
    });
}
// The real-time renderer's normalised HDRI: {width, height, r, g, b, ...} (null without one).
JNIEXPORT jfloatArray JNICALL Java_dev_spectralgi_NativeBridge_hdriData(JNIEnv* env,jclass) {
    jfloatArray out=nullptr;
    withRenderer(env,[&](Renderer& r) {
        int w=0,h=0; const std::vector<F4>& img=r.hdriImage(w,h);
        if (w<=0 || h<=0 || img.size()<size_t(w)*h) return;
        std::vector<float> v(2+size_t(w)*h*3);
        v[0]=float(w); v[1]=float(h);
        for (size_t i=0;i<size_t(w)*h;++i) { v[2+3*i]=img[i].x; v[3+3*i]=img[i].y; v[4+3*i]=img[i].z; }
        out=env->NewFloatArray(jsize(v.size()));
        if (out) env->SetFloatArrayRegion(out,0,jsize(v.size()),v.data());
    });
    return out;
}
// Offline instance: the snapshot's (already normalised) HDRI, rgb floats; null or w = 0 clears it.
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineHdri(JNIEnv* env,jclass,jint w,jint h,jfloatArray rgb) {
    withOffline(env,[&](Renderer& r) {
        if (!rgb || w<=0 || h<=0) { r.setHdriNormalized(0,0,nullptr); return; }
        require(env->GetArrayLength(rgb)>=jsize(size_t(w)*h*3),"HDRI data is too short");
        std::vector<float> v(size_t(w)*h*3);
        env->GetFloatArrayRegion(rgb,0,jsize(v.size()),v.data());
        std::vector<F4> img(size_t(w)*h);
        for (size_t i=0;i<img.size();++i) img[i]={v[3*i],v[3*i+1],v[3*i+2],0.f};
        r.setHdriNormalized(w,h,img.data());
    });
}
// Real-time instance: block-atlas rows per unit v (live entity textures appended below it), 0 = the whole atlas.
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_atlasRows(JNIEnv* env,jclass,jint rows) {
    withRenderer(env,[&](Renderer& r) { r.setAtlasRows(rows); });
}
// Offline instance: block-atlas rows per unit v (entity textures appended below it), 0 = the whole atlas.
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineAtlasRows(JNIEnv* env,jclass,jint rows) {
    withOffline(env,[&](Renderer& r) { r.setAtlasRows(rows); });
}
// Offline instance: medium at a point (relative to the origin) of the uploaded scene: material word, 0 air.
JNIEXPORT jint JNICALL Java_dev_spectralgi_NativeBridge_offlineMediumAt(JNIEnv* env,jclass,jfloat x,jfloat y,jfloat z) {
    unsigned m=0;
    withOffline(env,[&](Renderer& r) { m=r.mediumAt(x,y,z); });
    return jint(m);
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineAtlas(JNIEnv* env,jclass,jint w,jint h,jobject pixels) {
    withOffline(env,[&](Renderer& r) { r.setAtlas(w,h,static_cast<const unsigned char*>(direct(env,pixels,size_t(w)*h*4))); });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlinePbr(JNIEnv* env,jclass,jint w,jint h,jobject spec,jobject normal) {
    withOffline(env,[&](Renderer& r) {
        r.setPbr(w,h,static_cast<const unsigned char*>(direct(env,spec,size_t(w)*h*4)),static_cast<const unsigned char*>(direct(env,normal,size_t(w)*h*4)));
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineOrigin(JNIEnv* env,jclass,jdouble x,jdouble z) {
    withOffline(env,[&](Renderer& r) { r.setOrigin(x,z); });
}
// settings: maxDepth, rrDepth, lightSamples, bsdfSplits, splitDepth, splitBudget, dispersion, waterDispersion,
// volumes, strict, fogDensity, fogHeight, fogFalloff, fogAnisotropy, waterTurbidity, filterRadius, clampRadiance, seed
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineBegin(JNIEnv* env,jclass,jint w,jint h,jfloatArray settings,
                                                                    jfloatArray camera,jfloatArray previous,jboolean reset) {
    withOffline(env,[&](Renderer& r) {
        require(w>0 && h>0 && w<=16384 && h<=16384,"invalid offline resolution");
        float s[26]{};
        if (settings) env->GetFloatArrayRegion(settings,0,std::min<jsize>(26,env->GetArrayLength(settings)),s);
        OfflineParams o{};
        o.maxDepth=int(s[0]); o.rrDepth=std::max(1,int(s[1])); o.lightSamples=std::max(1,int(s[2]));
        o.bsdfSplits=std::max(1,int(s[3])); o.splitDepth=int(s[4]); o.splitBudget=std::max(0,int(s[5]));
        o.dispersion=s[6]!=0; o.waterDispersion=s[7]!=0; o.volumes=s[8]!=0; o.strict=s[9]!=0;
        o.fogDensity=s[10]; o.fogHeight=s[11]; o.fogFalloff=s[12]; o.fogAnisotropy=s[13];
        o.waterTurbidity=s[14]; o.filterRadius=s[15]; o.clampRadiance=s[16]; o.seed=unsigned(s[17]);
        o.integrator=int(s[18]); o.mergeRadius=s[19]>0?s[19]:.05f; o.mergeAlpha=s[20]>0?s[20]:.75f;
        o.largeStep=s[21]>0?s[21]:.3f; o.manifold=s[22]!=0;
        // Adaptive (7) never uses manifold sampling: its caustic paths belong to the photon estimators (consistent) or to
        // connections / light tracing (unbiased), and manifold sampling still has an unexplained regional bias on a real
        // under-water scene (AGENTS.md, 2026-11-27); it stays an opt-in of the PATH / BRANCHED integrators.
        if (o.integrator==7) o.manifold=0;
        o.cameraMedium=unsigned(s[23])|(unsigned(s[24])<<16);
        o.adaptiveMerging=int(s[25]); o.candidate=-1;
        // wavelength splitting at dispersive refractions (offline.cuh bandOnly); SPECTRALGI_WAVE_SPLIT=0: the old collapse
        static const int waveSplit=std::getenv("SPECTRALGI_WAVE_SPLIT")?std::atoi(std::getenv("SPECTRALGI_WAVE_SPLIT")):1;
        o.waveSplit=waveSplit;
        static const int dispDiag=std::getenv("SPECTRALGI_DISP_DIAG")?std::atoi(std::getenv("SPECTRALGI_DISP_DIAG")):0;
        o.dispDiag=dispDiag;
        static const int waveCrn=std::getenv("SPECTRALGI_WAVE_CRN")?std::atoi(std::getenv("SPECTRALGI_WAVE_CRN")):1;
        o.waveCrn=waveCrn;
        static const int laneCheap=std::getenv("SPECTRALGI_LANE_CHEAP")?std::atoi(std::getenv("SPECTRALGI_LANE_CHEAP")):1;
        o.laneCheap=laneCheap;
        // equiangular lamp sampling in scattering media (offline.cuh equiNee); SPECTRALGI_EQUI=0: off (A/B tests)
        static const int equi=std::getenv("SPECTRALGI_EQUI")?std::atoi(std::getenv("SPECTRALGI_EQUI")):1;
        o.equiangular=equi;
        // camera-chain wavelength reconnection (recon.cuh) in the Adaptive integrator's path-traced tiles, with light
        // paths split at every dispersive refraction; SPECTRALGI_RECONNECT=0 off (tests), higher bits: recon.cuh diagnostics
        static const int reconnect=std::getenv("SPECTRALGI_RECONNECT")?std::atoi(std::getenv("SPECTRALGI_RECONNECT")):1;
        // (only water seen from air starts it: nothing to reconnect without water dispersion)
        o.reconnect=o.integrator==7 && o.waveSplit==1 && o.waterDispersion ? reconnect : 0;
        if (o.strict) o.maxDepth=0;            // strict: Russian roulette only, never a bounce cap
        const CameraBlock c=readCamera(env,camera), p=previous?readCamera(env,previous):c;
        r.prepareOffline(w,h,o,c,p,reset!=JNI_FALSE);
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineWarmAdaptive(JNIEnv* env,jclass,jint warm) {
    withOffline(env,[&](Renderer& r) { r.setAdaptiveWarm(int(warm)); });
}
JNIEXPORT jstring JNICALL Java_dev_spectralgi_NativeBridge_offlineAdaptive(JNIEnv* env,jclass) {    std::string s;
    withOffline(env,[&](Renderer& r) { s=r.adaptiveSummary(); });
    return env->NewStringUTF(s.c_str());
}
JNIEXPORT jdouble JNICALL Java_dev_spectralgi_NativeBridge_offlineRender(JNIEnv* env,jclass,jint samples,jint x,jint y,jint w,jint h) {
    double ms=0;
    withOffline(env,[&](Renderer& r) { ms=r.renderOffline(samples,x,y,w,h); });
    return ms;
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineRead(JNIEnv* env,jclass,jobject sum,jobject sumSq,jobject albedo,
                                                                   jobject normal,jobject motion) {
    withOffline(env,[&](Renderer& r) {
        auto ptr=[&](jobject b) { return b ? static_cast<float*>(env->GetDirectBufferAddress(b)) : nullptr; };
        r.readOffline(ptr(sum),ptr(sumSq),ptr(albedo),ptr(normal),ptr(motion));
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineFilm(JNIEnv* env,jclass,jfloat shiftX,jfloat shiftY,jboolean guides) {
    withOffline(env,[&](Renderer& r) { r.setFilm(shiftX,shiftY,guides!=JNI_FALSE); });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineReadSpecular(JNIEnv* env,jclass,jobject out) {
    withOffline(env,[&](Renderer& r) { r.readSpecular(out?static_cast<float*>(env->GetDirectBufferAddress(out)):nullptr); });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_rrDenoise(JNIEnv* env,jclass,jint w,jint h,jint outW,jint outH,jint quality,
        jobject color,jobject diffuse,jobject specular,jobject normals,jobject depth,jobject motion,jfloat jitterX,jfloat jitterY,
        jfloatArray camera,jfloat frameMs,jfloat preExposure,jboolean reset,jobject output) {
    withOffline(env,[&](Renderer& r) {
        auto ptr=[&](jobject b) { return b ? static_cast<float*>(env->GetDirectBufferAddress(b)) : nullptr; };
        for (jobject b : {color,diffuse,specular,normals,depth,motion,output})
            if (!ptr(b)) throw std::runtime_error("rrDenoise needs direct buffers for every input and the output");
        r.rrDenoise(w,h,outW,outH,quality,ptr(color),ptr(diffuse),ptr(specular),ptr(normals),ptr(depth),ptr(motion),
                    jitterX,jitterY,readCamera(env,camera),frameMs,preExposure,reset!=JNI_FALSE,ptr(output));
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_denoiseOidn(JNIEnv* env,jclass,jint w,jint h,jobject color,
                                                                   jobject albedo,jobject normal,jobject output) {
    try {
        std::lock_guard<std::mutex> guard(offlineMutex);
        auto ptr=[&](jobject b) { return b ? static_cast<float*>(env->GetDirectBufferAddress(b)) : nullptr; };
        require(ptr(color) && ptr(output),"OIDN needs colour and output buffers");
        oidn.denoise(w,h,ptr(color),ptr(albedo),ptr(normal),ptr(output));
    } catch (const std::exception& e) {
        if (!env->ExceptionCheck()) { jclass type=env->FindClass("java/lang/IllegalStateException"); if (type) env->ThrowNew(type,e.what()); }
    }
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_denoiseTemporal(JNIEnv* env,jclass,jint w,jint h,jobject color,jobject albedo,
        jobject normal,jobject motion,jobject previous,jobject output,jboolean first) {
    withOffline(env,[&](Renderer& r) {
        auto ptr=[&](jobject b) { return b ? static_cast<float*>(env->GetDirectBufferAddress(b)) : nullptr; };
        require(ptr(color) && ptr(albedo) && ptr(normal) && ptr(output),"temporal denoiser needs colour, albedo, normal, output");
        r.denoiseTemporal(w,h,ptr(color),ptr(albedo),ptr(normal),ptr(motion),ptr(previous),ptr(output),first!=JNI_FALSE);
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_denoiseUpscale(JNIEnv* env,jclass,jint w,jint h,jobject color,jobject albedo,
        jobject normal,jobject motion,jobject output,jboolean first) {
    withOffline(env,[&](Renderer& r) {
        auto ptr=[&](jobject b) { return b ? static_cast<float*>(env->GetDirectBufferAddress(b)) : nullptr; };
        if (!ptr(color) || !ptr(albedo) || !ptr(normal) || !ptr(output)) throw std::runtime_error("upscaling denoiser needs direct colour, albedo, normal, output buffers");
        r.denoiseUpscale(w,h,ptr(color),ptr(albedo),ptr(normal),ptr(motion),ptr(output),first!=JNI_FALSE);
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineCpuStart(JNIEnv* env,jclass,jint threads) {
    withOffline(env,[&](Renderer& r) {
        HMODULE self{};
        GetModuleHandleExA(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS|GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                           reinterpret_cast<LPCSTR>(&Oidn::loadStatic),&self);
        char path[MAX_PATH]{}; GetModuleFileNameA(self,path,MAX_PATH);
        std::string dir(path); dir=dir.substr(0,dir.find_last_of("\\/")+1);
        offline::cpuStart(r.exportCpuScene(),threads,dir);
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineCpuStop(JNIEnv*,jclass) { offline::cpuStop(); }
JNIEXPORT jint JNICALL Java_dev_spectralgi_NativeBridge_offlineCpuPasses(JNIEnv*,jclass) { return offline::cpuPasses(); }
// The next offlineCpuStart continues at this many CPU passes (a resumed checkpoint: new seeds, radius schedule goes on).
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineCpuResume(JNIEnv*,jclass,jint passes) { offline::cpuResumeAt(unsigned(std::max(0,int(passes)))); }
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineAov(JNIEnv* env,jclass) {
    withOffline(env,[&](Renderer& r) { r.aovPass(true); });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineResume(JNIEnv* env,jclass,jobject sum,jobject sumSq,jobject albedo,
                                                                     jobject normal,jint pass,jint iteration) {
    withOffline(env,[&](Renderer& r) {
        auto ptr=[&](jobject b) { return b ? static_cast<const float*>(env->GetDirectBufferAddress(b)) : nullptr; };
        r.resumeOffline(ptr(sum),ptr(sumSq),ptr(albedo),ptr(normal),pass,iteration);
    });
}
JNIEXPORT jint JNICALL Java_dev_spectralgi_NativeBridge_offlineIteration(JNIEnv*,jclass) {
    std::lock_guard<std::mutex> guard(offlineMutex);
    return offlineActive?offlineActive->offlineIteration():0;
}
JNIEXPORT jint JNICALL Java_dev_spectralgi_NativeBridge_offlinePasses(JNIEnv*,jclass) {
    std::lock_guard<std::mutex> guard(offlineMutex);
    return offlineActive?offlineActive->offlinePasses():0;
}
JNIEXPORT jintArray JNICALL Java_dev_spectralgi_NativeBridge_offlineOverflow(JNIEnv* env,jclass) {
    unsigned v[4]{};
    if (offlineActive) withOffline(env,[&](Renderer& r) { r.readOverflow(v); });      // context + exception handling
    unsigned c[4]{}; offline::cpuOverflow(c);
    jint out[4]; for (int k=0;k<4;++k) out[k]=jint(v[k]+c[k]);
    jintArray a=env->NewIntArray(4); env->SetIntArrayRegion(a,0,4,out);
    return a;
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineCpuRead(JNIEnv* env,jclass,jobject sum,jobject sumSq,jobject albedo,jobject normal) {
    auto ptr=[&](jobject b) { return b ? static_cast<float*>(env->GetDirectBufferAddress(b)) : nullptr; };
    offline::cpuRead(ptr(sum),ptr(sumSq),ptr(albedo),ptr(normal));
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_offlineClose(JNIEnv* env,jclass) {
    std::lock_guard<std::mutex> guard(offlineMutex);
    if (!offlineActive) return;
    { CurrentContext current(offlineActive->gpu.context); delete offlineActive; }
    offlineActive=nullptr;
    (void)env;
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_postModule(JNIEnv* env,jclass,jbyteArray code) {
    withRenderer(env,[&](Renderer& r) {
        require(code!=nullptr,"post PTX is null");
        const jsize n=env->GetArrayLength(code);
        std::string ptx(size_t(n),'\0');
        env->GetByteArrayRegion(code,0,n,reinterpret_cast<jbyte*>(ptx.data()));
        if (!env->ExceptionCheck()) r.loadPost(ptx.c_str());
    });
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_nrcModule(JNIEnv* env,jclass,jbyteArray code) {
    withRenderer(env,[&](Renderer& r) {
        require(code!=nullptr,"NRC PTX is null");
        jsize n=env->GetArrayLength(code);
        std::string ptx(n,'\0');
        env->GetByteArrayRegion(code,0,n,reinterpret_cast<jbyte*>(ptx.data()));
        if (!env->ExceptionCheck()) r.loadNrc(ptx.c_str());
    });
}
JNIEXPORT jboolean JNICALL Java_dev_spectralgi_NativeBridge_dlssActive(JNIEnv*,jclass) {
    return active && active->dlssActive() ? JNI_TRUE : JNI_FALSE;
}
JNIEXPORT void JNICALL Java_dev_spectralgi_NativeBridge_origin(JNIEnv* env,jclass,jdouble x,jdouble z) {
    withRenderer(env,[&](Renderer& r) { r.setOrigin(x,z); });
}
JNIEXPORT jstring JNICALL Java_dev_spectralgi_NativeBridge_dlssStatus(JNIEnv* env,jclass) {
    return env->NewStringUTF(active ? active->dlssStatus().c_str() : "renderer not initialized");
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
