#pragma once
// Unit response of the rain film to the exposed terrain. Keep the
// footprint in blocks and the temporal envelope in the camera record.
// No state from an earlier frame or a previous view enters this solve.
#include "optics.cuh"

#if !defined(__CUDACC__) && !defined(__CUDACC_RTC__)
#include <vector>
#endif

namespace weather::runoff {
constexpr int tile=16, steps=3, pitch=tile+2*steps;
constexpr float unknown=-1.e5f;

SG unsigned short initial(const SurfaceColumn& cell) {
    return cell.roof>unknown && cell.solid>=cell.roof && cell.water<cell.solid;
}

// Signed flux into i, in sixteenths of the previous storage. A level
// neighbour exchanges the difference. A downhill step receives the
// runoff, while a tall drop or a body of water drains the thin film.
// Missing columns are not cliffs. Keep their boundaries closed.
SG int flux(const float* roof,const unsigned short* film,int i,int j) {
    if(roof[j]<=unknown) return 0;
    const float d=roof[i]-roof[j];
    const int a=film[i],b=film[j];
    if(d>.025f) return -3*a;
    if(d<-.025f) return d>=-1.125f?3*b:0;
    return b?2*(b-a):-3*a;
}
SG unsigned short advance(const float* roof,const unsigned short* film,int i,int stride) {
    if(!film[i]) return 0;
    // At most four exits of 3/16. A populated cell never empties in
    // three steps. Even four inflows leave at most 28^3 units in a cell.
    const int q=16*film[i]+flux(roof,film,i,i-1)+flux(roof,film,i,i+1)
             +flux(roof,film,i,i-stride)+flux(roof,film,i,i+stride);
    return static_cast<unsigned short>(q);
}
SG unsigned char pack(int q) {
    // The solver ends in 1/4096 units. Store 1/64 units for shading.
    const int rounded=(q+32)>>6;
    return static_cast<unsigned char>(rounded>255?255:rounded);
}
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
// Load an overlapping three-block halo. The valid region shrinks one
// cell per step. No inter-block synchronization or global scratch.
extern "C" __global__ void rainStorage(const SurfaceColumn* cells,int side,unsigned char* out) {
    __shared__ float roof[pitch*pitch];
    __shared__ unsigned short state[2][pitch*pitch];
    const int x=threadIdx.x,z=threadIdx.y,i=z*pitch+x;
    const int u=int(blockIdx.x)*tile+x-steps,v=int(blockIdx.y)*tile+z-steps;
    const bool inside=unsigned(u)<unsigned(side) && unsigned(v)<unsigned(side);
    const int at=v*side+u;
    roof[i]=inside?cells[at].roof:unknown;
    state[0][i]=inside?initial(cells[at]):0;
    const int border=min(min(x,z),min(pitch-1-x,pitch-1-z));
    #pragma unroll
    for(int k=0;k<steps;k++) {
        __syncthreads();
        if(border>k) state[(k+1)&1][i]=advance(roof,state[k&1],i,pitch);
    }
    if(border>=steps && inside) out[at]=pack(state[steps&1][i]);
}
#else
// Also used when the optional environment module is absent. Advance
// the full raster independently of the overlapping GPU tile layout.
inline void settle(const std::vector<SurfaceColumn>& cells,int side,std::vector<unsigned char>& out) {
    out.resize(cells.size());
    const int stride=side+2,n=stride*stride;
    std::vector<float> roof(n,unknown);
    std::vector<unsigned short> state(n),next(n);
    for(int z=0;z<side;z++) for(int x=0;x<side;x++) {
        const int i=(z+1)*stride+x+1;
        const auto& c=cells[z*side+x];
        roof[i]=c.roof;
        state[i]=initial(c);
    }
    for(int k=0;k<steps;k++) {
        for(int z=0;z<side;z++) for(int x=0;x<side;x++) {
            const int i=(z+1)*stride+x+1;
            next[i]=advance(roof.data(),state.data(),i,stride);
        }
        state.swap(next);
    }
    for(int z=0;z<side;z++) for(int x=0;x<side;x++)
        out[z*side+x]=pack(state[(z+1)*stride+x+1]);
}
#endif
} // namespace weather::runoff
