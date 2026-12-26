#include "../../native/live/lamp_image.h"
#include <cassert>
#include <cstdio>
#include <limits>
#include <cmath>

// Include exact centre and half-pixel crossings as well as off-grid
// phases. A clipped image deliberately loses flux outside the viewport.
static void check(float u,float v) {
    const auto p=lampImage::footprint(u,v);
    const float w[4][4]={
        {0,p.topLeft,p.topRight,0},
        {p.upper.outsideLeft,p.upper.left,p.upper.right,p.upper.outsideRight},
        {p.lower.outsideLeft,p.lower.left,p.lower.right,p.lower.outsideRight},
        {0,p.bottomLeft,p.bottomRight,0}
    };
    double sum=0,x=0,y=0,xx=0,yy=0,xy=0;
    for(int j=0;j<4;++j) for(int i=0;i<4;++i) {
        const double dx=i-1.-u,dy=j-1.-v,a=w[j][i];
        assert(a>=0);
        sum+=a;x+=a*dx;y+=a*dy;xx+=a*dx*dx;yy+=a*dy*dy;xy+=a*dx*dy;
    }
    assert(std::abs(sum-1)<3.e-7 && std::abs(x)<2.e-7 && std::abs(y)<2.e-7);
    assert(std::abs(xx-5./18)<2.e-7 && std::abs(yy-5./18)<2.e-7 && std::abs(xy)<2.e-7);
}

int main() {
    using namespace lampImage;
    const auto full = std::numeric_limits<unsigned>::max();
    const auto huge = std::numeric_limits<unsigned long long>::max();
    assert(capacity(0, huge) == 0);
    assert(capacity(full, 0) == 0);
    assert(capacity(full, huge) == 0);
    assert(capacity(full, 1) == 2);
    for(int i=0;i<=256;++i) for(int j=0;j<=258;++j) check(i/256.f,j/258.f);
    // Keep the previous size for every input and the same fallback point.
    const auto limit=(1u << 19)/(samples*9);
    assert(capacity(limit, huge) == (1u << 20));
    assert(capacity(limit+1, huge) == 0);
    for(unsigned lights=1; lights<10000; ++lights) {
        const unsigned long long sizes[] = {1,17,307200,524288,524289,2073600,huge};
        for(auto pixels : sizes) {
            auto budget = 9ull * samples * lights;
            auto previous = pixels < budget ? pixels : budget;
            auto taps = static_cast<unsigned long long>(displayTaps) * samples * lights;
            auto fill = pixels < taps ? pixels : taps;
            auto n = capacity(lights, pixels);
            if(previous > (1u << 19)) {
                assert(n == 0);
                continue;
            }
            assert(n && !(n & (n-1)));
            assert(2*previous <= n && n < 4*previous);
            assert(3*fill <= 2ull*n);
            assert(n*sizeof(Pixel) <= 16u*1024*1024);
        }
    }
    std::puts("PASS bounded sparse lamp film and fallback");
}
