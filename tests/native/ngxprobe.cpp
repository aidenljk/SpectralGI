// Check the versioned table returned to MinGW by the packaged MSVC bridge.
// The loader resolves nvcuda.dll. No context, NGX session or SDK objects are created.
#include <windows.h>
#include <cstdio>
#include <cstring>
#include <filesystem>
#include "../../native/ngx_inputs.h"

static_assert(sizeof(void*)==8 && sizeof(NgxbApi)==7*sizeof(void*), "Windows x64 bridge layout");

static bool probe(HMODULE library) {
    FARPROC entry=GetProcAddress(library,"ngxb_query");
    if(!entry) {
        std::puts("Missing ngxb_query export");
        return false;
    }
    NgxbQuery query;
    static_assert(sizeof(query)==sizeof(entry));
    std::memcpy(&query,&entry,sizeof(query));

    constexpr unsigned revision=NgxbApi::Revision;
    constexpr unsigned bytes=sizeof(NgxbApi);
    NgxbApi api{};
    auto rejects=[&](unsigned version,unsigned size) {
        NgxbApi before=api;
        return query(version,size,&api)==0 && std::memcmp(&api,&before,bytes)==0;
    };
    auto incompatible=[&] {
        return rejects(revision-1,bytes) && rejects(revision+1,bytes) &&
               rejects(revision,bytes-1) && rejects(revision,bytes+1);
    };
    if(!incompatible()) {
        std::puts("Incompatible query accepted or populated the caller's table");
        return false;
    }
    if(query(revision,bytes,&api)!=1 || !api.open || !api.close || !api.message ||
       !api.optimal || !api.create || !api.evaluate || !api.release) {
        std::puts("Missing or incomplete bridge table for the current client");
        return false;
    }
    if(!incompatible()) {
        std::puts("Incompatible query overwrote an existing table");
        return false;
    }
    if(query(revision,bytes,nullptr)!=0) {
        std::puts("Null output accepted");
        return false;
    }
    std::printf("PASS ngxb_query revision %u, %u bytes, 7 entries, 9 rejected queries\n",revision,bytes);
    return true;
}

int wmain(int argc,wchar_t** argv) {
    if(argc!=2 || !std::filesystem::path(argv[1]).is_absolute()) {
        std::puts("Usage: ngxprobe <absolute path to a trusted ngxbridge.dll>");
        return 2;
    }
    SetErrorMode(SEM_FAILCRITICALERRORS|SEM_NOGPFAULTERRORBOX);
    HMODULE library=LoadLibraryExW(argv[1],nullptr,LOAD_LIBRARY_SEARCH_SYSTEM32);
    if(!library) {
        std::printf("Could not load bridge or dependencies (Windows error %lu)\n",GetLastError());
        return 1;
    }
    bool ok=probe(library);
    return FreeLibrary(library) && ok ? 0 : 1;
}
