#pragma once
#include "raster.h"
// The dilated Z covers the mismatch between GL's centre sample and
// jittered traces. At the edge of the trace budget, however, a sky
// sample is fully opaque while the next pixel's terrain can have zero
// coverage. Borrowing that depth would cut a slit through a real slope.
namespace raster {
__device__ __forceinline__ float outputDepth(int x,int y,int ow,int oh,int w,int h,
                                            const float* depth,const PixelInfo* pixels,bool sky) {
    const int rx=min(w-1,int((x+.5f)*w/float(ow))),ry=min(h-1,int((y+.5f)*h/float(oh)));
    float z=skyDepth;
    for(int dy=-1;dy<=1;++dy) for(int dx=-1;dx<=1;++dx) {
        const int at=min(h-1,max(0,ry+dy))*w+min(w-1,max(0,rx+dx));
        z=fminf(z,depth[at]);
    }
    if(sky && z<skyThreshold && pixels[ry*w+rx].guideBase<=0.f) {
        for(int dy=-1;dy<=1;++dy) for(int dx=-1;dx<=1;++dx) {
            const int at=min(h-1,max(0,ry+dy))*w+min(w-1,max(0,rx+dx));
            if(pixels[at].guideBase>0.f && pixels[at].coverage>.99f) return z;
        }
        return skyDepth;
    }
    return z;
}
} // namespace raster
