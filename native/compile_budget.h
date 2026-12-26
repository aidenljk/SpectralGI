#pragma once
#include <cstdint>
#include <cstring>

namespace sgi::compiler {

// At most two independent module links. The OptiX tasks inside each
// module already use a worker pool. A cold link can use much more host
// memory than its input, even though most of that is short lived.
constexpr std::uint64_t GiB=1ull<<30;
inline bool overlap(const char* jobs,unsigned cores,std::uint64_t available,
                    std::uint64_t first,std::uint64_t second) {
    if(!first || !second) return false;
    if(jobs && *jobs) return std::strcmp(jobs,"2")==0; // explicit opt-in on dedicated render hosts
    if(cores<8 || available<2*GiB) return false;
    // SGM payload lengths are uint32. Keep OS, game and staging space
    // outside the estimate. Both physical and commit limits must fit.
    return first+second<=(available-2*GiB)/704;
}

} // namespace sgi::compiler
