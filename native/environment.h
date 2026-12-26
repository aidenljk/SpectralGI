#pragma once
#include "cloud_angles.h"
#include "precipitation_field.h"
// Camera extension shared with api/Environment.java. A 32-float camera retains the earlier rendering model.
// Wire format: fixed extension, optional climate grid, optional height
// profile, optional snow and droplets, graphics. The launch block contains
// the fog and snow coefficients. The climate grid and BVH live separately.
constexpr int C_OPTIONS=128, OPTION_FLOATS=32, C_FOG=C_OPTIONS+OPTION_FLOATS;
constexpr int C_FOG_Y=C_FOG+1, C_FOG_SCALE=C_FOG+2, C_FOG_G=C_FOG+3;
constexpr int C_SNOW=C_FOG+4, C_GRAIN_RADIUS=C_SNOW+1;
// Lunar diameter is stored in degrees in the capture and converted
// once on the host to 1 - cos(half angle). Zero keeps the legacy cone.
constexpr int C_MOON_OM=C_SNOW+2, CAMERA_FLOATS=C_MOON_OM+1;
constexpr float OPTION_TAG=-73912.f, OPTION_VERSION=1.f, FIELD_VERSION=2.f, FOG_VERSION=3.f, BOTH_VERSION=4.f;
constexpr int OPT_DARK_ADAPTATION=64, OPT_DAYLIGHT_BALANCE=128; // host development and display, no extra data
constexpr int C_WHITECAPS=C_OPTIONS+3, C_DROPLETS=C_OPTIONS+4;
// The optional phase profile is either a nonnegative liquid radius
// (zero for the legacy analytic phase) or ICE_PROFILE minus a fraction
// of smooth crystals, in [-3,-2]. The two are mutually exclusive.
constexpr float ICE_PROFILE=-2.f;
constexpr int C_OFFSET=C_OPTIONS+5, C_OFFSET_X=C_OPTIONS+6, C_OFFSET_Z=C_OPTIONS+8, C_OFFSET_END=C_OPTIONS+10;
constexpr int C_CONVECTION=C_OFFSET_END;
// One moving pressure footprint. Positions are chronological, at uniform
// intervals. A zero count leaves every following field reserved.
constexpr int C_HULL=C_CONVECTION+1, C_HULL_LEVEL=C_HULL+1, C_HULL_AGE=C_HULL+2,
              C_HULL_STEP=C_HULL+3, C_HULL_GAIN=C_HULL+4, C_HULL_PATH=C_HULL+5, HULL_POINTS=8;
static_assert(C_HULL_PATH+2*HULL_POINTS==C_FOG,"hull camera layout");
constexpr int C_SUN=14, C_DAYLIGHT=17, C_TIME=18, C_UNDERWATER=19, C_SKY=20, C_RADIUS=23,
              C_MOON=24, C_RAIN=25, C_EV=26, C_MANUAL=27, C_AMBIENT=28, C_HDRI_GAIN=29, C_HDRI_TURN=30,
              C_HAZE=31, C_FEATURES=32, C_THUNDER=33, C_FLASH=34, C_PRECIP=35, C_WIND=36, C_SPEED=37,
              C_SWELL=38, C_WET=39, C_COVER=40, C_CLOUD_BASE=41, C_THICKNESS=42, C_TURBIDITY=43,
              C_AURORA=44, C_STARS=45, C_CLOUD_SCALE=46, C_RAIN_SCALE=47,
              C_TRAVEL=48, C_TRAVEL_SET=49, C_SHUTTER=50, C_ROLLOFF=51, C_HORIZON=52, C_GROUND=53, C_DIFFUSION=56,
              C_STRIKE=57, C_STRIKE_TOP=60, C_STRIKE_POWER=61, C_STRIKE_SEED=62,
              C_WAKE_COUNT=63, C_WAKES=64,
              C_RANGES=104, HORIZON_RANGES=24;
