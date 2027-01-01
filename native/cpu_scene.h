#pragma once
// Ownership boundary between the CUDA renderer and the Embree workers. One definition for both translation units.
#include "shared.h"
#include "material_pages.h"
#include <array>
#include <memory>
#include <string>
#include <vector>

namespace cloudDrops { class Aperture; }

namespace offline {
void gradeImage(const graphics::View& program,const graphics::PostView& view,float* rgb,int width,int height,
                const float* water=nullptr);
const RainProfile* rainProfiles();
void cloudProfile(CloudProfile& profile,float phase,float aperture,
                  std::shared_ptr<cloudDrops::Aperture>& kernel);
const std::vector<float>& rgbCoefficients();
class PhotonPackets;
struct CpuScene {
    std::vector<std::vector<Quad>> quads;          // by IAS instance id
    std::vector<std::array<float,3>> offsets;      // section translation (key*16 - origin)
    std::vector<unsigned char> atlas; int atlasW=0, atlasH=0;
    std::shared_ptr<const materialPage::Images> materials;
    std::vector<Emitter> emitters; std::vector<LightSlot> cells; int lightOrigin[3]{};
    std::vector<LightPower> lightPower;
    std::vector<F4> env; std::vector<float> envCdf;
    std::vector<unsigned> emitterCdf; std::vector<unsigned> emitterHash; unsigned hashMask=0;
    bool groupedLights=false;
    float camera[CAMERA_FLOATS]{}; int width=0, height=0, flags=0;
    OfflineParams settings{};
    std::shared_ptr<const PhotonPackets> photonPackets; // immutable order shared with the GPU launch owner
    std::vector<F4> hdri; int hdriW=0, hdriH=0;     // the GPU's normalised HDRI (same sky on both devices)
    int atlasUvRows=0;                               // block atlas rows per unit v (entity textures below)
    WaveField waves{};
    climate::Field climateMap{};
    std::vector<waterMask::Volume> dryVolumes;
    unsigned waterInstance{},waterRate{},waterFine{};
    std::vector<WaterTop> waterTop;
    graphics::View shaders{};
    std::vector<F4> program;
    std::vector<F4> dome;
    std::vector<GlowWeights> glow;
    std::vector<CloudLight> cloudDaylight;
    std::vector<CloudProfile> cloudProfile;
    std::vector<F4> cloudColour;
    std::vector<float> cloudSingle;
    SkyDome sky{};  // scalar state only, references are bound by the CPU worker
    std::vector<diffusion::Face> diffusionFaces;
    std::vector<unsigned> diffusionSlots;
    std::vector<F4> airColumns;
    std::vector<unsigned> cloudNoise,cloudField;
    std::vector<float> cloudTransmission,skyTransmission;
    std::vector<SurfaceColumn> columns;
    std::vector<unsigned char> retained;
    std::vector<unsigned> cascadeOffset;
    std::vector<Cascade> cascadeSheets;
    std::vector<ImpulseTile> impulses;
    std::vector<F4> aeration;
    std::vector<float> seaHeight;
    std::vector<F4> seaHistory;
    std::vector<MistNode> mist,bubbles;
};

void cpuStart(CpuScene&& scene,int threads);
void cpuStop();
void cpuClose();
size_t cpuFilmBytes();
void cpuRead(float* sum,float* sumSq,float* albedo,float* normal);
void lookImage(const float* rgb,int w,int h,float exposure,float bloom,float night,float* out,const graphics::View& program,
               const float* camera,const float* water=nullptr,const signed char* surfaces=nullptr,float spread=0.f);
void lookBloomWeightsHost(float bloom,float* eta);   // optics.cuh lookBloomWeights (bloom pyramid level weights)
int cpuPasses();
int cpuNextSeed();
int cpuSnapshotPasses();
void cpuResumeAt(unsigned seed,unsigned limit=0);
void cpuOverflow(unsigned* out);
size_t vertexBytes();
size_t chainBytes();
size_t visibleBytes();
size_t splatListBytes();
}
