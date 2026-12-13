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
// Two grid levels around the camera: level 0 cells of LIGHT_CELL (+-64 blocks), level 1 cells of LIGHT_CELL x
// LIGHT_COARSE (16 blocks, +-256) for points beyond level 0 (the far tier of the traced region). Cell index of level 1
// = LIGHT_GRID^3 + local index; lightOrigin is level 0's, level 1's follows from it (lightLevelOrigin).
constexpr int LIGHT_LEVELS = 2, LIGHT_COARSE = 4;
constexpr int LIGHT_CELLS = LIGHT_GRID*LIGHT_GRID*LIGHT_GRID*LIGHT_LEVELS;
constexpr int CAMERA_FLOATS = 32;
constexpr int ENV_W = 128, ENV_H = 64;           // Lat-long environment used for lighting.
constexpr int ENV_CDF = ENV_W*ENV_H + 2*ENV_H + 1;
// Log2-luminance histogram (radiance units) over EXPOSURE_EV_MIN .. +SPAN: wide enough for any night and the sun's
// glints. Two diagnostic counters follow the bins, then two spare slots.
constexpr int EXPOSURE_BINS = 128;
constexpr float EXPOSURE_EV_MIN = -36.f, EXPOSURE_EV_SPAN = 42.f;
constexpr int EXPOSURE_SLOTS = EXPOSURE_BINS + 4;
// Exposure state (post.cu exposure): [0] exposure, [1] metered mean luminance, [2] mean history length (diagnostics).
// Bloom pyramid levels of the light look (post.cu bloomSource / bloomDown / bloomUp).
constexpr int EXPOSURE_STATE_FLOATS = 32, LOOK_LEVELS = 8;
constexpr int WAVE_PHASES = 7;            // see wavePhases() below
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
                       START_SCATTERONLY=32, START_LIGHT=64, START_REFLECT=128, START_FAR=256;
