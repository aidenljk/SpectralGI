#pragma once

// A compact, two-ended queue for RGB camera starts. Moving the continuation
// of a pixel next to those of its neighbours keeps adjacent lanes together
// when their reflection rays escape but their refractions hit the floor.
// No scan, extra pass, separate path buffer or change of branch identity.
namespace walkOrder {
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
#define SG_LAYOUT __host__ __device__ inline
#else
#define SG_LAYOUT inline
#endif
struct Slots {
    unsigned base, last, main;
    SG_LAYOUT unsigned at(unsigned j) const {
        return j==main ? base : last-(j-(j>main));
    }
};
SG_LAYOUT bool occupied(unsigned i,unsigned capacity,unsigned first,unsigned second) {
    return i<first || i>=capacity-second;
}
#undef SG_LAYOUT
} // namespace walkOrder
