#pragma once
// Optional extension of the interop buffer: nine 128 x 72 RGBA16F
// samples of L + T*surface, arranged as a 3x3 atlas. The legacy colour,
// depth and display sky planes keep their sizes and offsets. Only a
// raster ring beyond the detailed traced square needs this volume.
namespace raster {
// A landscape hit can be beyond the old 1 km range. Only the
// reserved no-hit depth (also used by the GL composite) is sky.
constexpr float landscapeLimit=2048.f;
constexpr float skyThreshold=9999.f, skyDepth=10000.f;
static_assert(landscapeLimit<skyThreshold && skyThreshold<=skyDepth);
constexpr int tiles=3, layers=tiles*tiles;
constexpr int width=PLATE_W/tiles,height=PLATE_H/tiles;
constexpr int bytes=8*PLATE_W*PLATE_H;
// Optional final plane. Store the display-linear lens glow (not the
// background it was computed on) for fragments that fail the GL depth test.
constexpr int glowWidth=PLATE_W/2,glowHeight=PLATE_H/2;
constexpr int glowBytes=8*glowWidth*glowHeight;
static_assert(width*tiles==PLATE_W && height*tiles==PLATE_H);
#if defined(__CUDACC_RTC__)
__device__ inline unsigned short halfValue(float f) {
    unsigned short h;
    f=fminf(fmaxf(f,0.f),65000.f);
    asm("cvt.rn.f16.f32 %0, %1;" : "=h"(h) : "f"(f));
    return h;
}
#endif
#if !defined(__CUDACC_RTC__)
inline bool needsGlow(const float* c) {
    return (unsigned(c[C_FEATURES])&SKY_MODEL) && c[C_RADIUS]>0.f && c[C_RADIUS]<c[C_HORIZON];
}
inline bool needsVolume(const float* c) {
    return needsGlow(c) && (unsigned(c[C_FEATURES])&VOLUME_CLOUDS);
}
#endif
} // namespace raster