constexpr unsigned SKY_MODEL=1u, VOLUME_CLOUDS=2u, WATER_WAVES=4u, WET_SURFACES=8u, PRECIPITATION=16u, WATER_IMPULSES=32u;
constexpr unsigned WATER_GEOMETRY=64u, WATER_GEOMETRY_FINE=128u, WATER_CASCADES=256u, WATER_SPRAY=512u;
constexpr unsigned WATER_MIST=1024u, RAIN_BOWS=2048u, ROUGH_SOLIDS=4096u, AERIAL_PERSPECTIVE=8192u;
constexpr unsigned WATER_SPECTRUM=16384u, LANDSCAPE_EXTENT=32768u, ROUGH_DIFFUSE=65536u, NATURAL_WATER=131072u;
constexpr unsigned PERCEPTUAL_DISPLAY=262144u, STELLAR_SKY=524288u;
constexpr unsigned LUNAR_PROFILE=1u<<20, MOON_SHIFT=21, FEATURE_LIMIT=1u<<24;
constexpr unsigned SPRAY_MATERIAL=10u; // unresolved whitewater
// Surface spawns already move to the outgoing side of the boundary.
// A phase vertex is in the interior and can be arbitrarily close to a
// wall. A second clearance here let both continuations and shadow rays
// leave sealed volumes. Exclude zero-distance queries only at this scale.
constexpr float TRACE_NEAR=1.e-8f;
constexpr unsigned LIQUID_DROP=11u;    // optically resolved, closed surface

// Stackless hierarchy of finite scattering kernels. At a fork the two
// triples are min/max coordinates and skip points past the subtree.
// A leaf has a positive peak, a centre and reciprocal half-axes.
struct MistNode {
    float x,y,z,peak;
    float u,v,w;
    unsigned skip;
};
struct MistField {
    const MistNode* nodes;
    unsigned count;
};
constexpr int MAX_WAKES=8, WAKE_STRIDE=5, WAVE_TRAINS=8, WAVE_PHASES=7;

