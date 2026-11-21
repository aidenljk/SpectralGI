#pragma once

// Plain data shared by the OptiX launch and its JNI host. Vertices are deliberately
// 4-byte aligned to match the packed ByteBuffer produced by the Minecraft mod.
struct Vertex { float x,y,z,u,v; unsigned int rgba; };
struct Quad { Vertex v[4]; unsigned int material; };
struct F4 { float x,y,z,w; };
struct PhotonCell { unsigned int key; float r,g,b; };
struct Emitter { float x,y,z,area; float nx,ny,nz; unsigned int rgb; };
struct Params {
    unsigned long long scene;
    const Quad* const* sections; // Indexed by OptixInstance::instanceId.
    const unsigned char* atlas;  // RGBA8, OpenGL atlas row order.
    int atlasWidth, atlasHeight;
    const Emitter* emitters;
    int emitterCount;
    int width,height,frame,flags,bounces,photonGrid;
    unsigned int photonMask;     // Power-of-two hash capacity minus one.
    int historyValid;
    float camera[24], previous[24];
    PhotonCell* photons;
    F4* sample;                 // Sampled linear radiance, w=primary coverage.
    F4* albedo;                 // First non-delta reflectance, including through a window.
    F4* guide;                  // Primary world normal + ray distance, or w=0.
    const F4* prevGuide;
    const F4* prevHistory;
    F4* history;                // Resolved linear radiance + effective sample count.
    unsigned int* output;       // Packed RGBA8, bottom-up.
};
static_assert(sizeof(Quad)==100 && sizeof(Vertex)==24 && sizeof(F4)==16 &&
              sizeof(PhotonCell)==16 && sizeof(Emitter)==32,"Unexpected device ABI");
