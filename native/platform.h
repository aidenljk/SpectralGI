// Platform layer: Windows uses <windows.h>; Linux (headless offline rendering on rented GPUs) gets the small Win32
// subset the host code uses, mapped onto POSIX / dlfcn. Library names keep their Windows spelling in the code;
// LoadLibrary maps "x.dll" to "libx.so" in the same folder.
#pragma once
#ifdef _WIN32
#include <windows.h>
#else
#include <dlfcn.h>
#include <sys/stat.h>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <GL/gl.h>

typedef void* HMODULE;
typedef uint32_t DWORD;
typedef const char* LPCSTR;
typedef const wchar_t* LPCWSTR;
#ifndef MAX_PATH
#define MAX_PATH 4096
#endif
#define GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS 4
#define GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT 2
#define LOAD_WITH_ALTERED_SEARCH_PATH 8

namespace platform {
inline std::string narrow(const wchar_t* w) {
    std::string s;
    for (; w && *w; ++w) {          // UTF-32 -> UTF-8
        uint32_t c = uint32_t(*w);
        if (c < 0x80) s += char(c);
        else if (c < 0x800) { s += char(0xC0 | (c >> 6)); s += char(0x80 | (c & 63)); }
        else if (c < 0x10000) { s += char(0xE0 | (c >> 12)); s += char(0x80 | ((c >> 6) & 63)); s += char(0x80 | (c & 63)); }
        else { s += char(0xF0 | (c >> 18)); s += char(0x80 | ((c >> 12) & 63)); s += char(0x80 | ((c >> 6) & 63)); s += char(0x80 | (c & 63)); }
    }
    return s;
}
inline std::wstring widen(const char* s) {
    std::wstring w;
    for (; s && *s; ++s) w += wchar_t((unsigned char)*s);      // paths here are ASCII
    return w;
}
inline std::string soName(std::string path) {
    for (char& c : path) if (c == '\\') c = '/';
    const size_t slash = path.find_last_of('/');
    std::string dir = slash == std::string::npos ? "" : path.substr(0, slash + 1);
    std::string file = slash == std::string::npos ? path : path.substr(slash + 1);
    if (file.size() > 4 && file.compare(file.size() - 4, 4, ".dll") == 0) file = "lib" + file.substr(0, file.size() - 4) + ".so";
    return dir + file;
}
}

inline HMODULE LoadLibraryA(const char* name) { return dlopen(platform::soName(name).c_str(), RTLD_NOW | RTLD_GLOBAL); }
inline HMODULE LoadLibraryW(const wchar_t* name) { return LoadLibraryA(platform::narrow(name).c_str()); }
inline HMODULE LoadLibraryExA(const char* name, void*, DWORD) { return LoadLibraryA(name); }
inline void* GetProcAddress(HMODULE m, const char* name) { return m ? dlsym(m, name) : nullptr; }
inline int FreeLibrary(HMODULE m) { return m ? dlclose(m) == 0 : 0; }
// "module handle" of an address: the address itself, resolved by dladdr in GetModuleFileName
inline int GetModuleHandleExA(DWORD, LPCSTR address, HMODULE* out) { *out = (void*)address; return 1; }
inline int GetModuleHandleExW(DWORD, LPCWSTR address, HMODULE* out) { *out = (void*)address; return 1; }
inline DWORD GetModuleFileNameA(HMODULE m, char* out, DWORD size) {
    Dl_info info{};
    if (!m || !dladdr(m, &info) || !info.dli_fname) { if (size) out[0] = 0; return 0; }
    std::snprintf(out, size, "%s", info.dli_fname);
    return DWORD(std::strlen(out));
}
inline DWORD GetModuleFileNameW(HMODULE m, wchar_t* out, DWORD size) {
    char path[MAX_PATH]{};
    GetModuleFileNameA(m, path, sizeof(path));
    std::wstring w = platform::widen(path);
    DWORD n = 0;
    for (; n + 1 < size && n < w.size(); ++n) out[n] = w[n];
    if (size) out[n] = 0;
    return n;
}
inline int CreateDirectoryW(const wchar_t* path, void*) { return mkdir(platform::soName(platform::narrow(path)).c_str(), 0755) == 0; }
inline FILE* _wfopen(const wchar_t* path, const wchar_t* mode) { return std::fopen(platform::narrow(path).c_str(), platform::narrow(mode).c_str()); }
inline DWORD GetEnvironmentVariableA(const char* name, char* out, DWORD size) {
    const char* v = std::getenv(name);
    if (!v) return 0;
    if (out && size) std::snprintf(out, size, "%s", v);
    return DWORD(std::strlen(v));
}
inline void* wglGetCurrentContext() { return nullptr; }       // no GL interop headless
#endif