// Highest rain-blocking surface and water level in each horizontal block column, plus shelter at the shore.
// Origins are in the same camera-relative coordinates as hit points. A null grid means unobstructed sky.
struct SurfaceColumn { float roof, water, fetch, solid; };
struct SurfaceGrid {
    const SurfaceColumn* columns;
    int width, height;
    float x,z;
    // Only a hint for proposing a reflection. A hand-built grid with
    // no summary still works by probing the water columns.
    enum Levels : unsigned { Mixed, Dry, Flat } levels;
    float pool;
    const unsigned char* retained;  // film storage per column in units of 1/64, null when dry
};
// A continuous exposed vertical sheet draining into a lower water body.
// Coordinates are relative to the same stationary horizontal grid as SurfaceColumn.
// axis is +/-1 for an outward x normal, +/-2 for an outward z normal.
struct Cascade { float edge,start,end,crest,pool; int axis; };
constexpr int FALL_TILE=8;
constexpr float FALL_RANGE=4.f;
struct CascadeGrid {
    const unsigned* offset;   // one prefix range per FALL_TILE x FALL_TILE bin
    const Cascade* sheets;
    int tiles;
};
// A periodic tile in cloud-base coordinates. Layer 0 stores transmission through
// the full column. Successive levels start higher, and the implicit top is clear.
struct CloudShadow {
    float* samples;
    int width, layers;
    float base, invHeight;
    float offsetX, offsetZ, scale;
};
// Scene-linear, equirectangular sky. The texels are followed by the
// clear-beam key irradiance and a compact quadrature of the active stroke.
constexpr int STROKE_SAMPLES=16;
constexpr int PLATE_W=384, PLATE_H=216, PLATE_BYTES=4*PLATE_W*PLATE_H;
constexpr int CLOUD_DIM=128, CLOUD_CHART=256, AIR_X=384, AIR_H=128;
// Differential area per steradian, convolved with the finite solar disc.
// Tables at 0.6, 4 and 24 mm/h. Lambda varies from 360 to 830 nm in 5 nm
// intervals, antisolar angle from 12 to 76 degrees in 0.1 degree intervals.
constexpr int RAIN_ANGLES=641,RAIN_WAVELENGTHS=95,RAIN_PROFILES=3;
struct RainProfile {
    F4 rgb[RAIN_ANGLES];
    float phase[RAIN_WAVELENGTHS][RAIN_ANGLES];
};
struct RainOptics {
    const RainProfile* table;
    int lower;                // blend profiles lower and lower+1
    float blend;
    float scatter,loss;       // unresolved and total cross section per metre
    float height;             // height of the rainfall column above the eye
};
// Three independent angular weights, in the upper half of the sky map.
// The first three entries store RGB responses for importance sampling.
constexpr int GLOW_HEADER=6; // positive sampling primaries, then signed display primaries
struct GlowWeights { float x,y,z; };
// A cloud phase profile covers a finite uniform source disc. The neutral
// projection is only used by the legacy night fill. The short table in
// projected instead includes the actual solar / lunar spectrum and the
// atmospheric column to the cloud deck.
struct CloudProfile {
    float phase[cloudDrops::wavelengths][cloudDrops::angles];
    F4 neutral[cloudDrops::angles];
};
struct CloudOptics {
    const CloudProfile* table;
    F4* projected; // colour by angle, followed by the incident direction
    float* amplitude;
    int first,end;
    bool ice; // selects the angular grid for the active table
};
struct CloudFactors { float beam,sky,single; };
// Angular factors for the direct beam at cloud altitude and the diffuse
// incident sky. Directional moments and wavelengths remain in columns.
struct alignas(8) CloudLight { float beam,sky; };
struct CloudDaylight {
    CloudLight* weights;
    int first,end; // contiguous texel range intersecting the cloud layer
};
// Equatorial grid. A record is present in every cell overlapped by
// the largest supported stellar footprint. Axes rotate with the world.
constexpr int STAR_COLS=512,STAR_ROWS=256, GALAXY_WIDTH=1024, GALAXY_HEIGHT=512;
constexpr float STAR_RADIUS=.0064f,STAR_SIGMA=.00057f;
struct StarEntry {
    F4 direction; // J2000 unit vector and effective temperature in kelvin
    F4 radiance;  // integrated RGB and radiometric scale at 560 nm
};
struct StarMap {
    const unsigned* ranges;
    const StarEntry* records;
    F4 hour0,hour6,north;
    float intensity;
    bool baked;
    const unsigned* galaxy; // diffuse stellar radiance, equatorial J2000
};
constexpr int MOON_SIDE=512, MOON_CAPS=8;
struct LunarDisc {
    const float* values;
    F4 east,north,axis; // axis.w holds the optional cone aperture
    int phase;
    int caps; // live water only, four floats per cap after the full-resolution profile
};
// An optional perspective patch follows the camera on a long lens.
// It sits after the key and lightning records in the RGB dome. Scalar
// fields have their own, shorter prefixes. The base sphere remains
// complete for secondary rays.
struct SkyPatch {
    F4 forward,right,up; // unit camera basis, half extents in right.w and up.w
    int width,height;
};
struct SkyDome {
    SkyPatch patch;
    // Residual translation from the cached cloud view. w selects the
    // affected hemisphere (+/-1), an interior layer (2), or the measured
    // visible opacity centroid (3).
    // Zero outside live reuse.
    F4 cloudMotion;
    float* cloudParallax; // bounded inverse distance on the spherical grid
    F4* map;
    int width,height;
    unsigned long long cloud,chart; // 3D turbulence and 2D weather, both periodic
    F4* columns;
    unsigned* noise;
    unsigned* field;
    float u,v,scale,convection;
    float pulseScatter,pulseLoss,pulsePhase; // unresolved drops seen by the lightning integral
    int detailed,groundBands,displayGlow;
    int reserved; // Preserve the host and device offsets of the following fields.
    CloudShadow shadow;
    RainOptics rain;
    // Only simultaneous rainbows and clouds need a second compositing weight.
    float* airTransmission;
    GlowWeights* glow;
    CloudDaylight daylight;
    CloudOptics drops;
    StarMap stars;
    LunarDisc moon;
};
// Local disturbance and spray cycles also line up with the 64-second
// foam field. Both must divide the captured simulation clock period.
constexpr int WEATHER_DAY=86400, WEATHER_CYCLE=3200;
static_assert(WEATHER_DAY%WEATHER_CYCLE==0 && WEATHER_CYCLE%64==0);
constexpr int RAIN_LAYERS=4, RAIN_GRID=44;
struct Drift {
    int x,y,z,periodY;
    float dx,dy,dz;
    float vx,vy,vz,ceiling;
    float probability,radius;
};
struct Precipitation {
    F4* pixels;
    int width,height;
    float shutter,sway;
    const Drift* layers;
    unsigned phases;
    // Offline only. Each aperture position first resolves its own
    // optical depths before the premultiplied layers are averaged.
    F4* exposure;
    float pupilX,pupilY,invFocus;
    int sample,samples;
};
struct Wake { float x,y,z,age,strength; };
// Local displacement samples are at cell centres. The patch starts at
// floor(event centre) - RIPPLE_HALF in world coordinates, independent of
// camera position. A pool need not cover the entire patch.
constexpr int RIPPLE_RATE=8, RIPPLE_HALF=6, HULL_RATE=4;
constexpr int RIPPLE_N=(2*RIPPLE_HALF+1)*RIPPLE_RATE, RIPPLE_AREA=RIPPLE_N*RIPPLE_N;
constexpr int HULL_SIDE=RIPPLE_N/HULL_RATE;
static_assert(HULL_SIDE<=32 && HULL_SIDE*HULL_RATE==RIPPLE_N,"wake component mask");
struct ImpulseTile {
    float left,top,level,rate;
    unsigned wet[HULL_SIDE]; // connected component, one bit per block
    float height[RIPPLE_AREA];
};
// Near-field water patches use an integer, camera-local anchor. Adjacent
// cells, even in different sections, agree exactly at a shared corner.
struct WaterPatch { float x,y,z; unsigned material,open; };
// A 64x64 grid covers all fine tiles (support <= 29 blocks) relative to
// the snapped anchor. Only the highest layer is a sunlight proposal.
// All layers remain in the intersection structure.
constexpr int WATER_LOOKUP=64;
struct WaterTop { float level; unsigned tile; };  // one-based, zero for a dry column
struct WaterMeshBuild {
    const WaterPatch* cells;
    float* heights;
    Quad* faces;
    float* positions;
    unsigned fine,rate,instance; // one-based instance id in the tracing passes, zero when inactive
    float radius,offsetX,offsetZ;
    const WaterTop* top;
};
#include "sea/grid.h"
struct WaveField {
    F4 train[WAVE_TRAINS]; // xz wave vector, height amplitude in blocks, reduced phase
    Wake wake[MAX_WAKES];
    int count, wakes;
    unsigned hullStamp; // nonzero when a moving pressure tile follows the point impacts
    float legacy[WAVE_PHASES];
    float rain,clock,driftX,driftZ;
    int cellX,cellZ;
    SurfaceGrid surface;
    CascadeGrid falls;
    MistField mist,bubbles;
    sea::Field ocean;
    const ImpulseTile* impulses;  // point impacts followed by optional hull, or null for legacy rings
    const F4* aeration;            // optional air moments on the hull tile
    const climate::Field* climate; // rain, snow and dry biome weights
};

