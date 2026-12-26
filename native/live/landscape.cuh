#pragma once
#include "landscape.h"

// The cached quads, OptiX input, primitive numbers and their lifetime
// remain identical to ordinary terrain. Only the upload is compact.
extern "C" __global__ void expandLandscape(const landscape::Face* faces,Quad* out,float3* positions,unsigned count) {
    static_assert(sizeof(float3)==12,"packed GAS input");
    const unsigned i=blockIdx.x*blockDim.x+threadIdx.x;
    if(i>=count) return;
    const Quad q=landscape::expand(faces[i]);
    out[i]=q;
    #pragma unroll
    for(int j=0;j<4;++j) {
        const auto& v=q.v[j];
        positions[i*4+j]={v.x,v.y,v.z};
    }
}
