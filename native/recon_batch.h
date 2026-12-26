#pragma once
#include "shared.h"

// Recon-only launch batching. Each sample still traces in its own thread.
// Four disjoint slots already exist per pixel in ptScratch. For k > 4,
// another launch on the same stream resumes each slot. The slot parity
// equals j parity in every pass, so the splat variance estimate is unchanged.
namespace reconBatch {
constexpr int slots=4;
static_assert(slots%2==0 && ADAPT_MAX_K>=slots,"Expected the existing parity and scratch layout");

inline int rows(const unsigned* prefix,int first) {
    int n=0;
    while(n<slots && first+n<ADAPT_MAX_K && prefix[first+n]) ++n;
    return n;
}

#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
#define SG_BATCH_INLINE __host__ __device__ __forceinline__
#else
#define SG_BATCH_INLINE inline
#endif

// Nonnegative ptSample continues to mean a single serial sample.
// The host encodes the first sample of each batch as -(first+1).
SG_BATCH_INLINE int index(int tag,int row) { return -tag-1+row; }

SG_BATCH_INLINE void accumulate(F4& sum,F4 value) {
    sum.x+=value.x; sum.y+=value.y; sum.z+=value.z;
    if(value.w>sum.w) sum.w=value.w;
}

SG_BATCH_INLINE void store(F4* dst,int j,F4 sample) {
    F4& out=dst[j%slots];
    if(j<slots) out=sample;
    else accumulate(out,sample);
}

struct Sums { F4 all,even,odd; };

SG_BATCH_INLINE Sums finish(const F4* src,int k) {
    Sums out{};
    for(int i=0;i<slots;++i) if(i<k) {
        accumulate(out.all,src[i]);
        accumulate((i&1)?out.odd:out.even,src[i]);
    }
    return out;
}
#undef SG_BATCH_INLINE
}
