#include "../../native/emitter_profile.h"
#include <cassert>
#include <cstdio>

using namespace sgi::lightProfile;
namespace {
bool profileClose(float a,float b,float tol=2.e-6f) {return std::abs(a-b)<=tol;}
constexpr unsigned flame=lamp::Torch|lamp::Cutout;
constexpr int w=32,h=24,rows=16;
std::array<unsigned,w*h> pixels{};
std::array<unsigned char,w*h> spec{};
Atlas atlas{w,h,rows,reinterpret_cast<const unsigned char*>(pixels.data()),spec.data()};
Bounds box{0,0,.5f,1.f};
constexpr unsigned white=0xffffffu;

Emitter face(bool transpose,bool flipX,bool flipY) {
    Emitter e{};
    e.corner={3,7,-2,12.f};
    e.edgeU={-3,0,0,flipX?.5f:0.f};
    e.edgeV={0,4,0,flipY?1.f:0.f};
    e.diag={-3,4,0,.5f};
    const float dx=flipX?-.5f:.5f,dy=flipY?-1.f:1.f;
    e.uv=transpose?F4{0,dy,dx,0}:F4{dx,0,0,dy};
    e.uv2={dx,dy,0,0};
    return e;
}

void rect() {
    // Asymmetric position, bright only in a 2 by 3 patch. Leaves
    // in the old six-point lattice miss both lit columns.
    for(int y=0;y<16;++y) for(int x=0;x<16;++x)
        pixels[y*w+x]=(x>=7 && x<9 && y>=4 && y<7)?0xffffffffu:0xff507f9fu;
    Cache cache;
    const auto p=cache.get(atlas,box,flame,white);
    assert(p.exact && profileClose(p.mean,6.f/256));
    assert(cache.get(atlas,box,flame,0x808080).mean==0.f);
    assert(cache.get(atlas,box,flame,white).mean==p.mean);
    for(int i=0;i<8;++i) {
        Emitter e=face(i&1,i&2,i&4),old=e;
        assert(compact(e,p.light));
        const float padU=1.e-6f*w+16.f/65535.f,padV=1.e-6f*rows+16.f/65535.f;
        assert(profileClose(e.corner.w,12.f*(2.f+2*padU)*(3.f+2*padV)/256.f));
        assert(p.light.u0<7.f/w-box.u1/65535.f && p.light.v1>7.f/rows+box.v1/65535.f);
        assert(profileClose(e.edgeU.x*e.edgeV.y,-e.corner.w));
        assert(e.uv2.z==1 && e.diag.w==.5f);
        for(int j=0;j<4;++j) {
            const float u=e.edgeU.w+(j&1?e.uv.x:0)+(j&2?e.uv.z:0);
            const float v=e.edgeV.w+(j&1?e.uv.y:0)+(j&2?e.uv.w:0);
            const float s=(3-e.corner.x-(j&1?e.edgeU.x:0))/3;
            const float t=(e.corner.y-7+(j&2?e.edgeV.y:0))/4;
            assert(profileClose(u,old.edgeU.w+s*old.uv.x+t*old.uv.z));
            assert(profileClose(v,old.edgeV.w+s*old.uv.y+t*old.uv.w));
            assert(profileClose(u,p.light.u0)||profileClose(u,p.light.u1));
            assert(profileClose(v,p.light.v0)||profileClose(v,p.light.v1));
        }
    }
    auto bent=face(false,false,false);
    bent.diag.z=.01f;
    assert(!compact(bent,p.light));
    auto skew=face(true,false,true);
    skew.uv2.y=.5f;
    assert(!compact(skew,p.light));
    assert(!measure(atlas,{0,0,0,1},flame,white).exact);
    assert(!measure(atlas,{0,0,1.5f,1},flame,white).exact);
    auto fractional=measure(atlas,{7.75f/w,4.25f/rows,9.25f/w,7.75f/rows},flame,white);
    assert(profileClose(fractional.mean,(1.25f*2.75f)/(1.5f*3.5f)));
}

void alpha() {
    pixels.fill(0x5fffffffu);
    spec.fill(254);
    assert(measure(atlas,box,flame,white).mean==0);
    assert(profileClose(measure(atlas,box,lamp::Authored,white).mean,1.f));
    pixels.fill(0x60ffffffu);
    spec.fill(255);
    assert(profileClose(measure(atlas,box,flame,white).mean,1.f));
    assert(measure(atlas,box,flame|lamp::Authored,white).mean==0);
    spec[2*w+3]=127;
    assert(profileClose(measure(atlas,box,flame|lamp::Authored,white).mean,.5f/256));
    assert(profileClose(measure(atlas,box,0,0x800000).mean,.0722f*srgbToLinear(128.f/255)));
    assert(lamp::mode(5u|(1u<<18)|(399u<<19))==lamp::Uniform);
    assert(lamp::mode(5u|(1u<<16)|(1u<<19))==flame);
    assert(lamp::mask(159.f/255,flame,0)==0 && lamp::mask(159.f/255,1,0)>0);
    assert(lamp::mask(.2f,flame|lamp::Authored,254)==1);
}

void patches() {
    Patches changes;
    changes.reset(w,h);
    const Pixels lamp{0,0,16,16};
    assert(changes.watch(lamp));
    assert(!changes.update({16,4,17,5}));
    assert(changes.update({15,15,16,16}));
    assert(!changes.watch(lamp));
    assert(!changes.update({15,15,16,16}));
    changes.reset(w,h);
    assert(!changes.update({0,0,w,h}));
    assert(!changes.watch(lamp));
    changes.reset(w,h);
    assert(changes.watch(lamp));
}
}

int main() {
    rect();
    alpha();
    patches();
    std::puts("PASS emitter power, sampling domain, mask and atlas patches");
}
