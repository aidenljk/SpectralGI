#pragma once
#include "../shared.h"

// Internal upload format. The grid has 4x4 chunks, so each coordinate,
// extent and orientation fits exactly into a byte. Never quantise height:
// water and the fine/coarse seam can end on fractional block levels.
namespace landscape {
struct Face {
    unsigned grid;
    float lo,hi;
    unsigned rgb;
};
static_assert(sizeof(Face)==16 && sizeof(Quad)==100,"landscape ABI");

#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
__host__ __device__
#endif
inline Quad expand(Face f) {
    const float x=float(f.grid&255u), z=float(f.grid>>8&255u);
    const float w=float(f.grid>>16&255u);
    const unsigned dir=f.grid>>24;
    const unsigned c=f.rgb;
    const unsigned rgba=0xff000000u|((c&255u)<<16)|(c&0xff00u)|(c>>16&255u);
    const unsigned material=8u|((c>>16)&256u);
    Vertex a{x,f.lo,z,0,0,rgba},b=a,d=a;
    // Directions and winding match DistantMesh.Faces.face. A seam seen
    // from the other side uses the same coordinates in reversed order.
    switch(dir) {
    case 0: b.z+=w; d.y=f.hi; break;
    case 1: b.y=f.hi; d.z+=w; break;
    case 2: b.y=f.hi; d.x+=w; break;
    case 3: b.x+=w; d.y=f.hi; break;
    case 4: b.z+=w; d.x+=w; break;
    case 5: b.x+=w; d.z+=w; break;
    }
    Vertex corner{dir<2?x:x+w,dir<4?f.hi:f.lo,dir==2 || dir==3?z:z+w,0,0,rgba};
    return {{a,b,corner,d},material};
}
} // namespace landscape
