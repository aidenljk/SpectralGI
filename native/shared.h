#pragma once

// Plain data shared by the OptiX launch and its JNI host. Vertices are deliberately
// 4-byte aligned to match the packed ByteBuffer produced by the Minecraft mod.
struct Vertex { float x,y,z,u,v; unsigned int rgba; };
struct Quad { Vertex v[4]; unsigned int material; };
struct F4 { float x,y,z,w; };
struct PhotonCell { unsigned int key; float r,g,b; };
// Parallelogram area light. corner.w = area, edgeU.w/edgeV.w = atlas uv at the corner,
// uv = (du,dv) along edgeU then edgeV, info = (radiance scale, texel mask flag,
// vertex tint bits, sampling power). Radiance is evaluated per texel exactly like a hit.
struct Emitter { F4 corner,edgeU,edgeV,uv,info; };
// Per light-grid cell: up to LIGHT_SLOTS emitters with a normalized CDF (index ~0u = empty).
struct LightSlot { unsigned int index; float cdf; };
constexpr int LIGHT_GRID = 32, LIGHT_SLOTS = 16;
constexpr float LIGHT_CELL = 4.f;
constexpr int CAMERA_FLOATS = 32;
constexpr int ENV_W = 128, ENV_H = 64;           // Lat-long environment used for lighting.
constexpr int ENV_CDF = ENV_W*ENV_H + 2*ENV_H + 1;
constexpr int EXPOSURE_BINS = 64;
struct Params {
    unsigned long long scene;
    const Quad* const* sections; // Indexed by OptixInstance::instanceId.
    const unsigned char* atlas;  // RGBA8, OpenGL atlas row order.
    int atlasWidth, atlasHeight;
    const Emitter* emitters;
    int emitterCount;
    const LightSlot* lightCells; // LIGHT_GRID^3 cells x LIGHT_SLOTS, x fastest.
    int lightOrigin[3];          // World cell coordinates of grid cell (0,0,0).
    const unsigned* specAtlas;   // Optional LabPBR _s / _n atlases with the block atlas layout.
    const unsigned* normalAtlas;
    float photonCell;            // Photon-map cell size (shrinks in progressive reference mode).
    int staticFrames;            // Consecutive identical camera frames (reference accumulation).
    int width,height,frame,flags,bounces,photonGrid;
    unsigned int photonMask;     // Power-of-two hash capacity minus one.
    int historyValid;
    float camera[CAMERA_FLOATS], previous[CAMERA_FLOATS];
    PhotonCell* photons;
    F4* sample;                 // Sampled linear radiance, w=primary coverage.
    F4* albedo;                 // First non-delta reflectance, including through a window.
    F4* guide;                  // Primary world normal + ray distance, or w=0.
    const F4* prevGuide;
    const F4* prevHistory;
    F4* history;                // Resolved linear radiance + effective sample count.
    F4* motion;                 // Previous-frame pixel position (x,y), glossiness, valid.
    float* flow;                // Denoiser flow (current - previous pixel), 2 floats per pixel.
    F4* normalGuide;            // World-space first-hit normal for the denoiser.
    const F4* denoised;         // Temporal denoiser output for this frame (display input).
    int prevWidth, prevHeight;  // Size of the previous frame's guide/history images.
    unsigned int* output;       // Packed RGBA8, bottom-up.
    F4* env;                    // ENV_W x ENV_H radiance, w = luminance * sin(theta) sampling weight.
    float* envCdf;              // Row CDFs, row sums, marginal CDF, total (ENV_CDF floats).
    const F4* hdri;             // Optional equirectangular HDRI (top row = up), normalized on load.
    int hdriWidth, hdriHeight;
    unsigned int* histogram;    // EXPOSURE_BINS log-luminance bins.
    float* exposure;            // [0] adapted exposure, [1] metered average luminance.
};
static_assert(sizeof(Quad)==100 && sizeof(Vertex)==24 && sizeof(F4)==16 &&
              sizeof(PhotonCell)==16 && sizeof(Emitter)==80 && sizeof(LightSlot)==8,"Unexpected device ABI");
