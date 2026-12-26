#include "../../native/compile_budget.h"
#include <cassert>
#include <cstdio>

int main() {
    using namespace sgi::compiler;
    constexpr auto vcm=5883987ull, recon=5997027ull, adaptive=4161742ull;
    constexpr auto threshold=2*GiB+(vcm+recon)*704;
    assert(overlap(nullptr,8,threshold,recon,vcm));
    assert(overlap("",8,threshold,vcm,recon));
    assert(!overlap(nullptr,24,threshold-1,vcm,recon));
    assert(overlap(nullptr,24,threshold-1,vcm,adaptive));
    assert(!overlap(nullptr,4,32*GiB,vcm,adaptive));
    assert(!overlap(nullptr,24,0,vcm,adaptive));
    assert(!overlap(nullptr,24,GiB,1,1));
    assert(!overlap(nullptr,24,32*GiB,0xffffffff,0xffffffff));
    assert(!overlap("1",24,32*GiB,vcm,adaptive));
    assert(!overlap("20",24,32*GiB,vcm,adaptive));
    assert(!overlap("2",24,32*GiB,0,adaptive));
    assert(overlap("2",4,0,vcm,adaptive));
    std::puts("PASS bounded offline compilation, low commit, invalid settings and explicit override");
}
