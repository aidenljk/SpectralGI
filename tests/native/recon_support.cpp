#include "../../native/transport/recon_support.h"
#include "../../native/pupil.h"
#include <cassert>
#include <cstdio>
#include <random>

using reconSupport::Sensor;
static waterMask::Bounds point(float x,float y,float z) {
    return {{x,y,z},{x,y,z}};
}

int main() {
    OfflineParams o{};
    float c[]{0,0,0, 0,0,1, 1,0,0, 0,1,0, .5f,1.f};
    o.filterRadius=1.5f;
    const Sensor pin(c,100,100,o);
    assert(!pin.possible({},0,0,0));
    assert(!pin.possible(point(0,0,-1),0,0,0));
    assert(!pin.possible(point(0,0,1),0,1,0));
    assert(pin.possible(point(.514f,0,1),0,0,0));
    assert(pin.possible({{-2,-1,3},{-1,2,6}},0,0,0));
    assert(pin.possible(point(3,1,1),-3,-1,0));
    o.lens.invFocus=.3f;
    o.lens.radiusY=.12f; o.lens.radiusX=.4f;
    assert(Sensor(c,100,100,o).possible(point(.3f,0,.01f),0,0,0));
    assert(Sensor(c,100,100,o).possible(point(6,0,10),0,0,0));
    c[5]=0;
    assert(Sensor(c,100,100,o).possible(point(-10,0,-10),0,0,0));
    c[5]=1;
    // Compare against generated primary rays. Include both handednesses,
    // slightly imperfect bases, rebases, pixel shifts and polygonal pupils.
    std::mt19937 rng(0x9160ca12u);
    auto sample=[&](){return (rng()>>8)*0x1p-24f;};
    int tested=0;
    for(int i=0;i<2000;i++) {
        const float yaw=6.28f*sample(),a=std::sin(yaw),b=std::cos(yaw);
        const int w=1+int(sample()*4096),h=1+int(sample()*2160);
        c[0]=4000.f*sample()-2000.f; c[1]=255.f*sample(); c[2]=-4000.f*sample();
        c[3]=a; c[4]=.003f; c[5]=b;
        c[6]=b; c[8]=-a; c[10]=sample()<.5f?1.f:-1.f;
        c[12]=.01f+1.8f*sample(); c[13]=.3f+2.3f*sample();
        o.lens.radiusX=.9f*sample(); o.lens.radiusY=.7f*sample();
        o.lens.invFocus=sample()*2.f;
        o.lens.blades=i%2==0?0:5; o.lens.rotation=3.f*sample();
        o.filmShift[0]=sample()-.5f; o.filmShift[1]=sample()-.5f;
        o.filterRadius=.5f+3.f*sample();
        Sensor view(c,w,h,o);
        assert(view.valid);
        for(int j=0;j<512;j++) {
            const auto p=pupil::map(o.lens,sample(),sample());
            const float x=(sample()*(w+2*o.filterRadius)-o.filterRadius+o.filmShift[0]);
            const float y=(sample()*(h+2*o.filterRadius)-o.filterRadius+o.filmShift[1]);
            const float rx=(2*x/w-1)*c[12]*c[13]-p.x*o.lens.invFocus;
            const float ry=(2*y/h-1)*c[12]-p.y*o.lens.invFocus;
            const float z=std::exp(15.f*sample()-7.f);
            float q[3],shift[3];
            for(int k=0;k<3;k++) {
                const float origin=c[k]+c[k+6]*p.x+c[k+9]*p.y;
                const float d=c[k+3]+c[k+6]*rx+c[k+9]*ry;
                shift[k]=16.f*std::floor((origin+z*d)/16.f);
                q[k]=origin+z*d-shift[k];
            }
            assert(view.possible(point(q[0],q[1],q[2]),shift[0],shift[1],shift[2]));
            ++tested;
        }
    }
    std::printf("PASS empty, disjoint, filter, thin lens and %d primary rays\n",tested);
}
