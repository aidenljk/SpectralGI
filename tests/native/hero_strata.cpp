#include "../../native/spectrum.cuh"
#include "../../native/transport/hero_strata.h"
#include <array>
#include <cmath>
#include <cstdio>
#include <stdexcept>

namespace {
void check(bool ok) {
    if(!ok) throw std::runtime_error("hero strata changed sample support or packet");
}
struct Moment {
    V sum{};
    double second{};
    void push(V c) { sum=sum+c; second+=dot3(c,c); }
    double trace(float n) const { V mean=sum*(1.f/n);return second/n-dot3(mean,mean); }
};
}
int main() {
    static_assert(NW==4);
    // For each possible lower word and each path index the four equally
    // likely common ranks yield precisely the four original samples.
    // Every dyadic pair covers opposite ranks. All ranks occur before a
    // four-sample group is repeated. Test the actual float conversion.
    for(unsigned i=0;i<(1u<<22);++i) {
        const unsigned word=(i<<8)^0xd5000059u;
        unsigned seen=0;
        for(unsigned h=0;h<4;++h) {
            const unsigned j=i&7u;
            const unsigned raw=unsigned(heroStrata::sample(h<<30,word,j)*16777216.f);
            check(raw<(1u<<24) && (raw&0x3fffffu)==(word>>8&0x3fffffu));
            seen|=1u<<(raw>>22);
        }
        check(seen==15);
    }
    constexpr unsigned count=65536;
    Moment iid,paired;
    for(unsigned i=0;i<count;++i) {
        const unsigned key=i>>12,iter=i&4095,pixel=hash32(5555+i);
        V original{},balanced{};
        unsigned seen=0;
        for(unsigned j=0;j<8;++j) {
            const unsigned group=heroStrata::group(key,iter,pixel,j);
            unsigned seed=hash32(pixel+137u*iter+351u*j);
            const unsigned word=randomWord(seed);
            const unsigned lane=heroStrata::bits(group,word,j)>>22;
            if(j&1) check(seen&(1u<<(lane^2u)));
            seen|=1u<<lane;
            if((j&3)==3) { check(seen==15); seen=0; }
            auto a=balancedPacket((word>>8)*(1.f/16777216.f));
            auto b=balancedPacket(heroStrata::sample(group,word,j));
            const unsigned shift=((word>>30)+4-lane)&3u;
            for(unsigned m=0;m<4;++m) {
                check(a.l[m]==b.l[(m+shift)&3u] && a.pdf[m]==b.pdf[(m+shift)&3u]);
            }
            terminateSecondary(a);
            terminateSecondary(b);
            original=original+spectrumToRgb(sp(1.f),a);
            balanced=balanced+spectrumToRgb(sp(1.f),b);
        }
        iid.push(original*.125f);
        paired.push(balanced*.125f);
    }
    const double ratio=paired.trace(count)/iid.trace(count);
    V delta=(paired.sum-iid.sum)*(1.f/count);
    check(dot3(delta,delta)<.0004f && ratio<.88);
    std::printf("4M sub-words; 8 samples, collapsed white RGB variance ratio %.6f, mean shift %.6f\n",
                ratio,std::sqrt(dot3(delta,delta)));
}