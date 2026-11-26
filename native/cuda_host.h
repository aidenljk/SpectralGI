#pragma once
// Minimal CUDA vocabulary for compiling the shared device headers (optics, bsdf, scene, spectrum, offline
// integrators) as plain C++ for the CPU workers of the offline renderer.
#include <cmath>
#include <cstdint>
#include <cstring>
#include <algorithm>
struct float2 { float x, y; };
struct float3 { float x, y, z; };
struct float4 { float x, y, z, w; };
struct uint3 { unsigned x, y, z; };
inline float2 make_float2(float x, float y) { return {x, y}; }
inline float3 make_float3(float x, float y, float z) { return {x, y, z}; }
inline float4 make_float4(float x, float y, float z, float w) { return {x, y, z, w}; }
inline uint3 make_uint3(unsigned x, unsigned y, unsigned z) { return {x, y, z}; }
inline float rsqrtf(float x) { return 1.f / std::sqrt(x); }
inline void sincosf(float a, float* s, float* c) { *s = std::sin(a); *c = std::cos(a); }
inline unsigned __float_as_uint(float f) { unsigned u; std::memcpy(&u, &f, 4); return u; }
inline float __uint_as_float(unsigned u) { float f; std::memcpy(&f, &u, 4); return f; }
inline int __float_as_int(float f) { int u; std::memcpy(&u, &f, 4); return u; }
inline unsigned __float2uint_rn(float f) { return unsigned(std::lrintf(f)); }
inline int __float2int_rd(float f) { return int(std::floor(f)); }
inline float __saturatef(float x) { return x < 0.f ? 0.f : x > 1.f ? 1.f : x; }
using std::min; using std::max;
#include <math.h>        // fminf, fabsf, expf, ... (global C functions)
#define __device__
#define __host__
#define __forceinline__ inline
