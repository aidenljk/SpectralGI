#pragma once
// C ABI between MinGW and the MSVC DLSS bridge.
struct NgxbInputs {
    unsigned long long color, output, depth, motion, diffuseAlbedo, specularAlbedo, normals, roughness;
    float jitterX, jitterY, frameMs, preExposure;
    int reset;
    unsigned renderWidth, renderHeight;
    float worldToView[16], viewToClip[16];
};
static_assert(sizeof(NgxbInputs)==224, "NGX bridge ABI");

// Keep all SDK objects and allocations in the library that created
// them. Query the complete, versioned entry table before using it.
struct NgxbSession;
struct NgxbApi {
    static constexpr unsigned Revision=2;
    NgxbSession* (*open)(void*,void*,const wchar_t*,const wchar_t*,char*,unsigned);
    void (*close)(NgxbSession*);
    const char* (*message)(const NgxbSession*);
    int (*optimal)(NgxbSession*,unsigned,unsigned,int,unsigned*,unsigned*,unsigned*,unsigned*,unsigned*,unsigned*);
    int (*create)(NgxbSession*,unsigned,unsigned,unsigned,unsigned,int);
    int (*evaluate)(NgxbSession*,const NgxbInputs*);
    void (*release)(NgxbSession*);
};
using NgxbQuery=int (*)(unsigned,unsigned,NgxbApi*);