#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
#define SG_WAVE_CONST __host__ __device__ constexpr
#else
#define SG_WAVE_CONST constexpr
#endif
struct WaveTrain { float x,z,wavelength,slope; };
SG_WAVE_CONST WaveTrain legacyTrain(int i) {
    switch (i) {
        case 0: return {.96f,.28f,5.3f,.030f};
        case 1: return {-.55f,.83f,3.1f,.026f};
        case 2: return {.32f,-.95f,1.9f,.019f};
        case 3: return {-.89f,-.45f,1.17f,.013f};
        default: return {.71f,.70f,.73f,.008f};
    }
}
#undef SG_WAVE_CONST

#if !defined(__CUDACC__) && !defined(__CUDACC_RTC__)
inline bool darkAdaptation(const float* c) {
    return c[C_OPTIONS]==OPTION_TAG && (int(c[C_OPTIONS+1]-OPTION_VERSION)&OPT_DARK_ADAPTATION)!=0;
}

#include <cmath>
#include "rainfall.h"
namespace weather {
constexpr double TAU=6.283185307179586;
// Closest periodic angular velocity. The maximum change is half
// a revolution per day even for the slowest analytic wave.
inline double periodicRate(double omega) { return std::round(omega*(WEATHER_DAY/TAU))*(TAU/WEATHER_DAY); }
inline float phase(double x) { return float(std::remainder(x,TAU)); }
inline float bound(float x,float lo,float hi) { return x<lo?lo:x>hi?hi:x; }
}

