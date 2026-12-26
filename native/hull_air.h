#pragma once
// Local air entrainment from a moving hull. Each quadrature station
// contributes to two bow shoulders and a weaker turbulent trail aft.
// Moments store integrated coverage, age and two components of drift,
// so the device can backtrace surface detail in the same wet domain.
#include "hull_response.h"

namespace weather::ripples {
struct Aeration {
    float strength=0;
    std::vector<F4> moments;
    bool active=false;

    void reset(float gain) {
        strength=gain;
        active=false;
        if(strength>0) moments.assign(A,F4{});
    }

    void emit(const Basin<HULL_SIDE>& lake,HullPath::Point pos,float speed,
              float ax,float az,float age,float dt) {
        const float onset=bound((speed-1.25f)/2.75f,0.f,1.f);
        if(!(strength>0 && onset>0.f)) return;
        // A finite quantity of air per travelled metre. Lateral
        // expansion approaches a limit while the streak spreads out.
        const float power=strength*dt*speed*onset*onset*(3.f-2.f*onset);
        const float spread=1.f-std::exp(-2.25f*age);
        const float drift=.87f*spread, beam=.138f+.15f*spread;
        const float bow=power*.90f*std::exp(-1.45f*age)*(.138f/beam);
        const float stern=power*.25f*std::exp(-1.96f*age);
        constexpr int r=HULL_RATE;
        constexpr int radius=10;
        const int ix=int(pos[0]*r),iz=int(pos[1]*r);
        const float inv=.5f/(beam*beam);
        if(bow<1.e-6f) return;
        active=true;
        for(int z=iz-radius;z<=iz+radius;z++) for(int x=ix-radius;x<=ix+radius;x++) {
            if(!lake.cell(x,z,lake.depth)) continue;
            const float u=(x+.5f)/r-pos[0],v=(z+.5f)/r-pos[1];
            const float a=ax*u+az*v,b=az*u-ax*v;
            const float d=std::abs(b)-(.52f+drift);
            const float q=8.f*(a-.38f)*(a-.38f)+inv*d*d;
            const float k=5.f*(a+.60f)*(a+.60f)+4.5f*b*b;
            if(q>8.f && k>8.f) continue;
            const float side=q<8.f?bow*hullGaussian(q):0.f;
            const float trail=k<8.f?stern*hullGaussian(k):0.f;
            const float amount=side+trail;
            const float cross=side*std::copysign(drift,b);
            const float along=(.16f*side+.42f*trail)*spread;
            auto& m=moments[z*N+x];
            m.x+=amount;
            m.y+=amount*age;
            m.z+=along*ax+cross*az;
            m.w+=along*az-cross*ax;
        }
    }
};
} // namespace weather::ripples
