#include "../../native/graphics_archive.h"
#include "../../native/atmosphere/glow_response.h"
#include <cassert>
#include <cstdio>

namespace {
using namespace graphics;
airglow::Response lines(float width,bool animated=false) {
    Archive a;
    a.words={{MAGIC,VERSION,1,9},{SkyBands,9,0,0},
             {Lambda},{Constant,630,557.7f,427.8f},{Sub},{Constant,width,width,width},{Div},
             {Constant,2,2,2},{Pow},{Neg},{Exp}};
    a.verify();
    float camera[128]{};
    return airglow::response(a.bind(a.words.data(),camera),animated);
}
}

int main() {
    assert(!lines(.012f,true).resolved);
    const auto sharp=lines(.012f);
    const auto smooth=lines(3.2f);
    assert(smooth.resolved && sharp.resolved);
    const float nm[3]={630.f,557.7f,427.8f};
    for(int j=0;j<3;j++) {
        const V expected=xyzToRgbE(cieXYZ(nm[j])*(.012f*sqrtf(PI)/CIE_Y_INTEGRAL));
        const auto& v=sharp.colours[j+3];
        const V delta=vec(v.x,v.y,v.z)-expected;
        const float error=sqrtf(dot3(delta,delta)/dot3(expected,expected));
        const auto& p=sharp.colours[j];
        std::printf("%.2f nm, signed %.8f %.8f %.8f, relative error %.8f\n",
                    nm[j],v.x,v.y,v.z,error);
        assert(p.x>0.f && p.y>0.f && p.z>0.f);
        assert(error<.001);
    }
    assert(sharp.colours[3].z<0 && sharp.colours[5].y<0);
    std::puts("PASS additive sky projection and signed colour");
}
