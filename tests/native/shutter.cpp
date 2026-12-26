// Independent quadrature of a moving projected drop. The integral of a streak
// over the image plane must not depend on its length or direction.
#include "../../native/optics.cuh"
#include "../../native/shutter.cuh"
#include <cmath>
#include <cstdio>
#include <algorithm>

static double reference(double x,double y,double du,double dv) {
    const int steps=4096;
    double sum=0;
    for(int i=0;i<steps;i++) {
        const double t=(i+.5)/steps-.5;
        const double u=x-t*du,v=y-t*dv;
        const double b=std::max(0.,1.-u*u-v*v);
        sum+=b*b;
    }
    return sum/steps;
}
int main() {
    unsigned seed=0xcafe;
    double worst=0,energy=0;
    int cases=0;
    for(float length:{0.f,.0001f,.001f,.26f,1.8f,5.5f,24.f,80.f}) for(float angle:{0.f,.41f,1.570796f}) {
        const float dx=cosf(angle)*length,dy=sinf(angle)*length;
        const auto k=shutterKernel(dx,dy,1.f);
        double sum=0;
        const int nx=int(ceilf((1.f+.5f*fabsf(dx))*24)),ny=int(ceilf((1.f+.5f*fabsf(dy))*24));
        for(int y=-ny;y<ny;y++) for(int x=-nx;x<nx;x++) sum+=shutterWeight(k,(x+.5f)/24,(y+.5f)/24);
        energy=std::max(energy,std::abs(sum/(24*24)/(3.14159265358979/3)-1.));
        for(int j=0;j<1200;j++) {
            const float t=random01(seed)-.5f,x=t*dx+2.4f*random01(seed)-1.2f,y=t*dy+2.4f*random01(seed)-1.2f;
            const double s=shutterWeight(k,x,y);
            if(!(s>=0 && s<=1.0001)) return 2;
            worst=std::max(worst,std::abs(s-reference(x,y,dx,dy)));
            cases++;
        }
    }
    std::printf("%d weights, max abs %.8f, relative mass error %.8f\n",cases,worst,energy);
    if(worst>.00015 || energy>.00005) return 1;
    std::puts("PASS shutter integration");
}
