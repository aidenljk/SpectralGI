#pragma once
// Independent live and offline renderers. Host only. Device ABI lives in shared.h.
#include "gpu_resources.h"
#include "host_option.h"
#include "cpu_scene.h"
#include "ray_queries.h"
#include "graphics_archive.h"
#include "ripples.h"
#include "water_mesh.h"
#include "solid_seams.h"
#include "diffusion_graph.h"
#include "adaptive_dispatch.h"
#include "recon_pilot.h"
#include "weather_record.h"
#include "emitter_profile.h"
#include "live/landscape.h"
#include "panel_models.h"
#include "panel_opacity.h"
#include "texture_residency.h"

#include <algorithm>
#include <chrono>
#include <random>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <limits>
#include <map>
#include <memory>
#include <mutex>
#include <condition_variable>
#include <thread>
#include <future>
#include <stdexcept>
#include <string>
#include <string_view>
#include <unordered_map>
#include <utility>
#include <vector>

namespace sgi {

// OptiX consumes immutable slices. Native callers can supply a private
// string. A read-only Java mapping is held by NativeBridge for the whole
// lifetime of the library, including background compiles and world reloads.
struct ProgramData {
    std::string storage;
    const std::string_view bytes;
    explicit ProgramData(size_t length):storage(length,'\0'),bytes(storage) {}
    explicit ProgramData(std::string_view mapped):bytes(mapped) {}
    ProgramData(const ProgramData&)=delete;
    ProgramData& operator=(const ProgramData&)=delete;
};
using ProgramImage=std::shared_ptr<const ProgramData>;

void installCelestialData(const char* stars,size_t bytes,const char* moon,size_t length,
                          const char* galaxy,size_t gridBytes);
void hostCelestialData(SkyDome& sky);

using Key = std::array<int, 3>;
// Section keys with y >= 4096 hold the offline snapshot's entities (key y + 8192): the same place as the terrain
// section, a key of its own (the snapshot's terrain stays untouched when entities move).
constexpr int ENTITY_KEY_Y = 8192, HORIZON_KEY_Y = -8192, LANDSCAPE_KEY_Y = -8193, STRIKE_KEY_Y = -16384;
// Entity sections are keyed at the camera's section with y + ENTITY_KEY_Y (seen by shadow rays, reflections and
// bounces only: the game draws those entities) or y + 2 ENTITY_KEY_Y (traced entities: camera rays see them too).
inline bool tracedEntities(const Key& k) { return k[1] >= 3*ENTITY_KEY_Y/2; }
inline bool distantTerrain(const Key& k) { return k[1]==HORIZON_KEY_Y || k[1]==LANDSCAPE_KEY_Y; }
inline int keyY(const Key& k) { return (distantTerrain(k) || k[1]==STRIKE_KEY_Y) ? 0 : tracedEntities(k) ? k[1]-2*ENTITY_KEY_Y : k[1] >= ENTITY_KEY_Y/2 ? k[1]-ENTITY_KEY_Y : k[1]; }
constexpr unsigned photonCapacity = 1u << 19;
constexpr std::size_t maxEmitters = 256;   // legacy sampling mode only
enum Program { Photons, Camera, Resolve, Display, EnvBake, EnvRows, EnvMarginal, Exposure, LightGrid, Walk, Finish, Restir, RestirGi, WalkGi, CloudVolume, CloudField, AirColumns, WeatherMap, CloudTransmission, SkyPlate, Precipitate, RainDevelop, WaterHeight, WaterMesh, LampImage, WaterPath, Miss, Hit, ProgramCount };
using CameraBlock = std::array<float, CAMERA_FLOATS>;

// One displacement drives the repeating cloud chart, all precipitation
// populations and the foam pattern. Read its two parts in double precision
// before taking a remainder or splitting into integer and fractional cells.
// The original scalar travel remains available for constant-wind clips.
struct WindDisplacement { double x,z; };
inline WindDisplacement windDisplacement(const float* c,double residual=0.) {
    const double speed=std::clamp(double(c[C_SPEED]),0.,28.);
    const double travel=c[C_TRAVEL_SET]>0?c[C_TRAVEL]:(double(c[C_TIME])+residual)*speed;
    return {double(c[C_OFFSET_X])+c[C_OFFSET_X+1]+std::cos(double(c[C_WIND]))*travel,
            double(c[C_OFFSET_Z])+c[C_OFFSET_Z+1]+std::sin(double(c[C_WIND]))*travel};
}

struct LocalEmitter {
    Emitter surface{};
    double cx{}, cy{}, cz{};         // World-space face center (absolute).
    Key key{};                       // Section; surface.corner is local to it until the table is built.
    float minU{}, minV{}, maxU{}, maxV{};
    unsigned material{}, quad{};     // quad = index within its section
    unsigned outside{0xffffffffu};   // medium outside the face (0 air, water material word), 0xffffffff unknown
    bool flatTint{};
};
struct PanelMasks {
    Buffer array;
    std::vector<unsigned char> patterns;
    unsigned level{};
};
struct PanelAsset {
    panelModel::Model model;
    std::shared_ptr<PanelMasks> opacity;
    Buffer quads,gas;
    panelOpacity::Rect coverage;
    bool opacityDisabled{};
    OptixTraversableHandle handle{};
};
struct PanelInstance {
    panelModel::Copy copy;
    std::shared_ptr<PanelAsset> asset;
};
struct Section {
    Buffer quads, gas, dryGas;
    residency::Footprint textures;
    OptixTraversableHandle handle{},dryHandle{};
    uint64_t gasBuild{},dryBuild{};
    waterMesh::Sheet water;
    waterMask::Bounds wetBounds;
    std::vector<waterMask::Volume> exclusions;
    std::unique_ptr<solidSeams::Layout> seams;
    unsigned geometryFlags{};
    bool mixedCutouts{};
    std::vector<PanelInstance> panels;
    unsigned regularCount() const { return panels.empty()?count:panels.front().copy.first; }
    CUdeviceptr cutoutOffsets() const {
        return mixedCutouts ? quads.get()+size_t(regularCount())*sizeof(Quad) : 0;
    }
    bool replaceWater{}, waterSides{};
    std::vector<LocalEmitter> lights;
    std::vector<windowSun::Pane> panes;
    weather::SurfaceTile surface;
    std::vector<diffusion::Face> patches;
    unsigned instance{};             // OptixInstance::instanceId of the current IAS
    unsigned count{};                // quads
    Buffer previous;                 // traced entities: the quads' corners one frame ago (setSectionPrevious)
    unsigned previousQuads{};        // 0: none (the section's pixels then move with the camera only)
    uint64_t revision{};             // live content hash or unique offline build number
    uint64_t shapeRevision{};        // live terrain with streamed detail, excluding eligible UVs
    std::vector<Quad> host;          // CPU workers (Embree), or explicit section diagnostics during replay
};
struct Position { float x, y, z; };
struct alignas(OPTIX_SBT_RECORD_ALIGNMENT) SbtHeader { char bytes[OPTIX_SBT_RECORD_HEADER_SIZE]; };

#pragma push_macro("SG")
#include "nrc.cuh"
#pragma pop_macro("SG")
static_assert(sizeof(NrcRecord)==15*sizeof(float));

// Row-major, row-vector (D3D style) matrices from the camera block.
inline void cameraMatrices(const CameraBlock& c, float* view, float* clip) {
    const float f[3]={c[3],c[4],c[5]}, r[3]={c[6],c[7],c[8]}, u[3]={c[9],c[10],c[11]};
    const auto d=[&](const float* a) { return a[0]*c[0]+a[1]*c[1]+a[2]*c[2]; };
    const float m[16]={r[0],u[0],f[0],0, r[1],u[1],f[1],0, r[2],u[2],f[2],0, -d(r),-d(u),-d(f),1};
    const float t=c[12], a=c[13], zn=.05f, zf=1000.f;
    const float q[16]={1/(a*t),0,0,0, 0,1/t,0,0, 0,0,zf/(zf-zn),1, 0,0,-zn*zf/(zf-zn),0};
    std::copy(m,m+16,view);
    std::copy(q,q+16,clip);
}
// tests: SPECTRALGI_FOLIAGE=0 makes light rays test every leaf face again (scene.cuh foliageTested)
// tests: SPECTRALGI_LEAF=0 drops the leaf orientation of foliage texels (scene.cuh unpack, Bsdf::leaf)
inline int leafOff() { static const int off=std::getenv("SPECTRALGI_LEAF") && std::getenv("SPECTRALGI_LEAF")[0]=='0' ? 1 : 0; return off; }
inline int serOff() { static const int off=std::getenv("SPECTRALGI_SER") && std::getenv("SPECTRALGI_SER")[0]=='0' ? 1 : 0; return off; }
inline int foliageOff() { static const int off=std::getenv("SPECTRALGI_FOLIAGE") && std::getenv("SPECTRALGI_FOLIAGE")[0]=='0' ? 1 : 0; return off; }
inline float halton(unsigned i, unsigned base) {
    float f=1, r=0;
    for (; i; i/=base) { f/=base; r+=f*(i%base); }
    return r;
}

// SPECTRALGI_PROFILE=1: per-stage GPU times (events on the render stream), averaged over 120
// frames and printed to stderr. Synchronizes every frame, so only for measurements.
struct StageProfiler {
    bool on=GetEnvironmentVariableA("SPECTRALGI_PROFILE",nullptr,0)>0;
    bool check=GetEnvironmentVariableA("SPECTRALGI_STAGE_SYNC",nullptr,0)>0;
    std::array<CUevent,32> events{};
    std::array<const char*,32> names{};
    // A changing preset can add or remove optional stages. Sum by stage name
    // so that their neighbours do not inherit time from a missing kernel.
    std::vector<std::pair<std::string,double>> sums;
    int count{}, frames{};
    void mark(CUstream stream,const char* name) {
        if (check) {
            const auto result=cuStreamSynchronize(stream);
            if(result!=CUDA_SUCCESS) {
                std::fprintf(stderr,"[SpectralGI] CUDA failure after %s (%d)\n",name,int(result));
                std::fflush(stderr);
                CU(result);
            }
        }
        if (!on || count>=int(events.size())) return;
        if (!events[count]) CU(cuEventCreate(&events[count],CU_EVENT_DEFAULT));
        names[count]=name;
        CU(cuEventRecord(events[count++],stream));
    }
    void finish() {
        if (!on || count<2) { count=0; return; }
        CU(cuEventSynchronize(events[count-1]));
        auto add=[&](std::string_view key,float ms) {
            auto it=std::find_if(sums.begin(),sums.end(),[&](const auto& entry){return entry.first==key;});
            if(it==sums.end()) sums.emplace_back(key,ms);
            else it->second+=ms;
        };
        for (int i=1;i<count;++i) {
            float ms=0;
            CU(cuEventElapsedTime(&ms,events[i-1],events[i]));
            std::string_view name=names[i];
            add(name,ms);
            // Retain the original total across frames with and without
            // queued transmission. The three sub-stages share its prefix.
            if(name.substr(0,5)=="walk.") add("walk",ms);
        }
        if (++frames==120) {
            std::fprintf(stderr,"[SpectralGI] stage ms:");
            for (const auto& [stage,ms]:sums) std::fprintf(stderr," %s %.3f",stage.c_str(),ms/frames);
            std::fprintf(stderr,"\n");
            sums.clear(); frames=0;
        }
        count=0;
    }
    ~StageProfiler() { for (auto e : events) if (e) cuEventDestroy(e); }
};

// The JNI layer snapshots these settings into the live renderer. Offline jobs never read live state.
struct DisplayOptions {
    float bloom{}, night{};
    TerrainFog fog{};
    float tierDistance{}, coverageBand{}, lightRange{48};
    int tierBounces{3};
};

void optixLog(unsigned level, const char* tag, const char* message, void*);

// Host-only timing for one cinema stratum. A negative duration keeps
// the standalone camera exposure. Zero freezes particle motion.
struct WeatherExposure {
    float duration=-1.f, residual=0.f;
    float shutter(const float* camera) const {
        if(duration>=0.f) return duration;
        const float seconds=camera[C_SHUTTER];
        return seconds>0.f?std::clamp(seconds,.001f,.05f):1.f/80.f;
    }
    double clock(const float* camera) const { return double(camera[C_TIME])+residual; }
};

class Renderer {
public:
    DisplayOptions display;
    Device gpu; // Must outlive every allocation and timer.
    void initialize(ProgramImage image, bool offlineOnly);
    void setAtlas(int width, int height, const unsigned char* pixels, int extra=0);
    void copyAlbedo(int width,int height,int x,int y,int w,int h,int step,unsigned char* destination) const;
    void copyPbr(int w,int h,unsigned char* spec,unsigned char* normal) const;
    void updateAtlas(int x, int y, int width, int height, const unsigned char* pixels, size_t pitch=0);
    void setSection(Key key, const Quad* quads, unsigned count,const landscape::Face* packed=nullptr);
    void setTerrainEdge(int x,int z,int side,const unsigned char* distance);
    void setSectionPrevious(Key key, const float* positions, unsigned count);
    void remove(Key key);
    void reset();
    bool install(graphics::Archive program,const CameraBlock& camera,const weather::Record& record);
    std::vector<float> wavelengthRules() const;
    // Optional nonblocking poll. Actual rendering still accepts an unseen
    // program synchronously (headless drivers and offline capture).
    bool prepareLive(int flags,graphics::Mask mask);
    double render(GLuint pbo, int w, int h, const CameraBlock& camera, int flags, int bounces, int photonGrid, unsigned medium);
    void setHdri(int w, int h, const float* rgb);
    // The normalised HDRI as the device uses it (snapshots carry it, so offline renders see the same sky).
    void setHdriNormalized(int w, int h, const F4* image);
    const std::vector<F4>& hdriImage(int& w, int& h) const { w=hdriWidth; h=hdriHeight; return hdriHost; }
    // Atlas rows per unit v: the block atlas height when entity textures are appended below it (0 = whole atlas).
    void updateEntityAtlas(int x,int y,int w,int h,const unsigned char* pixels) {
        require(atlasUvRows>0 && y>=atlasUvRows && x>=0 && x<=atlasWidth-w && y<=atlasHeight-h,
                "entity patch outside reserved rows");
        updateAtlas(x,y,w,h,pixels);
    }
    void setAtlasRows(int rows);
    void uploadDetail(int x,int y,int side,const unsigned char* pixels,int first,int rows);
    // Medium around a point of the offline scene (keyframed cinema cameras; see mediumAt in offline.cuh).
    unsigned mediumAt(float x, float y, float z);
    // The free camera can ask for a probe after the current wave mesh
    // and entity instances are ready. The result is reusable at this time.
    static constexpr unsigned ProbeCamera=~0u;
    unsigned frameMedium() const { return allEmitters?offline.cameraMedium:lastMedium; }
    void setPbr(int w, int h, const unsigned char* spec, const unsigned char* normal);
    void setPbr(int w,int h,const materialPage::Slabs& spec,const materialPage::Slabs& normal);
    void publishPbr(int w,int h,int extra,std::shared_ptr<materialPage::Images> next);
    float exposure();
    std::array<float,2> nightResponse() const;
    // Display units per radiance unit for this frame (manual exposure, else the last read-back adapted one): the scale
    // of the DLSS pre-exposure and of the radiance cache's training units (same value within a frame).
    float displayScale(const CameraBlock& camera) const {
        const float e=camera[27]>0 ? camera[27] : (exposureCache[0]>0 ? exposureCache[0] : .83f);
        return std::clamp(e,1e-4f,1e8f);
    }
    // DLSS keeps its own history (the classic resolve does not run): -1 = not applicable.
    float historyLength();
    int lightCount() const { return emitterCount; }
    unsigned long long lightRevision() const { return lightTableVersion; }
    void readback(void* out, size_t capacity, bool depth=false);
    void readLinear(void* out, size_t capacity);
    void readReconstructed(void* out, int w, int h);
    void releasePbo(GLuint pbo);
    // Java keeps the camera within ~1.5k blocks of a 1024-aligned origin and sends positions relative to it.
    void setOrigin(double x, double z);
    // Configures DLSS Ray Reconstruction for an output size (outW=0 disables it). Returns the
    // render size to use, or false (OptiX denoiser fallback) with a reason in dlssStatus().
    bool configureDlss(int outW, int outH, int quality, int* sizes);   // sizes: optimal w,h, min w,h, max w,h
    const std::string& dlssStatus() const { return dlss.status; }
    bool dlssActive() const { return dlss.active; }
    // Neural radiance cache training kernels (nrc.ptx, plain CUDA).
    void loadNrc(const char* ptx);
    // ---- offline renderer (a second instance holds the snapshot scene; integrators in offline.cuh)
    bool allEmitters{};                     // light table over every emitter, global power CDF, hash
    std::vector<Emitter> emitterHost;
    void attachOfflinePrograms(ProgramImage programs);
    void initializeOffline(ProgramImage programs);
    void prepareOffline(int w,int h,const OfflineParams& settings,const CameraBlock& camera,const CameraBlock& prev,bool reset,bool cpuOnly,
                        bool queries=false,WeatherExposure exposure={});
    void queryRays(const ray::Input* input,ray::Output* output,unsigned count);
    double renderOffline(int samples,int tileX,int tileY,int tileW,int tileH);
    double renderDetail(int samples,int x,int y,int w,int h,float* sum,float* sq);
    void startCpu(int threads);
    void readOverflow(unsigned* out);
    void aovPass(bool setup);
    bool offlinePrecipitation(float* layer,int w,int h);
    void offlineWaterPath(float* out,int w,int h,unsigned char* visible=nullptr);
    bool offlinePrecipitation(float* layer) { return offlinePrecipitation(layer,offlineW,offlineH); }
    size_t filmBytes() const {
        require(offlineW>0 && offlineH>0,"offline renderer is not prepared");
        return size_t(offlineW)*offlineH*sizeof(F4);
    }
    int offlinePasses() const { return int(offline.pass); }
    int offlineIteration() const { return bidirIterations; }
    void resumeOffline(const float* sum,const float* sumSq,const float* albedo,const float* normal,
                       const float* motion,int pass,int iteration);
    std::string adaptiveSummary() const;
    bool cameraAdaptive() const { return offline.integrator==7 && offline.adaptiveMerging==5; }
    void setAdaptiveWarm(int warm) { adaptiveWarm=warm; }
    void setAdaptiveBudget(float seconds,float samples,bool waterCamera,bool canopyCamera) {
        adaptiveSeconds=seconds; adaptiveSamples=samples; adaptiveWaterCamera=waterCamera;
        adaptiveCanopyCamera=canopyCamera;
    }
    std::vector<float> starGuide();
    void readOffline(float* sum,float* sumSq,float* albedo,float* normal,float* motion);
    // Ray Reconstruction post-process of cinema frames: the next prepareOffline shifts the film by (sx, sy) pixels (the
    // frame's jitter - .5) and, with guides, sums the specular albedo + roughness AOV (read with readSpecular).
    float filmShift[2]{}; bool rrGuides{};
    Buffer oSpecular;
    void setFilm(float sx,float sy,bool guides) { filmShift[0]=sx; filmShift[1]=sy; rrGuides=guides; }
    void readSpecular(float* out);
    // DLSS Ray Reconstruction on host frames (NGX row order: top row first): colour rgba (pre-exposed), diffuse /
    // specular albedo rgba, normal + roughness rgba (world), linear view depth, motion (render pixels, to the previous
    // frame) -> output rgba (pre-exposed). Input size must be the mode's optimal render size for the output size.
    void rrDenoise(int w,int h,int outW,int outH,int quality,const float* color,const float* diffuse,const float* specular,
                   const float* normals,const float* depth,const float* motion,float jitterX,float jitterY,const CameraBlock& camera,
                   float frameMs,float preExposure,bool reset,float* output);
    offline::CpuScene exportCpuScene();
    // Cinema: OptiX temporal denoiser on float RGB frames (flow from the motion AOV, previous denoised frame).
    void denoiseTemporal(int w,int h,const float* color,const float* albedo,const float* normal,const float* motion,
                         const float* previous,float* output,bool first);
    OptixDenoiser cinemaDenoiser{};
    int cinemaW{}, cinemaH{};
    // Cinema post: OptiX temporal denoiser with 2x upscaling (input w x h -> output 2w x 2h), its previous output kept here.
    void denoiseUpscale(int w,int h,const float* color,const float* albedo,const float* normal,const float* motion,float* output,bool first);
    OptixDenoiser upDenoiser{};
    int upW{}, upH{};
    Buffer uState, uScratch, uColor, uAlbedo, uNormal, uFlow, uAvg, uOut[2], uGuide[2];
    size_t uGuidePixel{};
    unsigned uFrame{};
    Buffer cState, cScratch, cColor, cAlbedo, cNormal, cFlow, cPrevious, cOutput, cGuide[2];
    size_t cGuidePixel{};
    unsigned cFrame{};
    void loadPost(const char* ptx) {
        CU(cuModuleLoadDataEx(&postModule,ptx,0,nullptr,nullptr));
        const auto status=cuModuleGetFunction(&expandLandscape,postModule,"expandLandscape");
        if(status==CUDA_ERROR_NOT_FOUND) expandLandscape=nullptr;
        else checkCuda(status,"landscape decoder");
        CU(cuModuleGetFunction(&postDisplay,postModule,"display"));
        CU(cuModuleGetFunction(&postWaterMotion,postModule,"waterReproject"));
        CU(cuModuleGetFunction(&postDome,postModule,"displayDome"));
        CU(cuModuleGetFunction(&postLamps,postModule,"displayLamps"));
        CU(cuModuleGetFunction(&postGraded,postModule,"displayGraded"));
        CU(cuModuleGetFunction(&postExposure,postModule,"exposure"));
        CU(cuModuleGetFunction(&postFlashVotes,postModule,"flashVotes"));
        CU(cuModuleGetFunction(&postFlashExposure,postModule,"flashExposure"));
        CU(cuModuleGetFunction(&postBloomSource,postModule,"bloomSource"));
        CU(cuModuleGetFunction(&postBloomDown,postModule,"bloomDown"));
        CU(cuModuleGetFunction(&postBloomUp,postModule,"bloomUp"));
        // Existing display modules can still render the original planes.
        // The host clears the optional glow tail before each launch.
        const auto glowStatus=cuModuleGetFunction(&postRasterGlow,postModule,"rasterGlow");
        if(glowStatus==CUDA_ERROR_NOT_FOUND) postRasterGlow=nullptr;
        else checkCuda(glowStatus,"raster glow");
    }
    ~Renderer();
private:
    bool holdsOptix{};
    OptixDeviceContext optix{};
    struct LivePipeline {
        OptixModule module{};
        std::array<OptixProgramGroup, ProgramCount> groups{};
        OptixPipeline handle{};
        std::array<OptixShaderBindingTable,Miss> tables{};
        Buffer records;
        ~LivePipeline();
    };
    enum LiveModule : unsigned { FixedWalk, ProgrammableWalk, SpectralCamera, OfflineTables, LiveModules };
    struct LinkedLive {
        std::unique_ptr<LivePipeline> pipeline;
        std::array<SbtHeader,ProgramCount> headers{};
    };
    std::array<std::future<LinkedLive>,LiveModules> pendingLive;
    LiveModule chooseLive(bool spectral,graphics::Mask mask) const;
    LinkedLive linkLive(LiveModule kind,bool background) const;
    void selectLive(LiveModule module);
    ProgramImage liveImage;
    std::array<std::string_view,LiveModules> liveCode{};
    std::array<std::unique_ptr<LivePipeline>,LiveModules> livePipelines{};
    LivePipeline* live{};
    Buffer launchParams, indices, vertices, scratch, instances, sectionTable, ias, emitterTable, atlas;
    Buffer sample, guides[2], histories[2], photons, standalone, compositeDepth;
    // Primary pass -> walk queue -> finish pass (the walk does not carry the primary pass's state).
    Buffer startQueue, startCounter, accum, accumDiffuse, pixelInfo;
    Buffer postWaterPath;
    // ReSTIR DI (flag 256): temporal reservoirs, final reservoirs and primary surfaces (ping-pong), primary hits
    Buffer restirTemporal[2], restirFinal[2], restirGeom[2], restirNormal[2], restirHit;
    bool restirPrevOk{};        // last frame wrote final reservoirs for the current emitter table and size
    bool restirSpatial{};       // spatial reuse pass on (SPECTRALGI_RESTIR_MODE bit 16; off by default)
    // ReSTIR GI (flag 512): the walk's candidates, reservoirs (ping-pong), throughput up to the primary vertex
    Buffer giCandidate, giReservoir[2], giThroughput;
    bool giPrevOk{};            // last frame wrote GI reservoirs at this size with the same bounce count
    int giBounces{-1};
    CUevent ngxDone{};          // DLSS evaluation complete (recorded on the legacy stream, waited on by ours)
    CUevent ngxInputs{};        // DLSS inputs written (recorded on our stream, waited on by the legacy stream)
    Buffer lightNodes,lightPower,visibleLamps;
    bool localLighting=false;
    bool groupedLights=false;
    unsigned long long lightTableVersion{};
    unsigned emitterMask=0;
    Buffer env, envCdf, histogram, exposureState, hdri, lightCells, specAtlas, normalAtlas;
    Buffer lighting, reflectance, lightingHistories[2], resolved;
    Dlss dlss;
    StageProfiler profile;
    CUmodule nrcModule{};
    // Display / exposure CUDA kernels (post.ptx); the OptiX raygen versions are the fallback.
    CUmodule postModule{};
    CUfunction expandLandscape{};
    Buffer landscapeInput;
    struct InstalledEdge {
        Buffer distance;
        int x{},z{},side{};
        TerrainEdge view(double originX,double originZ) {
            if(!side) return {};
            return {distance.as<unsigned char>(),float(16.*x-originX),float(16.*z-originZ),side};
        }
    } edges[2];
    unsigned previousEdge{};
    bool edgePending{};
    CUfunction postFlashVotes{}, postFlashExposure{};
    CUfunction postWaterMotion{},postDome{},postLamps{};
    Buffer opticalRays[2];
    bool opticalValid=false;
    float opticalJitter[2]{};
    void waterMotionPass(const Params& p);
    // The flash meter shares the allocation but never the eye adaptation.
    static constexpr unsigned FLASH_OFFSET=4;
    static_assert(FLASH_OFFSET+3<=EXPOSURE_STATE_FLOATS);
    float flashReadback=-1.f;
    CUfunction postDisplay{}, postGraded{}, postExposure{}, postBloomSource{}, postBloomDown{}, postBloomUp{};
    CUfunction postRasterGlow{};
    void runDisplay(const Params& p,int outW,int outH,bool dlssPath,CUdeviceptr rasterGlow);
    // Light look: bloom pyramid levels and their coarse-to-fine sums (half display size down).
    Buffer bloomLevel[LOOK_LEVELS], bloomSum[LOOK_LEVELS];   // float4 texels (aligned loads; w unused)
    Buffer displayHistory;
    unsigned turnFrames{};
    Buffer bloomFlag;                                        // != 0: some pixel above the bloom threshold this frame
    CUfunction nrcTrain{}, nrcAdam{}, nrcInfer{};
    Buffer nrcParams, nrcGrads, nrcMoment, nrcVariance, nrcRecords, nrcCount, nrcQueries, nrcQueryCount, nrcValid;
    int nrcSteps{};
    bool nrcResetPending{};
    void initNrc();
    bool lastDlss{};
    std::chrono::steady_clock::time_point lastFrameClock{};
    std::array<float,12> envKey{};
    bool envBaked{}, sceneChanged{}, terrainChanged{};
    bool surfaceDirty=true,runoffValid=false;
    Buffer retainedRain;
    CUfunction rainStorageKernel{};
    void prepareRunoff(SurfaceGrid& grid);
    weather::SurfaceAtlas surfaceAtlas;
    Buffer surfaceColumns,impulses,hullAir,cascadeOffset,cascadeSheets;
    weather::ripples::Field rippleField;
    WaveField waves{};
    climate::Field climateMap{};
    std::vector<weather::FogVolume> localFog;
    weather::BubbleField airSources;
    Buffer climateData,particleLayers;
    struct OceanCache {
        CUfunction modes{},rows{},cols{},slopes{},reduce{},breakRows{},breakCols{};
        Buffer spectrum,work,controls,moments,history;
        sea::Wind wind{};
        double time=-1.;
        bool valid=false,historyValid=false;
    } ocean;
    void prepareSea(const CameraBlock& camera);
    void initEnvironmentKernels();
    graphics::Archive program;
    graphics::View shaders{};
    Buffer programWords;
    graphics::PostVariants postVariants{};
    std::vector<F4> weightedProgram;
    bool dynamicProposal{};
    Buffer skyMap,airColumns,particles,cloudTransmission,rainProfiles,skyTransmission,glowField,cloudDaylight;
    Buffer cloudParallax;
    Buffer starCells,starEntries,lunarFlux,starlightGrid;
    int lunarPhase=-1;
    struct AtmosphereCache {
        std::string_view code;
        CUmodule module{};
        CUfunction balance{},direct{},phase{},bounce{},view{},key{},stars{},droplets{};
        Buffer source,irradiance;
        float turbidity=-1.f,solar=-2.f,height=-1.f,deck=-1.f,moon=-1.f;
        bool detailed=false,streaming=false;
    } atmosphereCache;
    void solveAir(const CameraBlock& camera,bool fullQuality);
    void prepareDroplets(const CameraBlock& camera,bool clouds,bool incident);
    Buffer diffusionFaces,diffusionSlots;
    diffusion::Graph diffusionGraph;
    uint64_t diffusionKey{};
    double diffusionX{},diffusionZ{};
    std::array<float,12> shadowKey{};
    std::array<float,12> chartKey{};
    void preparePrecipitation(Params& p,int w,int h);
    void launchPrecipitation(const Params& p);
    // Allocation and texture object share a lifetime. The anisotropic table
    // is only needed when a graphics program requests a grain direction.
    struct LookupVolume {
        CUtexObject texture{};
        CUarray array{};
        void create(int w,int h,int d,const void* values,unsigned channels=1);
        void release() noexcept;
    };
    LookupVolume boundaryTable,brushedTable;
    CUtexObject cloudTexture{}, chartTexture{};
    CUarray cloudArray{}, chartArray{};
    Buffer chartPixels;
    bool volumeReady{};
    SkyDome sky{};
    bool skyValid{}, airReady{}, glowResident{}, glowResolved{};
    std::array<float,44> skyKey{};
    std::array<float,3> skyAnchor{};
    Buffer cloudProfile,cloudColour,cloudSingle;
    float cloudProfileKey=0.f,cloudDiscKey=0.f;
    std::shared_ptr<cloudDrops::Aperture> cloudKernel;
    void prepareCelestialData(const CameraBlock& camera);
    void prepareSky(const CameraBlock& camera,bool fullQuality,int outputW,int outputH);
    void prepareSurface(const CameraBlock& camera);
    struct WaterState {
        Buffer cells,heights,history,faces,gas,dryIndices,columns;
        std::vector<WaterTop> lookup;
        OptixTraversableHandle handle{};
        waterMesh::Window window{};
        std::vector<WaterPatch> atEye;
        unsigned count{},fine{};
        bool dirty=true,moving{};
        WaveField previous{};
        float eye[3]{};
    } water;
    struct SprayState {
        std::vector<Quad> parcels;
        Buffer faces,gas;
        OptixTraversableHandle handle{};
        std::array<float,9> previous{};
        Wake impacts[MAX_WAKES]{};
        unsigned hullStamp{};
        bool dirty=true, falls=false, local=false;
    } spray;
    Buffer mistBuffer,bubbleBuffer;
    std::vector<MistNode> mistNodes,bubbleNodes;
    void prepareSpray(const CameraBlock& camera);
    void prepareWater(const CameraBlock& camera);
    void maskedSection(const Key& key,Section& section,bool dry);
    bool matchSeams(const Key& key,Section& section);
    void refreshSeams();
    unsigned waterAtEye(CameraBlock& camera,unsigned medium);
    void prepareStrike(const CameraBlock& camera);
    Key strikeKey{};
    std::array<F4,STROKE_SAMPLES> strikeLight{};
    int recentChange{};
    int hdriWidth{}, hdriHeight{}, pbrWidth{}, pbrHeight{};
    std::vector<F4> hdriHost;        // host copy of the normalised HDRI (snapshots, CPU workers)
    int atlasUvRows{};
    uint64_t transmissionRetry{};    // avoid allocating every frame under memory pressure
    unsigned transmissionDemand{};   // complete spectral splits, including inline overflow
    unsigned startDemand{};          // additional starts requested beyond one per pixel
    bool spectralActive{};
    bool panesDirty=true;
    std::array<float,3> paneSun{};
    void prepareSpectralWalk(const CameraBlock& camera);
    void preparePathStarts(size_t pixels,unsigned starts,bool spectral,int flags);
    Buffer bNow, bInst, bInst2, bProbe;
    // Asynchronous GPU->CPU copies: a slot is read only after its event completed, and never
    // overwritten while its copy may still be in flight.
    struct Readback { float* host{}; CUevent done{}; uint64_t frame{}; unsigned capacity{}; bool pending{}, spectral{}; };
    Readback exposureSlots[2];
    float exposureCache[3]{};
    uint64_t exposureCacheFrame{};
    uint64_t linearFrame=~0ull;      // Frame whose linear image is in `resolved` (classic path only).
    void collectReadbacks();
    int lightOrigin[3]{};
    bool lightGridDirty{true};
    float lightRangeUsed{-1};             // lightRange of the current table (a change rebuilds it)
    int staticFrames{};
    OptixDenoiser denoiser{};
    Buffer denoiseState, denoiseScratch, albedo, motion, flow, normalGuide, denoised[2], internalGuide[2];
    int denoiseWidth{}, denoiseHeight{}, prevWidth{}, prevHeight{};
    size_t guidePixelBytes{};
    bool temporalDenoiser{}, denoiseValid{};
    std::array<Staging, 8> uploads{};
    unsigned uploadCursor{}, indexCapacity{};
    std::array<Timer, 3> timers{};
    uint64_t rendered{};
    double lastMs{};
    std::map<Key, Section> sections;
    // Only resident section placements own GPU models. Evict on the last unload.
    std::unordered_multimap<size_t,std::weak_ptr<PanelAsset>> panelCache;
    panelOpacity::Cache panelMasks;
    std::unordered_multimap<size_t,std::weak_ptr<PanelMasks>> opacityCache;
    Buffer panelTable;
    unsigned panelCount{},panelBase{};
    int panelSubdivision{};
    void invalidateOpacity(int x,int y,int w,int h);
    bool buildPanelOpacity(PanelAsset& asset);
    void instancePanels(Section& section,const Quad* data,size_t live);
    std::shared_ptr<PanelAsset> panelAsset(panelModel::Model&& model);
    std::vector<waterMask::Volume> dryVolumes;
    Buffer dryTable;
    void collectDryVolumes();
    bool seamsDirty=false;
    // Size reports arrive asynchronously. Never retain a pointer to a
    // section across edits, unloads, camera moves or dimension changes.
    struct GasBatch {
        struct Job { Key key; uint64_t build; bool dry; CUdeviceptr positions{}; };
        std::array<Job,96> jobs{};
        size_t count{};
        bool submitted{};
        Buffer sizes;
        Staging results;
        void submit(Device& gpu);
    };
    std::array<GasBatch,3> compaction;
    GasBatch* openBatch{};
    struct Lane {
        CUstream stream{};
        CUevent done{};
        Buffer scratch;
        bool prepare(Device&,size_t bytes);
        ~Lane() {
            if(stream) cuStreamDestroy(stream);
            if(done) cuEventDestroy(done);
        }
    };
    std::array<Lane,8> lanes;
    static constexpr size_t batchLimit=16u<<20;
    Buffer prepared;
    size_t preparedBytes{};
    bool serialBuilds{};
    CUdeviceptr deferPositions(size_t bytes,CUdeviceptr compact);
    void buildBatch();
    void releaseBuildStorage();
    uint64_t buildNumber{};
    size_t compactedCount{},compactSkipped{},compactStale{},compactSavings{};
    CUdeviceptr compactSize(const Key& key,Section& section,bool dry);
    void finishCompaction();
    std::unordered_map<GLuint, CUgraphicsResource> pbos;
    std::vector<unsigned char> cpuAtlas;
    std::shared_ptr<materialPage::Images> materials;
    bool detailMaps{};
    residency::Cache textures;
    unsigned residentMaps{};
    void publishTextures();
    void directTextures();
    lightProfile::Patches lampPatches;
    int atlasWidth{}, atlasHeight{}, emitterCount{}, width{}, height{}, lastFlags{-1}, lastBounces{}, lastGrid{};
    unsigned lastMedium{};
    enum class LiveSource { None, Resolved, Denoised, Dlss };
    LiveSource reconstructionSource{};
    graphics::Mask reconstructionStages{};
    float reconstructionGain{};
    bool sceneDirty{true}, lightsDirty{true}, historyValid{}, lastStandalone{};
    int outputWidth{}, outputHeight{};   // Size of the last frame's 8-bit output (display size with DLSS).
    Key nearLightCell{};
    CameraBlock previous{};          // Camera relative to the floating origin (as sent by Java).
    double originX{}, originZ{};     // Floating origin (blocks): device coordinates are world - origin.
    // Each family gets an independent OptiX pipeline. A photo pays only for the estimators it uses.
    enum Family { Core, Bdpt, Vcm, Sppm, Mlt, AdaptiveTiles, Reconnect, Queries, Manifold, Film, CameraTiles,
                  CameraReconnect, LiveSpectrum, SingleSpectrum, FamilyCount };
    Buffer queryInput,queryOutput;
    enum OfflineProgram { OPath, OBdpt, OAccumulate, OVcmLight, OVcmCamera, OSppmCamera, OSppmGrid, OSppmPhoton, OSppmUpdate,
                          OMltSample, OMltPublish, OMediumAt, OGuideBuild, OTilePT, OTileBidir, OTileStats, OTileFold,
                          OReconFold, OTilePTRecon, OQueries, OManifold, OGuides, OSpectral, OBdptLight, OTransmit,
                          OCameraBuild, OCameraPT, OCameraFold, OCameraConnect, OfflinePrograms };
    Buffer bReconImage, bReconOwn;      // wavelength reconnection: splats and own estimates of path-traced pixels
    Buffer bReconStats;                 // its diagnostics counters (SPECTRALGI_RECON_STATS)
    Buffer bReconTile, bReconTileCount; // per tile: runs the reconnection / reconnected samples while deciding that
    unsigned reconStatsIter=0;
    // Adaptive integrator (mode 7): guide tables, sun-disc histogram, candidate statistics and the schedule state.
    Buffer gKeys, gAccC, gAccL, gAccP, gProbC, gProbL, gAlphaC, gAlphaL, gImp, gDiscAcc, gDiscProb, gCand, gTileMom, gPhot,
           gTileMode, gTileK, gTileList, gTileStats, gTileRel, gPtScratch;
    struct IterationEvents {
        std::array<CUevent,6> points{};
        const std::array<CUevent,6>& get() {
            for(auto& e:points) if(!e) CU(cuEventCreate(&e,CU_EVENT_DEFAULT));
            return points;
        }
        ~IterationEvents() { for(auto e:points) if(e) cuEventDestroy(e); }
    } iterationEvents;
    unsigned lastCausticPhotons=0;   // pure caustic photons stored by the last light pass (Adaptive)
    // Tile-local Adaptive state (offline mode 7): per 16x16 tile the decided mode (0 PT, 1 bidirectional) and the
    // path-tracing samples per pixel; costs per sample from timed launches.
    struct AdaptiveState {
        bool ready=false;
        int width=0,height=0,merging=-1;
        int start=0;                 // global iteration this run (or resumed run) started at: the schedule is relative
        int tilesX=0, tilesY=0, imageIterations=0, nextBuild=1, vcmIterations=0, decisions=0, forced=-1, parity=0;
        double cPT=0, cBD=0;         // ms per path-traced CAMERA sample, per bidirectional pixel (light pass included), EMA
        double cOverhead=0;          // ms per iteration outside the GPU launches (host, queue, readbacks), EMA
        double lastStartMs=0;        // wall clock of the previous iteration's start (overhead measurement)
        double msGpu=0;              // GPU time of the previous iteration
        std::vector<double> ptIters, ptInvK;   // per tile: PT iterations in its statistics and their sum of 1/k
        bool caustics=false;         // PT tiles merge pure caustic photons (consistent setting) ...
        int causticEmpty=0;          // ... until 8 light passes in a row stored none (re-checked every 64 iterations)
        double causticPhotons=0;     // mean pure caustic photons per light pass (summary)
        double cCausticPath=0;       // ms per light path of a caustic-only light pass (EMA)
        double msFullPass=0;         // ms of a full (bidirectional) light pass (EMA), paths in fullPaths
        int fullPaths=0;
        double cBDcam=0;             // ms per bidirectional pixel, camera pass only (EMA)
        int trials=20, nextMeasure=28, period=8;  // first calibration, next probe and image iterations between probes
        int probeShift=0;
        bool warm=false;               // started from the previous frame's state (cinema, offlineWarmAdaptive 1)
        float discAlpha=1.f;           // uniform share of the sun-disc mixture (1 = no disc table yet)
        // time accounting for the summary (render.txt): GPU ms of light passes, PT and bidirectional launches, the rest
        // of the GPU work, host overhead; image and measuring iterations separately
        double sumLight=0, sumPT=0, sumBD=0, sumGpu=0, sumMeasureGpu=0, sumOverhead=0, sumRecon=0; int timedImage=0, timedMeasure=0;
        // light paths per pass (0: one per merging pixel, the start), chosen jointly with the tiles (adaptiveDecide);
        // mean of 65536 / N over the path-traced iterations the statistics hold (their photon variance ~ 1 / N)
        int lightPaths=0; double invNSum=0; int invNCount=0;
        // camera-chain wavelength reconnection: the job's setting, path-traced samples counted with it, the share of them
        // that reconnected (checked once after 4 per pixel) and whether it was switched off for the rest of the job
        int reconSetting=-1; double reconPT=0, reconShare=-1; bool reconOff=false, reconCounting=false;
        ReconPilot reconPilot;
        // ... and per tile (decided at the same time): 1 = its path-traced pixels run the reconnection (empty: all do)
        std::vector<unsigned char> reconTile; std::vector<double> reconTileSamples; int reconTiles=0;
        AdaptiveDispatch dispatch;
        AdaptiveDispatch::Bytes mode, k, probeMode, probeK;
        std::string log;
    } adaptive;
    void startAdaptive();
    static int cameraTileSamples();
    bool cameraSequence(int samples) const;
    void adaptiveIteration();
    void adaptiveDecide();
    bool useWaterBeam() const {
        const bool water=offline.cameraMedium?(offline.cameraMedium&255u)==3u:offlineCamera[19]>.5f;
        return water && offline.volumes && !(offline.ptcOff&(1|8|16));
    }
    size_t adaptiveLightFloor(size_t pixels, bool caustics) const;
    int adaptiveWarm=0;                // next offline job: 0 cold, 1 continue guides + tile decisions (no measuring), 2 guides only
    float adaptiveSeconds=0.f,adaptiveSamples=0.f;
    bool adaptiveWaterCamera=false,adaptiveCanopyCamera=false;
    float waterCameraShare=-1.f,canopyCameraShare=-1.f;
    void vcmPass(float radius,int lightPaths,bool camera=true);
    struct OfflinePipeline {
        OptixModule module{};
        OptixPipeline handle{};
        std::array<OptixProgramGroup,OfflinePrograms+2> groups{};
        Buffer records;
        ~OfflinePipeline();
    };
    // CPU linking never writes the renderer's staging ring, active bank,
    // launch parameters or stream. Publish the complete table on the render thread.
    struct LinkedFamily {
        std::unique_ptr<OfflinePipeline> pipeline;
        std::array<SbtHeader,OfflinePrograms+2> headers{};
        std::array<int,OfflinePrograms> slots{};
        unsigned count{}, miss{}, hit{};
    };
    LinkedFamily linkFamily(Family family,std::string_view ptx,bool monolithic,bool background=false,graphics::Mask stageMask=0) const;
    LinkedFamily linkSpecialized(Family family,std::string_view ptx,graphics::Mask stageMask,bool background) const;
    void publishFamily(Family family,LinkedFamily linked);
    static size_t transmissionLimit();
    static int cameraSplits();
    bool transmissionReady();
    void prepareAdaptive(bool reconnect);
    bool allowsCameraMerging() const { return offline.adaptiveMerging==1 || offline.adaptiveMerging==2; }
    Family reconnectFamily() const;
    bool reconOutsideFilm=false;
    bool reconSmallView=false;
    float reconWaterShare=-1.f;
    void preparePrograms(int mode,bool reconnect);
    void compileFamily(Family family);
    ProgramImage offlineImage;
    struct OfflineBank {
        std::future<LinkedFamily> spectrum, transmission;
        graphics::Mask boundMask{};
        bool transmitFailed{};
        std::array<std::string_view,FamilyCount> familyPtx{};
        std::array<std::unique_ptr<OfflinePipeline>,FamilyCount> compiled{};
        OptixPipeline pipelines[OfflinePrograms]{};
        OptixShaderBindingTable tables[OfflinePrograms]{};
    };
    // Fixed, general, and one optional mask-specialised bank per renderer.
    // No eviction or growth when packs or dimensions change repeatedly.
    OfflineBank banks[3]{};
    OfflineBank& spectrumBank(graphics::Mask mask,bool preparing);
    bool pollTransmission(OfflineBank& target);
    OfflineBank* bank=&banks[0];
    Buffer offlineBlock, rgbTable, emitterCdf, emitterHash, oSum, oSumSq, oAlbedo, oNormal, oMotion;
    struct PhotonStorage {
        Buffer vertices, count, pathHead, pathNext, gridHead, gridNext;
        Buffer fineHead, fineNext, coarseHead, coarseNext, causticCount;
        Buffer mediumList, mediumCount, mediumHead;
        void prepare(Device& gpu,OfflineParams& pass,unsigned entries,bool sppm);
        size_t bytes() const;
    } photonStorage;
    Buffer bOverflow, bDebug, bImage, bVisible, bDirect, bTau, bPhi, bStats, bRmax,
           bMltF, bMltX, bMltMod, bMltBackup, bMltBackupMod, bMltCur, bMltFc, bMltIter, bMltLast, bMltRng, bMltSeed;
    bool cpuParticipated{};
    int bidirIterations{}; bool mltReady{}; double mltTotal{}, mltBootSum{}, mltBootSq{}; int mltBootCount{};
    Buffer bMltLarge;
    void launchOffline(OfflineProgram program,unsigned w,unsigned h,unsigned depth=1);
    int bdptSide=256;
    void launchTiles(OfflineProgram program);
    void launchChunks(OfflineProgram program,int count);
    void bidirIteration();
    // Launch block shared by every offline program (and the env / light-grid bakes of prepareOffline).
    Params offlineLaunch(int w,int h,const CameraBlock& camera) const;
    void fillShared(Params& p) const;
    std::shared_ptr<const offline::PhotonPackets> photonPackets;
    OfflineParams offline{};
    int offlineW{}, offlineH{};
    CameraBlock offlineCamera{};
    WeatherExposure particleTime;
    OptixTraversableHandle scene{};
    // Nonzero only for an IAS built with ALLOW_UPDATE. A new child,
    // pointer, transform or mask always takes the full sceneDirty path.
    unsigned refittableInstances{};
    bool waterBoundsDirty{};
    bool waterSides{};
    Transfer transfer(size_t bytes) {
        Staging& s = uploads[uploadCursor++ % uploads.size()];
        s.prepare(gpu.stream, bytes);
        return Transfer(s);
    }
    void uploadTexture(Buffer& buffer, const void* src, size_t bytes);
    void upload(Buffer& buffer, const void* src, size_t bytes) {
        if (!bytes) return;
        buffer.reserve(gpu, bytes);
        auto t = transfer(bytes);
        std::memcpy(t.data(), src, bytes);
        t.to(buffer.get(), 0, bytes);
    }
    void ensureIndices(unsigned quads);
    enum class Build { Static, Dynamic, Refit };
    OptixTraversableHandle build(OptixBuildInput& input,Buffer& output,Build mode=Build::Static,CUdeviceptr compact=0);
    OptixTraversableHandle triangles(unsigned count,unsigned stride,CUdeviceptr indexBuffer,
                                     unsigned flags,Buffer& output,Build mode=Build::Static,CUdeviceptr compact=0,
                                     CUdeviceptr offsets=0);
    void rebuildScene();
    void rebuildDiffusion();
    void gatherEmitter(Section& section, const Key& key, const Quad& q, unsigned index, unsigned& seen) const;
    void selectLights(const CameraBlock& camera);
    void invalidate(Key key);
    void launch(Program program, unsigned w, unsigned h);
    struct LiveFrame;
    void prepareLiveView(LiveFrame& frame, bool interactive);
    void prepareLiveInputs(LiveFrame& frame);
    void prepareLiveGuides(LiveFrame& frame);
    void prepareLiveReservoirs(LiveFrame& frame);
    void traceLiveFrame(LiveFrame& frame);
    void reconstructLiveFrame(LiveFrame& frame);
    void finishLiveFrame(LiveFrame& frame);
    void sizeFrame(int w, int h, bool classic);
    void prepareDenoiser();
    void denoise(const Buffer& color, unsigned next, bool temporal);
};

} // namespace sgi
