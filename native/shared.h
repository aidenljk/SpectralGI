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
// ident = (instance id bits, quad index bits): exact integer match for MIS on BSDF hits.
// The face is sampled as its two real triangles (v0,v1,v2) and (v0,v2,v3), exactly as traced:
// diag = (v2 - v0, area share of the first triangle), uv2 = (uv(v2) - uv(v0), 0, 0); corner.w = total area.
struct Emitter { F4 corner,edgeU,edgeV,uv,info,ident,diag,uv2; };
// Per light-grid cell: up to LIGHT_SLOTS emitters with a normalized CDF (index ~0u = empty).
struct LightSlot { unsigned int index; float cdf; };
constexpr int LIGHT_GRID = 32, LIGHT_SLOTS = 16;
constexpr float LIGHT_CELL = 4.f;
constexpr int CAMERA_FLOATS = 32;
constexpr int ENV_W = 128, ENV_H = 64;           // Lat-long environment used for lighting.
constexpr int ENV_CDF = ENV_W*ENV_H + 2*ENV_H + 1;
constexpr int EXPOSURE_BINS = 64;
// A camera path segment queued by the primary pass (__raygen__camera) and traced by the walk pass
// (__raygen__walk, one thread per start), so the walk does not carry the primary pass's state.
struct PathStart {
    float origin[3], dir[3], weight[3];
    unsigned int media[2];
    unsigned int hit[4];        // primary Hit (t bits, primitive, instance, uv) for START_TRACED
    unsigned int pixel;
    unsigned int bits;          // band+1 (2 bits) | START_* flags << 2 | nrc mode << 12
};
constexpr unsigned int START_GUIDE=1, START_SKYNEE=2, START_TRACED=4, START_DEMOD=8, START_NOSUN=16,
                       START_SCATTERONLY=32, START_LIGHT=64, START_REFLECT=128;
