// Probe: NGX via the driver's _nvngx.dll from MinGW. Verifies the MSVC vtable layout of NVSDK_NGX_Parameter.
#include <windows.h>
#include <cuda.h>
#include <cstdio>
#include <string>
typedef int NgxResult;
struct Param { void** vtable; };
typedef NgxResult (*InitFn)(unsigned long long, const wchar_t*, int);
typedef NgxResult (*InitProjFn)(const char*, int, const char*, const wchar_t*, const void*, int);
typedef NgxResult (*CapsFn)(Param**);
typedef NgxResult (*GetIntFn)(const Param*, const char*, int*);
typedef NgxResult (*GetUIntFn)(const Param*, const char*, unsigned*);
typedef void (*SetIntFn)(Param*, const char*, int);
int main() { setvbuf(stdout,nullptr,_IONBF,0);
    HKEY key; char path[MAX_PATH]; DWORD size=sizeof(path);
    if (RegOpenKeyExA(HKEY_LOCAL_MACHINE,"SOFTWARE\\NVIDIA Corporation\\Global\\NGXCore",0,KEY_READ,&key) ||
        RegQueryValueExA(key,"FullPath",nullptr,nullptr,(BYTE*)path,&size)) { puts("no NGXCore key"); return 1; }
    std::string dll=std::string(path)+"\\_nvngx.dll";
    HMODULE ngx=LoadLibraryA(dll.c_str());
    printf("load %s: %p\n",dll.c_str(),(void*)ngx);
    cuInit(0); CUdevice dev; cuDeviceGet(&dev,0); CUcontext ctx; cuDevicePrimaryCtxRetain(&ctx,dev); cuCtxSetCurrent(ctx);
    auto initProj=(InitProjFn)GetProcAddress(ngx,"NVSDK_NGX_CUDA_Init_ProjectID");
    auto init=(InitFn)GetProcAddress(ngx,"NVSDK_NGX_CUDA_Init");
    auto caps=(CapsFn)GetProcAddress(ngx,"NVSDK_NGX_CUDA_GetCapabilityParameters");
    CreateDirectoryW(L"C:\\Users\\ROG\\Documents\\Codex\\2026-11-21\\rtx\\work\\ngx",nullptr);
    // NVSDK_NGX_VERSION_API_MACRO
    int version=VERSION;
    NgxResult r=initProj("6a4b6c1e-5b43-4f0e-9a3d-2f1c7d8e9b10",0,"1.0",L"C:\\Users\\ROG\\Documents\\Codex\\2026-11-21\\rtx\\work\\ngx",nullptr,version);
    printf("Init_ProjectID: 0x%x\n",(unsigned)r);
    if ((r&0xFFF00000)==0xBAD00000) { r=init(0x1337,L"C:\\Users\\ROG\\Documents\\Codex\\2026-11-21\\rtx\\work\\ngx",version); printf("Init(appId): 0x%x\n",(unsigned)r); }
    Param* p=nullptr; r=caps(&p); printf("GetCapabilityParameters: 0x%x %p\n",(unsigned)r,(void*)p);
    if (!p) return 1;
    for (int i=8;i<16;++i) {
        int v=-12345; NgxResult g=((GetIntFn)p->vtable[i])(p,"SuperSamplingDenoising.Available",&v);
        printf("vtable[%d] Get(..int*): 0x%x value %d\n",i,(unsigned)g,v);
    }
    return 0;
}
