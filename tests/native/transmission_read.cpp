// The light walk spends no texture work on opaque receivers. Check
// everything read by the shadow walk and by the solar photon walk.
#include "../../native/optics.cuh"
#include "../../native/spectrum.cuh"
#include "../../native/graphics_eval.cuh"
static Params params{};
#include "../../native/scene.cuh"
#include <cassert>
#include <cstdio>
#include <initializer_list>

namespace {
void equalVector(V a,V b) { assert(a.x==b.x && a.y==b.y && a.z==b.z); }

Quad face(bool water,unsigned material) {
    Quad q{};
    q.material=material;
    // A horizontal patch with upward normal or a pane with normal +x.
    const int u[4]={0,0,1,1},v[4]={0,1,1,0};
    for(int i=0;i<4;++i) {
        auto& p=q.v[i];
        p.x=water?1.f+u[i]:1.f;
        p.y=water?63.f:64.f-u[i];
        p.z=1.f+v[i];
        p.u=float(u[i]); p.v=float(v[i]);
        p.rgba=0xff9988bbu;
    }
    return q;
}

unsigned compare(unsigned tri,unsigned uv,V point,V dir) {
    const Hit hit{1.f,tri,0u,uv};
    const auto a=unpack(hit,point-dir,dir);
    const auto b=unpack<SurfaceRead::Transmission>(hit,point-dir,dir);
    equalVector(a.point,b.point);
    equalVector(a.ng,b.ng);
    assert(a.material==b.material && a.contact==b.contact);
    assert(a.displaced==b.displaced && a.upperTriangle==b.upperTriangle);
    assert(a.boundaryAlpha==b.boundaryAlpha && sampledBoundary(a)==sampledBoundary(b));
    assert(a.coverage==b.coverage);
    if(thinFilm(a.material)) equalVector(a.albedo,b.albedo);
    if(paneWater(a)) equalVector(a.ns,b.ns);
    if(a.material==LIQUID_DROP)
        assert(a.instance==b.instance && a.quad==b.quad);
    return (a.coverage>0 ? 1u : 0u) | (paneWater(a)?2u:0u) | (a.boundaryAlpha>0.f?4u:0u);
}
}

int main() {
    Quad q{};
    const Quad* first=&q;
    params.sections=&first;
    unsigned pixels[4]={0xffcc8844,0xcceebb77,0x20cc8833,0x904488cc};
    unsigned spec[4]={255,20,155,255};
    params.atlasWidth=params.atlasHeight=2;
    params.atlas=reinterpret_cast<unsigned char*>(pixels);
    params.specAtlas=spec;
    params.camera[C_WET]=1.f;
    params.camera[C_SPEED]=8.f;
    params.camera[C_WIND]=PI;
    params.waves.clock=21.25f;
    params.waves.rain=4.24f;
    static ImpulseTile hull{};
    static F4 foam[RIPPLE_AREA]{};
    hull.level=63.f; hull.rate=HULL_RATE;
    for(auto& row:hull.wet) row=~0u;
    for(auto& sample:foam) sample={1.f,.1f,0.f,0.f};
    params.waves.impulses=&hull;
    params.waves.aeration=foam;

    unsigned seed=452453,wet=0,breaker=0,frost=0,frame=0,n=0;
    for(unsigned m:{0u,1u,2u,3u,4u,FOLIAGE|4u,6u,7u,TINTED_GLASS,0x9765e202u,unsigned(LIQUID_DROP)}) {
        q=face(m==3,m);
        for(int mode=0;mode<4;++mode) {
            params.camera[C_FEATURES]=float((mode&1?WET_SURFACES:0)|(mode&2?ROUGH_SOLIDS:0));
            for(int i=0;i<4096;++i) {
                const unsigned u=unsigned(random01(seed)*65536),v=unsigned(random01(seed)*65536);
                V p=m==3?vec(1.f+u/65536.f,63.f,1.f+v/65536.f):
                         vec(1.f,64.f-u/65536.f,1.f+v/65536.f);
                V dir=m==3?vec(0,-1,0):vec(-1,0,0);
                const bool upper=u>v;
                const unsigned x=upper?v:v-u,y=upper?u-v:u;
                const bool contact=dielectric(m) && m!=LIQUID_DROP && !(i%5);
                q.v[0].rgba=contact?0x039988bbu:0xff9988bbu;
                for(int j=1;j<4;++j) q.v[j].rgba=contact?0x009988bbu:0xff9988bbu;
                const unsigned mask=compare(upper,x|(y<<16),p,i&1?dir:-dir);
                wet+=(mask&2)!=0;
                frost+=(mask&4)!=0;
                breaker+=m==3 && (mask&1);
                frame+=m==TINTED_GLASS && (mask&1);
                ++n;
            }
        }
    }
    assert(wet && frost && breaker && frame);
    std::printf("Transmission: %u reads, wet %u frost %u foam %u tinted %u\n",n,wet,frost,breaker,frame);
}