// Per-pixel values left by the primary pass for the walk and finish passes.
struct PixelInfo { float coverage, guideBase, virtualScale, tintR, tintG, tintB, jx, jy; };
// Offline renderer (photo / cinema / reference): spectral tables, global light distribution, settings and
// accumulation buffers. Params.offline points to it during offline launches (device memory on the GPU,
// host memory for the CPU workers).
struct OfflineParams {
    const float* rgbTable;          // RGB_TABLE_RES^3 x 3 sigmoid coefficients (fitted on the host)
    const float* emitterCdf;        // global CDF over params.emitters by power (every emitter has p > 0)
    const unsigned int* emitterHash;// (instance + 1, quad, emitter index + 1) triples, open addressing
    unsigned int hashMask;          // table entries - 1 (power of two)
    F4* sum;                        // per pixel: RGB sum, w = samples
    F4* sumSq;                      // per pixel: x = sum of luminance^2 (noise estimate)
    F4* albedo;                     // AOVs, summed over samples (w = samples)
    F4* normal;
    F4* motion;                     // cinema: previous-frame pixel position of the first surface (x, y), valid
    unsigned int seed;              // per job
    unsigned int pass;              // samples already taken per pixel
    int samplesPerLaunch;
    int tileX, tileY, tileW, tileH; // region of this launch
    int maxDepth;                   // scattering vertices, 0 = unlimited (Russian roulette only)
    int rrDepth;                    // roulette from this depth on
    int lightSamples;               // light samples per vertex
    int bsdfSplits, splitDepth;     // branched path tracing: continuations per vertex up to splitDepth
    int splitBudget;                // extra branches per camera sample (bounds the exponential growth)
    int dispersion, waterDispersion, volumes, strict;
    float fogDensity, fogHeight, fogFalloff, fogAnisotropy;
    float waterTurbidity, filterRadius, clampRadiance;
    int integrator;                 // 0 path, 1 branched, 2 BDPT, 3 VCM, 4 PPM, 5 SPPM, 6 MLT (CPU workers for 2..6)
    float mergeRadius, mergeAlpha;  // VCM / PPM / SPPM initial radius (blocks) and radius reduction alpha
    float largeStep;                // PSSMLT large-step probability
    int manifold;                   // specular manifold sampling of sunlight through the water surface
    unsigned int cameraMedium;      // material word of the medium the camera is in (water with its biome tint, glass, ...)
    unsigned int* overflow;         // GPU storage limits hit: [0] light vertices beyond 16 (BPT/MLT), [1] VCM vertex buffer,
                                    // [2] MLT splats beyond 32, [3] VCM connection copy beyond 16 (contributions dropped)
    float sceneCenter[3], sceneRadius;   // bounding sphere (infinite lights emit light paths from its disc)
    // GPU bidirectional integrators (offline.cu); device buffers owned by Renderer::bidirIteration.
    F4* image;                      // per-iteration image (BPT/VCM/PPM) or MLT group images
    void* vertices;                 // bidir::Vertex[vertexCapacity] (VCM/PPM light vertices)
    unsigned int* vertexCount;
    unsigned int vertexCapacity;
    unsigned int* pathHead;         // first vertex of each light path, chained through pathNext
    unsigned int* pathNext;
    unsigned int* gridHead;         // hash buckets (cells of gridCell), chained through gridNext
    unsigned int* gridNext;
    unsigned int gridMask;
    float gridCell, gridLo[3];
    int lightPaths, iteration, bidirMode;   // 0 BPT, 1 VCM, 2 PPM
    float radius;
    void* visible;                  // bidir::VisiblePoint per pixel (SPPM)
    F4* sppmDirect;                 // rgb sum of direct light, w iterations
    F4* sppmTau;                    // rgb tau, w radius^2
    F4* sppmPhi;                    // rgb flux of this iteration, w photon count (atomic)
    F4* sppmStats;                  // x photon statistic N, y/z sums of per-iteration estimates and squares, w direct now
    unsigned int* rmaxBits;
    int photons;
    float emitted;
    float* mltF;                    // bootstrap contributions
    float* mltX; int* mltMod; float* mltBackup; int* mltBackupMod;   // primary samples [chain][mltDims]
    void* mltCur;                   // bidir::SplatList per chain (current state's contributions)
    float* mltFc;                   // current scalar contribution (< 0: not initialised)
    int* mltIter; int* mltLastLarge; unsigned int* mltRng; unsigned int* mltSeed;
    float* mltLarge;                // per chain: sum of f over large steps, number of large steps (normalisation)
    int chains, mutations, groups, mltDims;
    float mltB, mltTotal;
    float prevCamera[CAMERA_FLOATS];
};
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
    F4* history;                // Accumulated non-demodulated radiance + effective sample count.
    F4* lighting;               // First surface's diffuse illumination (radiance / albedo), w: 1 valid, 2 caustic-lit.
    F4* reflectance;            // The albedo it was divided by; the resolve multiplies it back in, unfiltered.
    F4* lightingHistory;        // Accumulated illumination + sample count.
    const F4* prevLightingHistory;
    F4* resolved;               // Final linear radiance: denoiser input and readLinear.
    float historyCap;           // Temporary history cap after nearby scene edits.
    // DLSS Ray Reconstruction (dlssOn): the camera pass writes the render-size inputs straight into
    // CUDA surfaces (noisy radiance + alpha, diffuse albedo, specular albedo, normal + roughness,
    // linear view depth, motion = previous minus current position in render pixels); the display
    // pass reads the display-size result through a texture object.
    unsigned long long dlssSurface[6];
    unsigned long long dlssOutput;
    int dlssOn;
    int meterOnly;              // Resolve only meters exposure (DLSS does the temporal work).
    int outWidth, outHeight;
    float jitter[2];            // Sample position inside the pixel in [0,1) for jittered real-time frames.
    // Neural radiance cache (experimental): parameters, training records and their counter.
    const float* nrcParams;
    void* nrcRecords;
    unsigned* nrcCount;
    int nrcReady;               // Host side: enough Adam steps taken.
    const unsigned* nrcValid;   // Device side: training records that passed validation (saturating).
    void* nrcQueries;           // Paths that ended into the cache (evaluated in one batched pass).
    unsigned* nrcQueryCount;
    F4* motion;                 // Previous-frame pixel position (x,y), glossiness, valid.
    float* flow;                // Denoiser flow (current - previous pixel), 2 floats per pixel.
    F4* normalGuide;            // World-space first-hit normal for the denoiser.
    const F4* denoised;         // Temporal denoiser output for this frame (display input).
    int prevWidth, prevHeight;  // Size of the previous frame's guide/history images.
    unsigned int* output;       // Packed RGBA8, bottom-up.
    // Depth-tested composite: first-hit view depth (distance along the camera axis, 1e4 = sky) per
    // render pixel, and its display-size copy stored right after the RGBA8 image in the same PBO.
    float* compositeDepth;
    float* outputDepth;
    PathStart* starts;          // walk queue (startCount entries, at most startCapacity)
    unsigned int* startCount;
    unsigned int startCapacity;
    F4* accum;                  // per-pixel radiance summed by the walk pass (zeroed every frame)
    F4* accumDiffuse;           // classic path: first surface's diffuse part (w: 1 valid, 2 caustic-lit)
    PixelInfo* pixelInfo;
    const OfflineParams* offline;   // offline launches only
    F4* env;                    // ENV_W x ENV_H radiance, w = luminance * sin(theta) sampling weight.
    float* envCdf;              // Row CDFs, row sums, marginal CDF, total (ENV_CDF floats).
    const F4* hdri;             // Optional equirectangular HDRI (top row = up), normalized on load.
    int hdriWidth, hdriHeight;
    unsigned int* histogram;    // EXPOSURE_BINS log-luminance bins.
    float* exposure;            // [0] adapted exposure, [1] metered average luminance.
};
static_assert(sizeof(Quad)==100 && sizeof(Vertex)==24 && sizeof(F4)==16 &&
              sizeof(PhotonCell)==16 && sizeof(Emitter)==128 && sizeof(LightSlot)==8 &&
              sizeof(PathStart)==68 && sizeof(PixelInfo)==32,"Unexpected device ABI");
