// Independently enumerate all film pixels, then enumerate just the probe
// launches. A pilot cannot lose the bottom partial tile, record variance
// between neighbours or change the sample count of any film pixel.
#include "../../native/adaptive_probes.h"
#include <cassert>
#include <cstdint>
#include <cstdio>
#include <vector>

static std::uint64_t checks=0;
static void check(int w,int h,int shift,unsigned seed) {
    const int step=1<<shift, slots=w*((h+step-1)/step);
    assert(w*adaptiveProbes::rows(h,shift)==slots);
    std::vector<unsigned char> count(slots);
    std::uint64_t total=0;
    for(int ty=0;ty<h;ty+=16) for(int tx=0;tx<w;tx+=16) {
        int pixels=0, represented=0;
        for(int y=ty;y<h && y<ty+16;++y) for(int x=tx;x<w && x<tx+16;++x) {
            ++pixels;
            const int at=adaptiveProbes::index(x,y,w,h,shift,seed);
            if(at>=0) {
                assert(at==w*(y/step)+x && at<slots);
                ++count[at];
                if(!shift) assert(at==y*w+x);
                ++checks;
            }
        }
        for(int i=0;i<16/step;++i) for(int j=0;j<16;++j) {
            const int x=tx+j, top=ty+i*step;
            if(top>=h || x>=w) continue;
            const int y=adaptiveProbes::sample(x,top,h,shift,seed);
            assert(y>=top && y<top+step && y<h && y/16==ty/16);
            const int at=adaptiveProbes::index(x,y,w,h,shift,seed);
            assert(at>=0 && at<slots && count[at]==1);
            const int span=adaptiveProbes::span(y,h,shift);
            assert(span==adaptiveProbes::span(top,h,shift));
            assert(span>0 && span<=step && top+span<=h);
            represented+=span;
            ++checks;
        }
        assert(pixels==represented);
        total+=represented;
    }
    assert(total==std::uint64_t(w)*h);
    for(auto n:count) assert(n==1);
}
int main() {
    for(int w: {1,2,3,9,15,16,17,31,32,33,129})
        for(int h=1;h<=71;++h) for(int shift:{0,1,2})
            for(unsigned seed:{0u,999u,0xFFFFFFFFu}) check(w,h,shift,seed);
    for(int k:{0,1,2}) {
        check(480,270,k,4093);
        check(1919,1079,k,7);
        check(3840,2160,k,3979);
    }
    // No systematic preference for the first or last row at the edge.
    for(int h:{2,3,4}) {
        int hist[4]{};
        for(unsigned seed=0;seed<65536;++seed) ++hist[adaptiveProbes::sample(1,0,h,2,seed)];
        for(int i=0;i<h;++i) assert(hist[i]*h>63500 && hist[i]*h<67500);
    }
    std::printf("PASS %llu decision slots and launch checks\n",static_cast<unsigned long long>(checks));
}
