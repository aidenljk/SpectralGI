#pragma once
#include <cstddef>

namespace sgi {
// One pair of splat sums and one local estimate per pixel. A failed
// allocation or a failed clear must leave no partially initialized film
// behind for the next queued render. Only a completed fold clears both
// scratch images for reuse within a job.
template<class Device, class Buffer, class Reset>
void prepareReconStorage(Device& device, Buffer& splats, Buffer& own,
                         std::size_t planeBytes, bool first, Reset reset) {
    const std::size_t pairBytes=2*planeBytes;
    if(!first && splats.size()>=pairBytes && own.size()>=planeBytes) return;
    try {
        // Neither image needs copying. Release both undersized allocations
        // before requesting a larger pair on the same device stream.
        if(splats.size()<pairBytes) splats.clear();
        if(own.size()<planeBytes) own.clear();
        splats.reserve(device,pairBytes);
        own.reserve(device,planeBytes);
        reset(splats,pairBytes);
        reset(own,planeBytes);
    } catch(...) {
        splats.clear();
        own.clear();
        throw;
    }
}
}
