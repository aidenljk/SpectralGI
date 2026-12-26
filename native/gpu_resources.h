#pragma once
// Host-only owners of CUDA, OpenGL interop and reconstruction resources.
// The renderer holds the CUDA primary context current through teardown.
#define WIN32_LEAN_AND_MEAN
#include <cstddef>
#include "platform.h"
#include <GL/gl.h>
#include <cuda.h>
#include <cudaGL.h>
#include <optix.h>
#include <optix_stubs.h>
#include <optix_stack_size.h>
#include "ngx_inputs.h"
#include <algorithm>
#include <cstdint>
#include <stdexcept>
#include <string>
#include <utility>

namespace sgi {
inline void checkCuda(CUresult result, const char* operation) {
    if (result == CUDA_SUCCESS) return;
    const char* name = nullptr;
    const char* message = nullptr;
    cuGetErrorName(result, &name);
    cuGetErrorString(result, &message);
    throw std::runtime_error(std::string(operation) + ": " + (name ? name : "CUDA error") + " (" +
                             (message ? message : std::to_string(result)) + ")");
}
inline void checkOptix(OptixResult result, const char* operation, const char* log = nullptr) {
    if (result == OPTIX_SUCCESS) return;
    const char* name = optixGetErrorName(result);
    throw std::runtime_error(std::string(operation) + ": " + (name ? name : std::to_string(result)) +
                             (log && *log ? std::string(" / ") + log : ""));
}
#define CU(call) checkCuda((call), #call)
#define OX(call) checkOptix((call), #call)
inline void require(bool condition, const char* reason) {
    if (!condition) throw std::runtime_error(reason);
}

class CurrentContext {
    CUcontext previous_{};
    bool changed_{};
public:
    CurrentContext(const CurrentContext&)=delete;
    CurrentContext& operator=(const CurrentContext&)=delete;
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
    Device()=default;
    Device(const Device&)=delete;
    Device& operator=(const Device&)=delete;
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
    CUdeviceptr allocate(std::size_t bytes,bool optional=false) {
        CUdeviceptr ptr{};
        const auto status=pooled?cuMemAllocFromPoolAsync(&ptr,bytes,pool,stream):cuMemAlloc(&ptr,bytes);
        if(optional && status==CUDA_ERROR_OUT_OF_MEMORY) return 0;
        checkCuda(status,pooled?"cuMemAllocFromPoolAsync":"cuMemAlloc");
        return ptr;
    }
    void release(CUdeviceptr ptr) noexcept {
        if (!ptr) return;
        if(pooled) {
            if(cuMemFreeAsync(ptr,stream)==CUDA_SUCCESS) return;
            cuStreamSynchronize(stream);
        }
        cuMemFree(ptr);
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
    // Fully overwritten transient buffers can release their old allocation
    // before growing. The stream orders the release after the previous use.
    void scratch(Device& device,std::size_t bytes) {
        if(size_>=bytes) return;
        clear();
        reserve(device,bytes);
    }
    bool reserve(Device& device, std::size_t bytes,bool optional=false) {
        if (size_ >= bytes) return true;
        CUdeviceptr next = device.allocate(bytes,optional);
        if(!next) return false;
        clear();
        device_ = &device;
        ptr_ = next;
        size_ = bytes;
        return true;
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
    Staging()=default;
    Staging(const Staging&)=delete;
    Staging& operator=(const Staging&)=delete;
    void* ptr{};
    std::size_t capacity{};
    CUevent fence{};
    CUstream stream{};
    CUresult recorded=CUDA_SUCCESS;
    void record() noexcept { recorded=cuEventRecord(fence,stream); }
    void prepare(CUstream target, std::size_t size) {
        if(recorded!=CUDA_SUCCESS) {
            // A destructor could not publish this transfer's completion.
            // Its old fence cannot authorize another pinned host write.
            CU(cuStreamSynchronize(stream));
            checkCuda(std::exchange(recorded,CUDA_SUCCESS),"cuEventRecord (pinned transfer)");
        }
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
        if(recorded!=CUDA_SUCCESS) cuStreamSynchronize(stream);
        if (fence) { cuEventSynchronize(fence); cuEventDestroy(fence); }
        if (ptr) cuMemFreeHost(ptr);
    }
};
struct Transfer {
    Staging& slot;
    explicit Transfer(Staging& s) : slot(s) {}
    Transfer(const Transfer&) = delete;
    ~Transfer() { slot.record(); }
    unsigned char* data() const { return static_cast<unsigned char*>(slot.ptr); }
    void to(CUdeviceptr dest, std::size_t offset, std::size_t bytes) const {
        CU(cuMemcpyHtoDAsync(dest, data() + offset, bytes, slot.stream));
    }
};

struct MappedPbo {
    MappedPbo()=default;
    MappedPbo(const MappedPbo&)=delete;
    MappedPbo& operator=(const MappedPbo&)=delete;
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
    Timer()=default;
    Timer(const Timer&)=delete;
    Timer& operator=(const Timer&)=delete;
    CUevent start{}, end{};
    bool submitted{};
    void init() { CU(cuEventCreate(&start, CU_EVENT_DEFAULT)); CU(cuEventCreate(&end, CU_EVENT_DEFAULT)); }
    ~Timer() { if (start) cuEventDestroy(start); if (end) cuEventDestroy(end); }
};

// ------------------------------------------------------------ DLSS Ray Reconstruction
// ngxbridge.dll is built with MSVC (it links NVIDIA's NGX loader, which MinGW cannot) and sits
// next to this DLL together with nvngx_dlssd.dll. NGX takes CUDA texture objects over arrays.
struct TexArray {
    TexArray()=default;
    TexArray(const TexArray&)=delete;
    TexArray& operator=(const TexArray&)=delete;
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
    NgxbApi api{};
    NgxbSession* session{};
    bool tried{}, active{}, reset{true};
    int quality{-1}, outW{}, outH{}, renderW{}, renderH{}, minW{}, minH{}, maxW{}, maxH{};
    std::string status{"DLSS not requested"};
    TexArray color, diffuse, specular, normals, depth, motion, output;

    Dlss()=default;
    Dlss(const Dlss&)=delete;
    Dlss& operator=(const Dlss&)=delete;
    const char* message() const { return api.message(session); }
    bool evaluate(const NgxbInputs* inputs) const { return api.evaluate(session,inputs)!=0; }

    // Call after the last queued reconstruction or display read.
    void release() noexcept {
        if(session) api.release(session);
        for(TexArray* a:{&color,&diffuse,&specular,&normals,&depth,&motion,&output}) a->destroy();
        active=false;
        reset=true;
    }
    void shutdown() noexcept {
        release();
        if(session) api.close(std::exchange(session,nullptr));
        if(dll) FreeLibrary(std::exchange(dll,nullptr));
        api={};
        tried=false;
    }
};
} // namespace sgi
