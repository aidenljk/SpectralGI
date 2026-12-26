#include "../../native/sun_guide.h"
#include <cassert>
#include <cstdio>
#include <limits>

using namespace sgi::sunGuide;
static double massAt(const Grid& cdf,double x,double y,double radius,double edge) {
    double mass=0;
    for(int i=0;i<count;++i) {
        double px=((i%GUIDE_DISC+.5)*2/GUIDE_DISC-1)*radius;
        double py=((i/GUIDE_DISC+.5)*2/GUIDE_DISC-1)*radius;
        if(std::hypot(px-x,py-y)<=edge) mass+=cdf[i]-(i?cdf[i-1]:0);
    }
    return mass;
}

static void monotonic(const Grid& cdf) {
    float previous=0;
    for(auto value:cdf) {
        assert(std::isfinite(value) && value>=previous && value<=1.f);
        previous=value;
    }
    assert(previous==1.f);
}

int main() {
    Grid acc{},cdf{};
    assert(!distribution(acc.data(),cdf));
    for(int i=0;i<15;++i) acc[count/2+8+i]=i+1.f;
    assert(!distribution(acc.data(),cdf));
    acc[count/2+23]=1;
    assert(distribution(acc.data(),cdf));
    monotonic(cdf);
    acc[count/2+23]=std::numeric_limits<float>::infinity();
    assert(!distribution(acc.data(),cdf));
    acc[count/2+23]=-1;
    assert(!distribution(acc.data(),cdf));
    float eye[32]{},center[3]={10,5,-30};
    eye[0]=130; eye[1]=15; eye[2]=-70; eye[4]=-1;
    eye[12]=.5f; eye[13]=1.7f;
    assert(!camera(eye,center,400,0,cdf));
    eye[C_SUN+1]=1;
    assert(camera(eye,center,400,0,cdf));
    monotonic(cdf);
    const auto mass=massAt(cdf,-40,120,416,32);
    assert(mass>.45);
    eye[C_SUN+1]=-1;
    Grid night{};
    assert(camera(eye,center,400,0,night) && cdf==night);
    eye[C_SUN+1]=1.e-6f; // just above the horizon, tangent points along -Z
    eye[C_SUN]=1;
    assert(camera(eye,center,400,0,cdf));
    monotonic(cdf);
    assert(massAt(cdf,40,10,416,32)>.4);
    // A large participating medium expands the launch disk.
    assert(camera(eye,center,400,512,cdf));
    monotonic(cdf);
    assert(massAt(cdf,40,10,16+512+std::sqrt(16100.),48)>.4);
    std::printf("PASS cold sun guide, %.3f of the proposal inside 32 blocks, moon, fog and invalid scores\n",mass);
}
