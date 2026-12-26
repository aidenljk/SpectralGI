#pragma once
// Wire ABI for api/GraphicsProgram.java. All fields in the archive are ordinary finite
// floats, never opaque bit patterns. No branch targets, pointers or user memory accesses.
namespace graphics {
constexpr int MAGIC=73911, VERSION=1, STACK=8, LIMIT=80;
enum Stage {
    Sky, Key, Albedo, Roughness, Normal, F0, Emission, BsdfScale, Spectrum, Proposal, Roulette, Post,
    Illuminant, Water, Phase, Indices, LightMix, Tag, Conductor, Film, Sensor, Wavelength, Cloud, Anisotropy, Frost, Pigment,
    Reflectance, Sheen, Airglow, SkyBands, GlassWater, RainFilm, Precipitation, Streak, Grain, Snow, Stages
};
enum Op {
    Constant, Value, Time, Sun, Daylight, Rain, Thunder, Wetness, Wind, Dir, Position, ShadingNormal,
    BaseColor, Rough, Metal, Leaf, Angle, Lambda, Depth, Throughput, Uv,
    Neg, Sin, Cos, Abs, Sqrt, Saturate, Exp, Log, Floor, Fract, Length, Normalize, Luma, Noise, Swizzle,
    Add, Sub, Mul, Div, Min, Max, Pow, Dot, Cross, Step, Vec3, Mix, Clamp, Smoothstep, Source, Blackbody, MetalId, MaterialTag,
    Texel, Tap, Curve, ViewRay, Underwater, Moonlight, WaterPath, Operations
};
// Op numbers belong to the saved scene format. Append new instructions
// after Smoothstep, with an explicit arity, without moving old opcodes.
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
__host__ __device__
#endif
constexpr int operands(int op) {
    if(op==Source || op==MetalId || op==MaterialTag || op==Texel ||
       op==ViewRay || op==Underwater || op==Moonlight || op==WaterPath) return 0;
    if(op==Blackbody || op==Tap || op==Curve) return 1;
    return op<Neg?0:op<Add?1:op<Vec3?2:3;
}
// One word per header or instruction. Curve instructions carry a literal
// payload of four samples per word. Headers count operations only.
constexpr int MAX_WORDS=(8192-128)/4;
constexpr int MAX_KNOTS=4*(MAX_WORDS-4);
constexpr float MIN_STEP=1.e-12f;
// The archive stores stage numbers. This mask is derived on load and
// pinned only after matching the complete program, including image taps.
using Mask=unsigned long long;
static_assert(Stages<=62,"stage bits overlap derived flags");
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
__host__ __device__
#endif
constexpr Mask bit(int stage) { return Mask(1)<<stage; }
// Derived by verification. Nonlocal display reads require a complete
// immutable input image, including on the unsmoothed reference path.
constexpr Mask PostReads=Mask(1)<<63;
constexpr Mask PostWater=Mask(1)<<62;
constexpr Mask MetalStages=bit(Conductor)|bit(Film);
constexpr Mask ContinuousStages=bit(Spectrum)|bit(Illuminant)|bit(Water)|bit(Phase)|bit(Indices)|
                                     bit(LightMix)|MetalStages|bit(Sensor)|bit(Wavelength)|bit(Pigment)|bit(Reflectance)|bit(SkyBands);
constexpr Mask TransportStages=((bit(Post)-1u)&~Mask(3))|ContinuousStages|bit(Tag)|bit(Anisotropy)|bit(Frost)|bit(Sheen)|bit(GlassWater)|bit(RainFilm)|bit(Grain)|bit(Snow);
constexpr Mask ParticleSpectra=bit(Illuminant)|bit(Sensor)|bit(SkyBands);
#if defined(SG_PREPARE)
// Only the offline precipitation module needs these transport hooks.
constexpr Mask WalkMask=ParticleSpectra;
#elif defined(SG_FIXED_WALK)
constexpr Mask WalkMask=0u;
#else
constexpr Mask WalkMask=TransportStages;
#endif
constexpr Mask SurfaceStages=bit(Albedo)|bit(Roughness)|bit(Normal)|bit(F0)|bit(Tag)|bit(Pigment)|bit(Sheen)|bit(Grain);
constexpr Mask DomeStages=bit(Sky)|bit(Key)|bit(Cloud)|bit(Airglow);
constexpr Mask ScatteringStages=bit(BsdfScale)|bit(Spectrum);
constexpr Mask ParticleStages=bit(Precipitation)|bit(Streak);
struct View {
    const F4* words;
    Mask mask;
    unsigned short offset[Stages];
    F4 sun, weather, wind;
    float originX, originZ;
};

// Post-only data stays out of transport, the sky cache and archived
// bytecode. Output pixel centres use the unjittered pinhole frame, also
// for reconstructed, aperture-sampled and shutter-integrated images.
struct PostView {
    F4 forward, horizontal, vertical;
    float immersed, moon;
};
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
__host__ __device__
#endif
inline PostView postView(const float* c) {
    const float v=c[12],u=v*c[13];
    return {{c[3],c[4],c[5],0.f},{u*c[6],u*c[7],u*c[8],0.f},{v*c[9],v*c[10],v*c[11],0.f},
            c[C_UNDERWATER]>=.5f?1.f:0.f,c[C_MOON]};
}
} // namespace graphics
