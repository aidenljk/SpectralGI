#include "../../native/optics.cuh"
#include "../../native/transport/height_fog.cuh"
#include <cassert>
#include <cmath>
#include <cstdio>
#include <random>

namespace {
using heightFog::Column;
// Antiderivative with respect to height, in long double. Independent of
// the implementation's subdivision, exponential quotient and inverse.
long double exact(Column p,long double a,long double b) {
    long double top=heightFog::cutoff*p.scale;
    auto primitive=[&](long double y) {
        if(y<=0) return y;
        return -p.scale*std::expm1(-std::min(y,top)/p.scale);
    };
    if(p.dy==0) {
        if(p.offset>=top) return 0;
        return (b-a)*p.density*std::exp(-std::max(0.L,(long double)p.offset)/p.scale);
    }
    long double i0=primitive(p.offset+a*p.dy),i1=primitive(p.offset+b*p.dy);
    return (i1-i0)*p.density/p.dy;
}
}

int main() {
    using namespace heightFog;
    std::mt19937 rng(39);
    auto u=[&]() {return std::generate_canonical<float,24>(rng);};
    double maxVisibility=0,maxInverse=0,maxSplit=0;
    int valid=0,hits=0;
    for(int i=0;i<400000;i++) {
        float scale=std::pow(10.f,6*u()-2);
        float rho=std::pow(10.f,4*u()-3);
        float length=std::pow(10.f,4*u()-1);
        float dy=i%8==0?0.f:2*u()-1;
        if(i%8==1) dy*=1.e-6f;
        float h=i%3?(12*u()-2)*scale:-dy*length*u();
        Column c{h,dy,scale,rho};
        float a=0,b=length;
        bool active=clipTop(c,a,b);
        const float total=active?depth(c,a,b):0;
        double expected=double(exact(c,0,length));
        double vis=std::abs(std::exp(-double(total))-std::exp(-expected));
        maxVisibility=std::max(maxVisibility,vis);
        if(!active) continue;
        valid++;
        assert(total>=0.f && std::isfinite(total));
        float split=a+u()*(b-a);
        float check=depth(c,a,split)+depth(c,split,b);
        maxSplit=std::max(maxSplit,std::abs(std::exp(-double(check))-std::exp(-double(total))));
        float target=-std::log1p(-u());
        float t=sample(c,a,b,target);
        if(t==miss) {
            assert(target>=total-2.e-6f);
            continue;
        }
        hits++;
        assert(t>=a && t<=b && std::isfinite(t));
        double err=std::abs(std::exp(-double(target))-std::exp(-double(exact(c,0,t))));
        maxInverse=std::max(maxInverse,err);
    }
    std::printf("Valid %d hits %d, max T %.8g inverse CDF %.8g split %.8g\n",
                valid,hits,maxVisibility,maxInverse,maxSplit);
    // At 512-1024 m, one float step in distance spans up to 6e-4
    // optical depths at the largest density. Only inversion incurs it.
    assert(hits>50000 && maxVisibility<5.e-6 && maxInverse<.00025 && maxSplit<3.e-6);
    std::puts("PASS bounded exponential height fog and free-flight inversion");
}
