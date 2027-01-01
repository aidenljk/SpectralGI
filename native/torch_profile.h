#pragma once
#include "shared.h"
#include "lamp_mask.h"
#include "material_address.h"
#if !defined(__CUDACC__) && !defined(__CUDACC_RTC__)
#include <cmath>
#endif

// Emission on the two-by-two head of a stock torch. Geometry, cutout,
// reflectance and the emitter's area proposal remain unchanged.
namespace wick {
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
#define SG_WICK __host__ __device__ inline
#else
#define SG_WICK inline
#endif
constexpr unsigned warm=32, soul=20;
constexpr float cameraOnly=1.f; // uv2.w, original triangle proposal retained
struct Head { float x,y; unsigned kind; bool side; }; // centre in atlas texels, 0 = ordinary material
struct Sample { unsigned label; float gain; };
struct Point { float x,y; };

SG_WICK float magnitude(float x) { return x<0.f?-x:x; }
SG_WICK bool candidate(unsigned mode,float scale) {
    return mode==(lamp::Torch|lamp::Cutout) && (scale==warm || scale==soul);
}
SG_WICK unsigned fingerprint(unsigned a,unsigned b,unsigned c,unsigned d) {
    unsigned h=(2166136261u^a)*16777619u;
    h=(h^b)*16777619u;
    h=(h^c)*16777619u;
    return (h^d)*16777619u;
}
SG_WICK Head find(const Quad& q,const unsigned* atlas,int width,int height,int rows,unsigned layout=0u) {
    const unsigned m=q.material;
    if(!atlas || (m!=0x98005u && m!=0x95005u)) return {};
    const auto &a=q.v[0], &b=q.v[1], &c=q.v[2], &d=q.v[3];
    if(((a.rgba&b.rgba&c.rgba&d.rgba)&0xffffffu)!=0xffffffu) return {};
    // A cap maps its whole 2x2. The side maps the entire 16x16 sprite.
    // Require the original UV rectangle, including swaps and reflections.
    const float size=magnitude(c.u-a.u)*width;
    if((size!=16.f && size!=2.f) || magnitude(c.v-a.v)*rows!=size ||
       !((b.u==c.u && b.v==a.v && d.u==a.u && d.v==c.v) ||
         (b.u==a.u && b.v==c.v && d.u==c.u && d.v==a.v))) return {};
    // Rotated wall fixtures have small vertex quantization errors.
    const float dx=(b.x-a.x)-(c.x-d.x),dy=(b.y-a.y)-(c.y-d.y),dz=(b.z-a.z)-(c.z-d.z);
    if(!(dx*dx+dy*dy+dz*dz<1.e-8f)) return {};
    const float ax=b.x-a.x,ay=b.y-a.y,az=b.z-a.z;
    const float bx=d.x-a.x,by=d.y-a.y,bz=d.z-a.z;
    const float area=size*size*(1.f/256.f);
    if(!(magnitude(ax*ax+ay*ay+az*az-area)<.002f*area &&
         magnitude(bx*bx+by*by+bz*bz-area)<.002f*area &&
         magnitude(ax*bx+ay*by+az*bz)<.002f*area)) return {};
    const float x=(a.u+c.u)*(.5f*width);
    const float y=(a.v+c.v)*(.5f*rows)-(size==16.f?1.f:0.f);
    if(!(x>=1.f && x<width && y>=1.f && y<height && y<rows) || int(x)!=x || int(y)!=y) return {};
    const unsigned p=(int(y)-1)*width+int(x)-1;
    // Hash the live RGBA8 head only. An authored mask, animated
    // replacement, tinted lamp or new palette keeps its own radiance.
    const unsigned k=m==0x98005u?warm:soul;
    if(fingerprint(materialPage::read(atlas,p,layout,materialPage::Albedo),
                   materialPage::read(atlas,p+1,layout,materialPage::Albedo),
                   materialPage::read(atlas,p+width,layout,materialPage::Albedo),
                   materialPage::read(atlas,p+width+1,layout,materialPage::Albedo))
        !=(k==warm?0xa6cdb6b1u:0xaab0ebceu)) return {};
    return {x,y,k,size==16.f};
}
// Each label keeps its original hue, orientation and integrated radiance
// at every wavelength. The four integrated density fractions are proportional
// to the RMS of each stock spectrum times the RGB sensor over 360..830 nm.
// Tilt the density along each axis to preserve the original luminance
// centroid. In [0,1], the unit-mass density 1+a*(2x-1) has CDF x*(1+a*(x-1)).
struct Partition { float top,leftTop,leftBase,ax,ay; };
SG_WICK Partition partition(unsigned kind) {
    return kind==soul?Partition{.443608395f,.929280675f,.387271954f,-.253574802f,.653090097f}
                     :Partition{.472440614f,.563478455f,.460321186f,.025450360f,.328758180f};
}
SG_WICK int index(Head h,int width,unsigned label) {
    return (int(h.y)-1+int(label>>1))*width+int(h.x)-1+int(label&1u);
}
SG_WICK float cdf(float cut,float a) { return cut*(1.f+a*(cut-1.f)); }
SG_WICK Sample sample(Head h,float x,float y) {
    const auto p=partition(h.kind);
    const bool bottom=.5f*(y+1.f)>=p.top;
    const float split=bottom?p.leftBase:p.leftTop;
    const bool right=.5f*(x+1.f)>=split;
    const float u=cdf(split,p.ax),v=cdf(p.top,p.ay);
    const float weight=(bottom?1.f-v:v)*(right?1.f-u:u);
    const float density=(1.f+p.ax*x)*(1.f+p.ay*y);
    return {2u*unsigned(bottom)+unsigned(right),density*(.25f/weight)};
}

// Map a zero-mean, variance 1/3 rule to an interval of a linear density.
// For a symmetric interval of half width d its second moment about the
// midpoint is still d^2/3. Only the displacement of the mean changes.
SG_WICK float axisNode(float z,float cut,bool high,float slope) {
    const float d=high?1.f-cut:cut;
    const float mid=high?cut:cut-1.f;
    const float shift=slope*d*d/(3.f*(1.f+slope*mid));
    return mid+shift+z*sqrtf(d*d-3.f*shift*shift);
}
// Four nodes per label. The rotations have zero first and mixed moments
// and variance 1/3 per axis. Keep them clear of the cap and side seams.
// Each carries 1/16 of the original labelled radiance since sample()
// preserves that label's total, including after spectral upsampling.
SG_WICK Point node(Head h,unsigned index) {
    Point p;
    switch(index&3u) {
        case 0: p={.812771188f,.077908036f}; break;
        case 1: p={.742380050f,-.339909587f}; break;
        case 2: p={.814295360f,-.059914386f}; break;
        default:p={.758898061f,-.301231472f}; break;
    }
    if(index&4u) p={-p.y,p.x};
    if(index&8u) p={-p.x,-p.y};
    const auto s=partition(h.kind);
    const bool base=(index&2u)!=0;
    return {axisNode(p.x,base?s.leftBase:s.leftTop,(index&1u)!=0,s.ax),
            axisNode(p.y,s.top,base,s.ay)};
}
// Rebase the camera quadrature to the actual luminous support. The
// proposal includes a UV guard for hit/MIS roundoff. Counting the guard
// as light would make the camera flux depend on the atlas resolution.
SG_WICK float project(Head h,const Emitter& e,int width,int rows,unsigned i,float& a,float& b) {
    if(!h.kind) return 0.f;
    const float du=e.uv.x*width+e.uv.y*rows,dv=e.uv.z*width+e.uv.w*rows;
    const float su=magnitude(du),sv=magnitude(dv);
    const bool wall=e.uv2.w==cameraOnly && h.side && su==16.f && sv==16.f;
    if(!wall && !(su>=2.f && sv>=2.f && su<2.25f && sv<2.25f)) return 0.f;
    const float x=h.x-e.edgeU.w*width,y=h.y-e.edgeV.w*rows;
    const bool swap=e.uv.x==0.f;
    const Point p=node(h,i);
    a=((swap?y:x)+(swap?p.y:p.x))/du;
    b=((swap?x:y)+(swap?p.x:p.y))/dv;
    return 4.f/(su*sv);
}
#undef SG_WICK
} // namespace wick
