#pragma once

namespace sea {
// Pairwise coprime lengths. The first common translation is 16,350
// metres on either axis. A fourth tile low-passes the shortest waves
// for the optional displaced mesh.
constexpr int N=128, LOG=7, CELLS=N*N, BANDS=3, LAYERS=BANDS+1;
constexpr int STRIDE=N+3, PADDED=STRIDE*STRIDE;
constexpr int MIPS=(4*CELLS-1)/3;
static_assert(1<<LOG==N,"water transform must be radix two");
// Four intervals of the same wind sea, in units of downward
// acceleration / g. Backtrace the older samples along the surface drift.
constexpr float BREAK_STEP=.275f, DRIFT=.025f;
struct Breakers {
    const F4* history;
    float threshold, strength, scale, offsetX, offsetZ, heading;
};
struct Field {
    const float* height;
    const F4* slopes;
    float curvature;
    Breakers crests;
};
struct Wind { float speed,x,z,scale; int rate; };
struct Transform {
    F4* modes;
    F4* rows;
    float* controls;
    F4* slopes;
    Wind wind;
    double time;
    F4* history;
};
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
#define SG_SEA_CONST __host__ __device__ constexpr
#else
#define SG_SEA_CONST constexpr
#endif
SG_SEA_CONST int period(int band) { return band==0?109:band==1?25:6; }
SG_SEA_CONST int offset(int level) { return (4*(CELLS-(CELLS>>(2*level))))/3; }
#undef SG_SEA_CONST
} // namespace sea
