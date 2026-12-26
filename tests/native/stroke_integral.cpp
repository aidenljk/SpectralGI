// Compare the closed-form finite line source integral with quadrature
// in scattering angle, including very short and near-grazing segments.
#include "../../native/optics.cuh"
#include "../../native/stroke_integral.cuh"
#include "../../native/rainfall.h"
#include <cstdio>

double numerical(double t,double b,double limit,double k,double sigma) {
    const double start=atan2(b,t),width=atan2(b,t-limit)-start;
    constexpr int steps=128;
    double sum=0;
    for(int j=0;j<=steps;j++) {
        const double q=1.-k*cos(start+width*j/steps);
        sum+=(j==0 || j==steps?1:(j%2?4:2))/(q*q);
    }
    return (1.-k*k)*exp(-sigma*sqrt(t*t+b*b))*width/(3*steps*b)*sum;
}
int main() {
    unsigned seed=105u;
    double err=0,rel=0;
    for(int i=0;i<40000;i++) {
        const float t=(random01(seed)-.5f)*800.f,b=.15f+exp2f(random01(seed)*15.f-6.f);
        const float length=.0001f+exp2f(random01(seed)*25.f-13.f);
        const float k=(i%5==0)?0.f:.8f*random01(seed);
        const float sigma=.002f*random01(seed);
        const float f=strokeIntegral(t,b,length,k,sigma);
        const double reference=numerical(t,b,length,k,sigma);
        if(!std::isfinite(f) || f<0.f) return 1;
        err=std::max(err,std::abs(f-reference));
        rel=std::max(rel,std::abs(f-reference)/std::max(1.e-8,reference));
    }
    std::printf("40000 segments worst absolute %.7g relative %.7g\n",err,rel);
    if(err>.00008 || rel>.0003) return 2;
    for(double rate:{0.,.1,1.,10.,25.,75.}) {
        sgi::rainfall::Distribution d(rate);
        double area=0;
        for(int i=0;i<4;i++) {
            auto b=d.band(i);
            area+=b.probability*sgi::rainfall::pi*b.radius*b.radius;
        }
        if(std::abs(area+d.unresolved()-d.areaAbove(0))>1.e-9) return 3;
        std::printf("R %.1f mm/h total %.6g streaks %.6g unresolved %.6g /m\n",rate,d.areaAbove(0),area,d.unresolved());
    }
    std::puts("PASS finite scattering and optical cross-section partition");
}