// Per-pixel values left by the primary pass for the walk and finish passes.
struct PixelInfo {
    float coverage, guideBase, virtualScale, tintR, tintG, tintB;
    float fog; int displayKind;    // live display only
};
constexpr int DISPLAY_DYNAMIC=1, DISPLAY_LEAF=2;
struct TurnResolve {
    unsigned* current;
    const unsigned* previous;
    unsigned long long motion;   // NGX: top-down displacement
    const F4* classic;           // OptiX: bottom-up position in the previous image
};
struct TerrainFog {
    float start, invRange, alpha, aerial;
    float rgb[3];              // vanilla fog colour, display encoded
    int sphere;
};
// ReSTIR DI (real time, flag RESTIR): one reservoir per pixel for the lamps at its primary surface. The sample is a lamp
// face (index into the emitter table) and the three numbers emitterPoint() turns into a point on it, so any pixel or
// frame re-evaluates it exactly; W = wsum / (M target(sample)) is the contribution weight in AREA measure (pixel- and
// frame-independent). light < 0: no sample.
struct ReservoirDI { int light; float r0, r1, r2, W, M, target, pad; };
// ReSTIR GI (real time, flag RESTIR_GI): one reservoir per pixel for the light its primary surface x1 receives from the
// diffuse lobe of a second surface x2 (reconnection vertex). The sample is x2 itself: its point, geometric normal facing
// the x1 it was found from, shading normal (octahedral, 16+16 bits each) and Dt = the radiance x2's diffuse lobe sends
// towards x1 divided by coupling(ns.wo) - the only factor of that lobe that depends on the outgoing direction - so any
// other x1 re-aims it exactly. W: unbiased contribution weight in AREA measure at x2 (frame- and pixel-independent);
// M: confidence (candidate count). x1 and its BSDF (normals, direction to its camera, diffuse + translucency and f0 +
// alpha as 8-bit values): the primary surface the reservoir belongs to, so the next frame can evaluate this pixel's
// target for other samples (pairwise MIS of spatio-temporal reuse). The walk pass writes the frame's own candidate in
// the same layout (W = 1 / its area density, M = 1).
struct ReservoirGI {
    float x, y, z, W;        // x2, contribution weight
    unsigned dt0, dt1;       // Dt (three halves) and the confidence M (half)
    unsigned ng, ns;         // x2 normals (octahedral)
    float x1, y1, z1;        // x1 (its direction to the camera: the previous camera position)
    unsigned n1g, n1s;       // x1 normals (octahedral)
    float target;            // x1's target of the kept sample (MIS weight of this input)
    unsigned diffuse1, f01;  // x1: diffuse RGB8 + translucency8, f0 RGB8 + alpha8
};
// Offline renderer (photo / cinema / reference): spectral tables, global light distribution, settings and
// accumulation buffers. Params.offline points to it during offline launches (device memory on the GPU,
// host memory for the CPU workers).
// Path guides of the Adaptive integrator (guide.cuh).
constexpr int GUIDE_BINS=64, GUIDE_STRIDE=66;   // directions per cell; training stride: bins, record count, cell size
constexpr int GUIDE_DISC=64;                    // sun disc histogram: GUIDE_DISC^2 bins over [-1,1]^2
// Tile-local Adaptive statistics: per pixel and mode CAND_STRIDE floats (candStats), per tile ADAPT_STATS floats
// (tileStats), per tile and mode ADAPT_MOMENTS floats (tileMoments), at most ADAPT_MAX_K path-traced samples per pixel.
constexpr int CAND_STRIDE=8, ADAPT_STATS=16, ADAPT_MOMENTS=5, ADAPT_MAX_K=8, PHOTON_STATS=9;
// candStats per pixel and mode: sums of the iteration estimates per channel (CS_R..CS_B), sum of their luminance-
// weighted squares sum_c Y_c c_c^2 (CS_Q: the error measure is sum_c Y_c Var_c like the queue's noise metrics - the
// variance of the luminance alone cancels colour noise, which with dispersion is most of the error), count, largest
// luminance, within-iteration sum of squares (PT) / caustic light (bidirectional), its degrees of freedom (PT)
constexpr int CS_R=0, CS_G=1, CS_B=2, CS_Q=3, CS_N=4, CS_MAX=5, CS_W=6, CS_DOF=7;
constexpr float GUIDE_FLOOR=.1f;                // uniform share inside a trained guide
constexpr float GUIDE_MIN_RECORDS=32.f;         // records before a cell is guided
constexpr int GUIDE_PHOTON=0, GUIDE_IMPORTON=1, GUIDE_RADIANCE=2, GUIDE_IMPORTANCE=3;   // record kinds (guide.cuh)
struct OfflineParams {
    const float* rgbTable;          // RGB_TABLE_RES^3 x 3 sigmoid coefficients (fitted on the host)
    const float* emitterCdf;        // global CDF over params.emitters by power (every emitter has p > 0)
    const unsigned int* emitterHash;// (instance + 1, quad, emitter index + 1) triples, open addressing
    unsigned int hashMask;          // table entries - 1 (power of two)
    F4* sum;                        // per pixel: RGB sum, w = samples
    F4* sumSq;                      // per pixel: sums of r^2, g^2, b^2 over w independent estimates (noise statistics;
                                    // SPPM / MLT publish the equivalent moments n (mean^2 + (n-1) variance))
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
    unsigned int* overflow;         // fixed-capacity stores that subsampled (reservoirs, unbiased; counts for the manifest):
                                    // [0] light vertices beyond 16 (BPT/MLT), [1] VCM vertex buffer (grown and redone),
                                    // [2] MLT splats beyond 31, [3] VCM connection copy beyond 16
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
    int lightPaths, iteration, bidirMode;   // 0 BPT, 1 VCM, 2 PPM, 3 BPT over shared light paths, 4 caustic photons only
    float radius;
    void* visible;                  // bidir::VisiblePoint per pixel (SPPM)
    F4* sppmDirect;                 // rgb sum of direct light, w iterations
    F4* sppmTau;                    // rgb tau, w radius^2
    F4* sppmPhi;                    // rgb flux of this iteration, w photon count (atomic)
    F4* sppmStats;                  // x photon statistic N
    F4* sppmNow;                    // this iteration's direct light (rgb)
    F4* sppmInst;                   // sums of the per-iteration estimates (rgb) ...
    F4* sppmInst2;                  // ... and of their squares (noise statistics only)
    unsigned int* rmaxBits;
    int photons;
    float emitted;
    float* mltF;                    // bootstrap contributions
    float* mltX; int* mltMod; float* mltBackup; int* mltBackupMod;   // primary samples [chain][mltDims]
    void* mltCur;                   // bidir::SplatList per chain (current state's contributions)
    float* mltFc;                   // current scalar contribution (< 0: not initialised)
    int* mltIter; int* mltLastLarge; unsigned int* mltRng; unsigned int* mltSeed;
    float* mltLarge;                // per chain: sum of f, of f^2 over large steps, number of large steps (normalisation)
    int chains, mutations, groups, mltDims;
    float mltB, mltTotal;
    float mltBRelVar;               // relative variance of the normalisation b (added to the noise statistics)
    float filmArea;                 // PSSMLT film area (pixels, filter margin included)
    float mltCap;                   // PSSMLT target cap (0 = none): min(f, cap), from an independent bootstrap half
    // Adaptive integrator (guided bidirectional transport, guide.cuh): a spatial hash of directional histograms,
    // trained from the previous iterations' light vertices (radiance guide for camera paths) and camera vertices
    // (importance guide for light paths), frozen while an iteration runs.
    unsigned int* guideKeys;        // slot keys (0 = empty), open addressing
    float* guideAccC; float* guideAccL;     // training sums [slot][GUIDE_STRIDE] (photons / importons)
    float* guideAccP;                       // training sums of path-traced radiance estimates (L / pdf)
    float* guideProbC; float* guideProbL;   // sampling tables [slot][GUIDE_BINS] (bin probabilities)
    float* guideAlphaC; float* guideAlphaL; // BSDF share of the defensive mixture per slot (1 = unguided)
    float* guideImp;                // importance density per slot (light-path scores for the sun disc)
    unsigned int guideMask;         // slots - 1
    int guide;                      // 1: sample and evaluate with the guides
    int guideTrain;                 // 1: record training data into the sums
    float* discAcc;                 // sun-disc emission histogram, training [GUIDE_DISC^2]
    float* discProb;                // sampling table [GUIDE_DISC^2] (bin probabilities over the square)
    float discAlpha;                // uniform share of the disc mixture (1 = uniform disc)
    float* candStats;               // Adaptive: per mode and pixel, CAND_STRIDE floats (CS_* above)
    int candidate;                  // Adaptive: candidate of this iteration (-1 = none)
    int ptImage;                    // __raygen__offline writes its samples to `image` (one per pixel) instead of sum
    float* techStats;               // Adaptive: luminance per technique group [64 slots x 4]
    int adaptiveMerging;            // Adaptive: 1 = the consistent estimator (VCM candidate allowed), 0 = unbiased only
    int measureOnly;                // __raygen__accumulate: candidate statistics only, the iteration stays out of the image
    // Tile-local Adaptive (16x16 pixel tiles): the mode of every tile in this iteration (0 path tracing, 1 bidirectional,
    // 2 idle), path-tracing samples per pixel of each tile, and the tile list a launch runs over (launch z = list index).
    const unsigned char* tileMode; const unsigned char* tileK; const unsigned int* tileList;
    int tilesX, tilesY;
    int ptTrainLight;               // path-traced camera vertices record importons (off when photons serve other tiles)
    float* tileStats;               // per tile: relative MSE per sample (PT, bidirectional), samples per pixel (PT, bidir), mean
    // Caustic merging in path-traced tiles (consistent Adaptive): pure caustic photons (bidir::Vertex.caustic) are also
    // chained per grid cell here; PT tiles merge them at every surface vertex and give their own BSDF hits of the same
    // paths (surface vertex -> specular chain -> sun / moon / lamp) weight 0. causticOwned: such paths are merging's,
    // so photons of that kind do not train the camera-side radiance guide.
    unsigned int* causticHead; unsigned int* causticNext; unsigned int* causticCount;
    // the same surface photons in a coarse grid (cell causticCell2 = 8 radius): merges whose radius is widened to the
    // pixel footprint (up to 4 radius) at camera vertices far away (PtCaustics::merge)
    unsigned int* causticHead2; unsigned int* causticNext2; float causticCell2;
    unsigned int* causticMedium; unsigned int* causticMediumCount; unsigned int causticMediumCapacity;   // medium ones (list)
    unsigned int* mediumHead;       // medium ones also in a grid of cell 2 mediumRadius (chained through causticNext):
    float mediumCell, mediumRadius; // volume merging at water vertices of PT tiles (PtCaustics::mergeVolume)
    int ptCaustics, causticOwned;
    const float* tileRel;           // per tile: 1 / reference brightness (variance-aware, relMSE-weighted guide training)
    int guideSecondMoment;          // path-traced guide training: 0 mean (default), 1 second moment (variance-aware), 2 the
                                    // same without the throughput factor (SPECTRALGI_GUIDE_MODE)
    int ptcOff;                     // diagnostics (SPECTRALGI_PTC_OFF): 1 light tracing, 2 connections, 4 surface merging, 8 volume merging, 16 camera beam
                                    // of the PT tiles' caustic estimators off (their paths go back to the path tracer)
    int waveSplit;                  // 1: a dispersive refraction splits the packet into single-wavelength branches (0: collapse
                                    // to the hero wavelength, SPECTRALGI_WAVE_SPLIT=0)
    int waveCrn;                    // 1: wavelength branches of one split share their random numbers (SPECTRALGI_WAVE_CRN=0: off)
    int laneCheap;                  // 1: a wavelength branch ending at its first vertex merges without connections (SPECTRALGI_LANE_CHEAP)
    int dispDiag;                   // diagnostics only (SPECTRALGI_DISP_DIAG, biased): 1 camera paths, 2 light paths treat every
                                    // interface as non-dispersive; 4 camera paths: only their first refraction is dispersive
    float* photonStats;             // Adaptive, per pixel (PHOTON_STATS): moments of the photon estimators' part of the PT
                                    // tiles' iteration estimates P (RGB), N = light paths: sum P (3), sum N sum_c Y_c P_c^2,
                                    // sum N P (3), sum N, count (colour-aware like the candidate statistics)
    int equiangular;                // 1: lamps are also sampled along every path segment in a scattering medium (equiangular,
                                    // offline.cuh equiNee) with three-way MIS; 0 off (SPECTRALGI_EQUI=0)
    float* tileMoments;            // Adaptive: per tile and mode (stride ADAPT_MOMENTS): this iteration's luminance sum and
                                    // pixel count, then the moments (sum, sum of squares, count) of the per-iteration tile means
    int reconnect;                  // Adaptive: camera-chain wavelength reconnection in path-traced tiles (recon.cuh), and light
                                    // paths split at every dispersive refraction (their lanes meet the reconnected camera paths)
    F4* reconImage;                 // reconnected lanes splatted into path-traced pixels in this iteration (__raygen__reconFold)
    F4* reconOwn;                   // each path-traced pixel's own iteration estimate (the fold completes its moments)
    unsigned int* reconStats;       // diagnostics (SPECTRALGI_RECON_STATS): starts, reconnected, failure reasons (recon.cuh)
    F4* ptScratch;                  // Adaptive, 4 per pixel: running sums of a path-traced pixel's samples in this iteration
    int ptSample;                   // the sample index this __raygen__tilePT launch takes (its tiles have k > ptSample)
    const unsigned char* tileRecon; // per tile: 1 = its path-traced pixels run the reconnection (null: every one does)
    unsigned int* reconTileCount;   // per tile: reconnected samples while the host decides tileRecon (else null)
    // Ray Reconstruction post-process of a cinema render (Cinema, -Dspectralgi.cinemaRr): every pixel's filter centre moves
    // to x + .5 + filmShift (the frame's jitter - .5) for every technique (camera rays, splats, reconnection), and the
    // first-surface AOV also sums the specular albedo (rgb) and roughness (w) per sample (null: not collected).
    float filmShift[2];
    F4* specular;
    float prevCamera[CAMERA_FLOATS];
    float probe[3];                 // mediumAt query point (__raygen__mediumAt)
    unsigned int* probeResult;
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
    int staticFrames;            // Identical frames (reference) or stationary projection and terrain (DLSS).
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
    // DLSS works in half precision internally: its colour input and output are pre-exposed (radiance x this, display
    // units; NGX InPreExposure). In raw radiance a night scene (~1e-6) was subnormal there, quantised, with a floor of
    // ~1.5e-7 that the dark-adapted eye model then showed as light in unlit rooms.
    float dlssPreExposure;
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
    float* compositeDepth;      // DLSS: a second plane tracks the minimum in the current jitter cycle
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
    float wavePhase[WAVE_PHASES];  // floating-origin phases of the water waves (wavePhases)
    int atlasUvHeight;          // atlas rows per unit v (0 = atlasHeight); offline snapshots append entity textures below
    unsigned int* histogram;    // EXPOSURE_BINS log-luminance bins.
    float* exposure;            // [0] adapted exposure, [1] metered average luminance.
    // ReSTIR DI (flag RESTIR): camera pass = initial candidates + temporal reuse -> restirTemporal; spatial pass ->
    // restirFinal (shaded by the walk at the primary vertex, the next frame's temporal input = restirPrev). Primary
    // surfaces: point (w: distance, <= 0 none) and shading normal, this frame and the previous one; restirHit: the
    // primary hit (4 words) so the spatial pass rebuilds the pixel's BSDF.
    ReservoirDI* restirTemporal;
    ReservoirDI* restirFinal;
    const ReservoirDI* restirPrev;
    F4* restirGeom;
    F4* restirNormal;
    const F4* restirPrevGeom;
    const F4* restirPrevNormal;
    unsigned int* restirHit;
    int restirPrevValid;        // the previous frame's reservoirs refer to this frame's emitter table
    int restirMode;             // tests (SPECTRALGI_RESTIR_MODE): 1 initial visibility, 2 final visibility kept for the
                                // next frame, 4 1/Z normalisation (else 1/M), 8 temporal reuse, 16 spatial reuse
    int restirCandidates, restirNeighbours;   // initial candidates per pixel, spatial neighbours
    float restirRadius, restirCap;            // spatial radius (pixels), temporal M cap (x candidates)
    // ReSTIR GI (flag RESTIR_GI): giCandidate = the walk's own sample of the frame (written at the primary vertex's
    // continuation), giThroughput = throughput up to x1 (w: 1 the walk produced the pixel's candidate state, 0 not
    // eligible); the GI pass (__raygen__restirGi, after the walk) combines it with the previous frame's reservoir
    // (giPrev, reprojected), shades the survivor into accum and stores giCurrent for the next frame.
    ReservoirGI* giCandidate;
    ReservoirGI* giCurrent;
    const ReservoirGI* giPrev;
    F4* giThroughput;
    int giPrevValid;
    int giMode;                 // tests (SPECTRALGI_GI_MODE): 1 temporal reuse, 2 spatial reuse
    float giCap;                // temporal M cap
    int giNeighbours;           // spatial reuse: neighbours (giMode & 2)
    float giRadius;             // spatial radius (pixels)
    int foliageOff;             // tests (SPECTRALGI_FOLIAGE=0): leaf faces all tested by light rays (scene.cuh foliageTested)
    int leafOff;                // tests (SPECTRALGI_LEAF=0): leaf texels scatter on their face plane (no leaf orientation)
    int serOff;                 // tests (SPECTRALGI_SER=0): no shader execution reordering (scene.cuh trace)
    // Distance tiers (real time, NativeBridge.tiers): camera paths whose primary hit lies beyond tierDistance (blocks; a
    // 16-block stochastic transition) are capped at tierBounces scattering vertices (START_FAR). 0 = no tiers.
    float tierDistance;
    int tierBounces;
    float coverageBand;         // width of the coverage fade before camera[C_RADIUS] (0: the old max(4, .42 radius))
    int depthCycle;             // DLSS: -1 starts the stationary depth window, +1 completes it
    TerrainFog fog;             // live display only; never part of a snapshot or light transport
    // Traced entities (real time): the section camera rays see instead of the game drawing its entities. They move
    // on their own, so the motion of their pixels needs where each quad corner was one frame ago: 4 x 3 floats per
    // quad of the instance entityInstance, relative to the floating origin (null: no such section this frame).
    const float* entityPrevious;
    unsigned int entityInstance;
};
// Floating-origin phase offsets of the procedural water waves (waterNormal in optics.cuh): with world = local + origin
// the waves at a local point equal those at the world point if each sine gets the origin's phase, reduced mod 2 pi
// in double precision here. [0], [1]: the domain warp along z / x, [2..6]: the five wave trains.
#if !defined(__CUDACC__) && !defined(__CUDACC_RTC__)
#include <cmath>
// The time terms of the waves are folded in here as well (time = camera block C_TIME, seconds): in float on the
// device, a world time of ~1e4 s added to the position term left a phase resolution of ~1e-3 rad, so the waves became a
// staircase in position on the scale of the manifold solver's finite differences (noisy, biased caustics) and of
// real-time pixels. Reduced mod 2 pi in double, every phase stays small.
inline void wavePhases(double originX, double originZ, double time, float* out) {
    const double dirX[5]={.96,-.55,.32,-.89,.71}, dirZ[5]={.28,.83,-.95,-.45,.70};
    const double wavelength[5]={5.3,3.1,1.9,1.17,.73};
    const double twoPi=6.283185307179586;
    // The device evaluates these constants in float: use the same float values so the phase is exact.
    auto f=[](double v) { return double(float(v)); };
    if (!(time>=0.0)) time=0.0;
    out[0]=float(std::fmod(f(.21)*originZ+f(.13)*time,twoPi));
    out[1]=float(std::fmod(f(.19)*originX-f(.11)*time,twoPi));
    for (int i=0;i<5;++i) {
        const float kf=2.f*3.14159265358979323846f/float(wavelength[i]);
        const double k=double(kf), omega=double(.55f*std::sqrt(9.8f*kf));
        out[2+i]=float(std::fmod(k*(f(dirX[i])*originX+f(dirZ[i])*originZ)-omega*time,twoPi));
    }
}
#endif
static_assert(sizeof(Quad)==100 && sizeof(Vertex)==24 && sizeof(F4)==16 &&
              sizeof(PhotonCell)==16 && sizeof(Emitter)==128 && sizeof(LightSlot)==8 &&
              sizeof(PathStart)==68 && sizeof(PixelInfo)==32,"Unexpected device ABI");
