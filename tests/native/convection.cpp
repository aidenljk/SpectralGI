#include "../../native/atmosphere/convection.h"
#include <cassert>
#include <cstdio>

int main() {
    using namespace atmosphere;
    double minSpeed=1,maxSpeed=0,worst=0;
    for(int height=4;height<=512; ++height) {
        double count=convectiveCycles(height);
        double speed=3.*count*height/(.111*86400.);
        minSpeed=std::min(minSpeed,speed);
        maxSpeed=std::max(maxSpeed,speed);
        assert(count>0 && count==std::floor(count));
        assert(cloudPhase(0,height,true)==cloudPhase(86400.,height,true));
        for (int i=0;i<1024;i++) {
            double t=i*(86400./1024);
            const double a=cloudPhase(t,height,true),b=cloudPhase(t+.05,height,true);
            assert(a>=0 && a<=1 && b>=0 && b<=1);
            double distance=std::remainder(b-a,1.)*3.*height/.111;
            worst=std::max(worst,std::abs(distance-speed*.05));
            double error=std::remainder(a-cloudPhase(t,height,false),1.)*3.*height/.111;
            assert(std::abs(error)<.04);
        }
    }
    assert(worst<.001 && minSpeed>.70 && maxSpeed<.86);
    std::printf("thermal speed %.5f..%.5f, max 50 ms displacement error %.7f\n",minSpeed,maxSpeed,worst);
    std::puts("PASS rising cloud clock");
}
