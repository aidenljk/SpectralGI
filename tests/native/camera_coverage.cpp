#include "../../native/transport/camera_coverage.h"
#include <array>
#include <cassert>
#include <cstdio>

int main() {
    namespace c=cameraCoverage;
    std::array<unsigned char,1000> labels{};
    for(int i=0;i<100;++i) labels[i]=c::leaf;
    for(int i=100;i<105;++i) labels[i]=c::open;
    auto inspect=[&] {
        c::Survey v;
        v.read(labels.data(),500);
        v.read(labels.data()+500,500);
        return v;
    };
    assert(inspect().canopy(.019f));
    assert(!inspect().canopy(.02f) && !inspect().canopy(-1.f));
    assert(inspect().fraction()==.10f);
    labels[0]=c::other;
    assert(!inspect().canopy(0.f));
    labels[0]=c::leaf;
    labels[104]=c::other;
    assert(!inspect().canopy(0.f));
    labels[104]=c::open;
    for(int i=200;i<219;++i) labels[i]=c::glass;
    for(int i=300;i<310;++i) labels[i]=c::emitter;
    assert(inspect().canopy(0.f));
    labels[219]=c::glass;
    assert(!inspect().canopy(0.f));
    labels[219]=c::other;
    labels[310]=c::emitter;
    assert(!inspect().canopy(0.f));
    assert(!c::Survey{}.canopy(.001f));
    std::puts("PASS camera survey cutoffs, water, openings, glass and emission");
}
