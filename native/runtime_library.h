#pragma once
// Optional renderer libraries live beside spectralgi.dll / libspectralgi.so.
// Resolve the entire ABI before publishing a handle. An incomplete install
// must be retryable without calling through a partially initialised table.
#include "platform.h"
#include <cstring>
#include <memory>
#include <stdexcept>
#include <string>
#include <utility>

namespace sgi {
using NativeRef=std::unique_ptr<void,void(*)(void*)>;
class LibraryLoad {
    HMODULE handle{};
    const char* library;
    static void location() {}
public:
    static std::wstring folder() {
        HMODULE module{};
        if (!GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS|GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                reinterpret_cast<LPCWSTR>(&location),&module))
            throw std::runtime_error("Cannot locate SpectralGI native library");
        std::wstring path(32768,L'\0');
        const DWORD n=GetModuleFileNameW(module,path.data(),DWORD(path.size()));
        if (!n || n>=path.size()) throw std::runtime_error("Invalid SpectralGI library path");
        path.resize(n);
        const auto slash=path.find_last_of(L"\\/");
        if (slash==std::wstring::npos) throw std::runtime_error("Missing SpectralGI library directory");
        return path.substr(0,slash);
    }
    explicit LibraryLoad(const char* name,bool optional=false):library(name) {
#ifdef _WIN32
        const auto path=folder()+L"\\"+std::wstring(name,name+std::strlen(name));
        handle=LoadLibraryExW(path.c_str(),nullptr,LOAD_WITH_ALTERED_SEARCH_PATH);
#else
        Dl_info info{};
        if (!dladdr(reinterpret_cast<void*>(&location),&info) || !info.dli_fname)
            throw std::runtime_error("Cannot locate SpectralGI native library");
        std::string path(info.dli_fname);
        auto pos=path.find_last_of('/');
        if (pos==std::string::npos) throw std::runtime_error("Missing SpectralGI library directory");
        handle=LoadLibraryA((path.substr(0,pos+1)+name).c_str());
#endif
        if (!handle && !optional) throw std::runtime_error(std::string(name)+" not found beside SpectralGI");
    }
    LibraryLoad(const LibraryLoad&)=delete;
    LibraryLoad& operator=(const LibraryLoad&)=delete;
    ~LibraryLoad() { if (handle) FreeLibrary(handle); }
    template<class F> void operator()(F& fn,const char* name) const {
        const auto proc=GetProcAddress(handle,name);
        if (!proc) throw std::runtime_error(std::string(library)+" lacks "+name);
        static_assert(sizeof(fn)==sizeof(proc));
        std::memcpy(&fn,&proc,sizeof(fn));
    }
    // The renderer retains the module for subsequent jobs. The devices,
    // filters, buffers and acceleration structures have shorter lifetimes.
    HMODULE commit() { return std::exchange(handle,nullptr); }
};
} // namespace sgi