// Host-side double precision phase reduction is essential at large world coordinates and long game times.
// Keep the float wave vectors used by the GPU before multiplying by the double precision origin.
inline void wavePhases(double x,double z,double time,float* out) {
    time=time>0.0?std::fmod(time,double(WEATHER_DAY)):0.;
    out[0]=weather::phase(.21f*z+weather::periodicRate(.13)*time);
    out[1]=weather::phase(.19f*x-weather::periodicRate(.11)*time);
    for (int i=0;i<5;++i) {
        const WaveTrain wave=legacyTrain(i);
        const float k=float(weather::TAU)/wave.wavelength, omega=.55f*std::sqrt(9.8f*k);
        out[2+i]=weather::phase(double(k)*(wave.x*x+wave.z*z)-weather::periodicRate(omega)*time);
    }
}
inline WaveField waterField(double x,double z,const float* camera,SurfaceGrid surface,double residual=0,bool regional=false) {
    WaveField f{};
    double time=camera[C_TIME]>=0.f?std::fmod(double(camera[C_TIME])+residual,double(WEATHER_DAY)):-1.;
    if(time<0. && camera[C_TIME]>=0.f) time+=WEATHER_DAY;
    wavePhases(x,z,time,f.legacy);
    f.surface=surface;
    // Separate integer origins from fractional offsets. The surface
    // shower field shares the precipitation layer's drop distribution.
    f.clock=time>=0.f?float(std::fmod(time,double(WEATHER_CYCLE))):0.f;
    f.cellX=int(std::floor(x)); f.cellZ=int(std::floor(z));
    f.driftX=float(x-f.cellX); f.driftZ=float(z-f.cellZ);
    const float rain=regional?camera[C_RAIN]:camera[C_PRECIP];
    if(time>=0.f && rain>0.f) {
        const float density=(int(camera[C_FEATURES])&PRECIPITATION)?camera[C_RAIN_SCALE]:1.f;
        const double rate=sgi::rainfall::rate(rain,camera[C_THUNDER],density);
        f.rain=float(std::sqrt(sgi::rainfall::Distribution(rate).impactPower()/32.));
    }
    if (time<0.0 || !(int(camera[C_FEATURES])&WATER_WAVES)) return f;
    // A wind-aligned gravity spectrum for sheltered block-scale water. Wind strength changes the amplitudes,
    // never the phase velocity: gusts must not move a crest discontinuously.
    constexpr float lengths[WAVE_TRAINS]={8.7f,4.96f,2.63f,1.51f,.89f,.48f,.29f,.156f};
    constexpr float angle[WAVE_TRAINS]={-.32f,.23f,-1.07f,.78f,-.14f,1.71f,-.65f,2.23f};
    constexpr float slopes[WAVE_TRAINS]={.021f,.033f,.024f,.016f,.012f,.009f,.005f,.003f};
    const float wind=weather::bound(camera[C_SPEED],0.f,28.f);
    const float scale=weather::bound(camera[C_SWELL],0.f,3.f);
    f.count=WAVE_TRAINS;
    for (int i=0;i<f.count;++i) {
        const float k=float(weather::TAU)/lengths[i];
        const float a=camera[C_WIND]+angle[i], kx=k*std::cos(a), kz=k*std::sin(a);
        const double omega=std::sqrt(9.80665*k+7.25e-5*k*k*k);
        const float amp=slopes[i]*scale*weather::bound(.32f+.165f*wind,.2f,2.6f)/k;
        f.train[i]={kx,kz,amp,weather::phase(kx*x+kz*z-weather::periodicRate(omega)*time+i*2.3999632297)};
    }
    f.wakes=int(weather::bound(camera[C_WAKE_COUNT],0.f,float(MAX_WAKES)));
    for (int i=0;i<f.wakes;++i) {
        const float* w=camera+C_WAKES+WAKE_STRIDE*i;
        f.wake[i]={w[0],w[1],w[2],w[3],weather::bound(w[4],0.f,3.f)};
    }
    return f;
}
#endif
