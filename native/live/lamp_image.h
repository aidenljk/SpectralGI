#pragma once

namespace lampImage {
// Internal device pass selection, never part of user flags or a replay.
constexpr int enabled=1<<24;
constexpr int side=4, samples=side*side;
constexpr unsigned displayTaps=12;
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
#define SG_LAMP_IMAGE __host__ __device__ inline
#else
#define SG_LAMP_IMAGE inline
#endif

// B is 2/3 quadratic + 1/3 cubic B-spline. T is a linear tent.
// B = T/2 + H where H stays nonnegative. The footprint H x T + T x H
// retains both marginals of B x B, with four empty outer corners.
// Thus flux, centroid, zero cross covariance and variance 5/18 pixel^2
// hold at every pixel phase, even at the image of a point source.
struct Axis { float t0,t1,out0,h0,h1,out1; };
struct Row { float outsideLeft,left,right,outsideRight; };
struct Footprint { float topLeft,topRight; Row upper,lower; float bottomLeft,bottomRight; };
SG_LAMP_IMAGE Axis axis(float t) {
    const float q=1.f-t;
    const float l=t<.5f?.5f-t:0.f,r=t>.5f?t-.5f:0.f;
    const float a=l*l*(1.f/3.f)+q*q*q*(1.f/18.f);
    const float b=r*r*(1.f/3.f)+t*t*t*(1.f/18.f);
    return {q,t,a,.5f*q-2.f*a+b,.5f*t-2.f*b+a,b};
}
SG_LAMP_IMAGE Row row(Axis x,float t,float h) {
    return {x.out0*t,x.h0*t+x.t0*h,x.h1*t+x.t1*h,x.out1*t};
}
SG_LAMP_IMAGE Footprint footprint(float u,float v) {
    const Axis x=axis(u),y=axis(v);
    return {x.t0*y.out0,x.t1*y.out0,row(x,y.t0,y.h0),row(x,y.t1,y.h1),x.t0*y.out1,x.t1*y.out1};
}
#undef SG_LAMP_IMAGE
// Direct RGB visibility in output pixels. A cell is claimed by one
// output coordinate. All visible source strata at that pixel add to
// it before the display pass, including strata from different lights.
struct Pixel { unsigned address; float r,g,b; };
struct Layer { Pixel* cells; unsigned mask; };
static_assert(sizeof(Pixel)==16,"Unexpected lamp cell layout");
#if !defined(__CUDACC__) && !defined(__CUDACC_RTC__)
inline unsigned capacity(unsigned lights,unsigned long long pixels) {
    // Eighteen slots per stratum as before. Even with no overlap the
    // twelve-tap footprint leaves at least one third of the table free.
    // A small display still needs at most twice its output pixel count.
    static_assert(displayTaps==12);
    const auto slots=static_cast<unsigned long long>(lights)*samples*(displayTaps*3/2);
    const auto needed=pixels<slots/2?2*pixels:slots;
    if(!needed || needed>(1u<<20)) return 0;
    unsigned n=1;
    while(n<needed) n<<=1;
    return n;
}
#endif
} // namespace lampImage
