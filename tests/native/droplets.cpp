// g++ -O2 -std=c++17 tests/native/droplets.cpp
// Trace the actual refractor mesh using the same ray epsilon as OptiX/Embree.
#include "../../native/spray.h"
#include <cassert>
#include <cstdio>
using namespace weather::spray;

static V point(const Vertex& v) { return vec(v.x,v.y,v.z); }
static bool intersect(const std::vector<Quad>& shell,V o,V d,V& p,V& normal,bool inside=false,unsigned* face=nullptr) {
    // Independent higher-precision intersection oracle for chords
    // within a few microns of a shared edge.
    auto det3=[](V a,V b,V c) {
        return a.x*(double(b.y)*c.z-double(b.z)*c.y)
             + a.y*(double(b.z)*c.x-double(b.x)*c.z)
             + a.z*(double(b.x)*c.y-double(b.y)*c.x);
    };
    double t=.5;
    for(const auto& q:shell) for(int k=0;k<2;k++) {
        const V a=point(q.v[0]),b=point(q.v[k+1])-a,c=point(q.v[k+2])-a;
        const V n=cross3(b,c);
        const double det=det3(d,b,c);
        if(std::abs(det)<1.e-17) continue;
        const double hit=det3(a-o,b,c)/det;
        if(hit>t || (inside?(hit<=0 || det<0):hit<TRACE_NEAR)) continue;
        const double u=-det3(o-a,d,c)/det,v=det3(o-a,d,b)/det;
        if(u<0 || v<0 || u+v>1) continue;
        if(face) *face=2u*unsigned(&q-shell.data())+k;
        normal=unit(n);
        t=hit;
    }
    p=o+d*float(t);
    return t<.5f;
}

int main() {
    assert(dielectric(LIQUID_DROP) && !dielectric(SPRAY_MATERIAL));
    for(int band=0;band<3;++band) assert(indexOf(LIQUID_DROP,band)==indexOf(3,band));
    unsigned state=996188;
    auto random=[&]() { return random01(state); };
    int entered=0,escapes=0,internal=0,stuck=0,grazing=0;
    int compared=0,changed=0;
    double cosineError=0;
    std::vector<Quad> shell;
    for(int j=0;j<1024;++j) {
        const V location=j<256?vec(.1f,72,.3f):j<512?vec(.1f,1.5f,.3f):
                         j<768?vec(418.3f,298.5f,-306.1f):vec(528.9f,-64.f,519.25f);
        Flight f{location,vec(random(),1.1f+2.f*random(),random()),
                 .115f,.0064f+.009f*random()};
        const V centre=f.point(f.age);
        shell.clear();
        encode(shell,f,random()*.045f,j%3);
        if(shell[0].material!=LIQUID_DROP) continue;
        for(int k=0;k<1152;++k) {
            V dir=unit(vec(random()-.5f,random()-.5f,random()-.5f));
            V r=vec(random()-.5f,random()-.5f,random()-.5f);
            V o=centre+unit(cross3(dir,r))*(f.radius*sqrtf(random()))-dir*.05f;
            V p,n;
            unsigned face;
            if(!intersect(shell,o,dir,p,n,false,&face)) continue;
            assert(dot3(dir,n)<0.f);
            ++entered;
            if(dot3(dir,n)>-.25f) ++grazing;
            auto b=boundary({0,0},LIQUID_DROP,true);
            auto hit=interfaceAt(dir,n,p,LIQUID_DROP,b,1,0,{});
            dir=hit.refracted;
            // Reference chord, testing outward-facing triangles only
            // from the entry point, before the origin displacement.
            V idealPoint,idealNormal;
            bool ideal=intersect(shell,p,dir,idealPoint,idealNormal,true);
            for(int i=0;i<128;++i) {
                o=cascade::insideDrop(shell[face/2],face%2,p,n,dir);
                if(!intersect(shell,o,dir,p,n,false,&face) || dot3(dir,n)<0) {
                    ++stuck;
                    break;
                }
                auto back=boundary(b.next,LIQUID_DROP,false);
                assert(back.next.current==0 && back.next.outer==0);
                auto exit=interfaceAt(dir,n,p,LIQUID_DROP,back,1,0,{});
                if(i==0 && ideal) {
                    auto ref=interfaceAt(dir,idealNormal,idealPoint,LIQUID_DROP,back,1,0,{});
                    V a=ref.fresnel==1.f?ref.reflected:ref.refracted;
                    V b=exit.fresnel==1.f?exit.reflected:exit.refracted;
                    ++compared;
                    if(dot3(n,idealNormal)<.99999f) ++changed;
                    cosineError+=.5*dot3(a-b,a-b);
                }
                if(exit.fresnel==1.f) { ++internal; dir=exit.reflected; continue; }
                assert(dot3(exit.refracted,n)>0.f);
                ++escapes;
                break;
            }
        }
    }
    std::printf("%d entered, %d grazing, %d internal reflections, %d through, %d lost and %d bound\n",
                entered,grazing,internal,escapes,stuck,entered-stuck-escapes);
    std::printf("first exit: %d changed faces out of %d original chords, mean 1-cos %.8g\n",
                changed,compared,cosineError/compared);
    std::fflush(stdout);
    assert(entered>20000 && grazing>1000 && internal>1000);
    assert(escapes==entered);
    assert(compared>.999*entered && changed<.009*compared && cosineError/compared<.0015);
    std::puts("PASS resolved liquid interfaces, critical angles and finite segments");
}
