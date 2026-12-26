// A centred difference on the actual refracted direction checks the
// projected (not world-space) shutter velocity. Solid angle, endpoint
// and both Snell events are separate checks.
#include "../../native/optics.cuh"
#include "../../native/streak_window.cuh"
#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdio>
#include <random>

static float norm(V v) { return std::sqrt(dot3(v,v)); }

int main() {
    std::mt19937 rng(17219);
    std::uniform_real_distribution<float> uniform(0.f,1.f);
    auto rand=[&](){return uniform(rng);};
    auto signed3=[&](){return vec(2*rand()-1,2*rand()-1,2*rand()-1);};
    float snell=0,reach=0,area=0,motion=0;
    for(int i=0;i<80000;++i) {
        const V g=unit(signed3()),w=signed3(),v=signed3()*5.f;
        const float h=.7f+10.f*rand(),d=i%10?.04f+(.5f*h-.04f)*rand():0.f;
        const float n=i%7?1.31f+.22f*rand():1.f;
        const V rel=-g*h+(i%11?(w-g*dot3(w,g))*8.f:gray(0));
        using precipitation::projectWindow;
        const auto f=projectWindow(rel,v,g,d,n);
        const V a=unit(f.air),b=unit(f.glass),ray=unit(f.relative);
        const Interface enter=solveInterface(a,g,1.f,n),exit=solveInterface(b,g,n,1.f);
        assert(enter.fresnel<1.f && exit.fresnel<1.f);
        snell=std::max({snell,norm(enter.refracted-b),norm(exit.refracted-a),norm(ray-a)});
        reach=std::max(reach,norm(f.air*(h-d)+f.glass*d-rel)/norm(rel));
        const float spread=slabSpread(norm(f.air+g),h-d,d,n);
        area=std::max(area,fabsf(dot3(f.relative,f.relative)*spread-1.f));
        const float eps=.0007f*norm(rel)/(1.f+norm(v));
        const V next=unit(projectWindow(rel+v*eps,v,g,d,n).relative);
        const V prev=unit(projectWindow(rel-v*eps,v,g,d,n).relative);
        const V reference=(next-prev)*(.5f/eps);
        const V speed=(f.velocity-ray*dot3(f.velocity,ray))*(1.f/norm(f.relative));
        motion=std::max(motion,norm(reference-speed)/(1.f+norm(speed)));
    }
    std::printf("window Snell %.6g endpoint %.6g solid angle %.6g projected velocity %.6g\n",snell,reach,area,motion);
    assert(snell<.00002f && reach<.00001f && area<.00002f && motion<.003f);
    std::puts("PASS rain and snow through parallel windows");
}
