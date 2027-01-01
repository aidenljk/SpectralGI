#include "../../native/optics.cuh"
#include "../../native/live/lamp_budget.cuh"
#include <cassert>
#include <cstdio>
#include <limits>

// Exact contributions of three lamps, one occluded. The pre-visibility
// importance deliberately favours the hidden source. Enumeration gives
// 1.25 + 0 + 3.25 = 4.5 in every cell, with either reservoir size.
static void check(lampBudget::Plan p) {
    constexpr int n=1<<21;
    double x=0.,y=0.;
    unsigned visited=0;
    for(int i=0;i<n;++i) {
        unsigned seed=hash32(67893u+unsigned(i));
        if(!lampBudget::run(p,seed)) continue;
        visited++;
        double total=0.,chosen=0.;
        for(int j=0;j<p.count;++j) {
            float r=random01(seed);
            double pdf=r<.125f?.125:r<.375f?.25:.625;
            double lit=r<.125f?1.25:r<.375f?0.:3.25;
            double proxy=r<.125f?1.:r<.375f?6.:3.;
            double weight=proxy/pdf;
            total+=weight;
            if(random01(seed)*total<weight) chosen=lit/proxy;
        }
        const double sample=total*chosen/(p.count*p.chance);
        x+=sample;
        y+=sample*sample;
    }
    const double mass=double(visited)/(p.chance*n);
    const double error=std::abs(x/n-4.5);
    const double se=std::sqrt((y/n-(x/n)*(x/n))/n);
    std::printf("%d candidates inclusion %.5g mass %.6f mean %.6f se %.6g\n",
                p.count,p.chance,mass,x/n,se);
    assert(std::abs(mass-1.)<.012 && error<5*se);
}
int main() {
    using namespace lampBudget;
    for(bool one:{false,true}) for(unsigned mode=0;mode<4;++mode) {
        for(float v:{-1.f, std::numeric_limits<float>::infinity(), std::numeric_limits<float>::quiet_NaN()}) {
            Plan p=plan(mode,one,v,1.f);
            assert(p.count==(one?1:4) && p.chance==1.f);
        }
        float last=0.f;
        for(int i=0;i<5000;++i) {
            const float power=i*.01f;
            Plan p=plan(mode,one,power,1.f);
            assert(p.chance>=last && p.chance<=1.f && p.chance>0.f);
            assert((p.count==1 || p.count==4) && (!one || p.count==1));
            if(mode==0) assert(p.count==(one?1:4));
            if(mode<=1) assert(p.chance==1.f);
            last=p.chance;
        }
    }
    assert(plan(2,false,0.f,1.f).chance==.2f);
    assert(plan(2,false,100.f,0.f).count==4);
    for(unsigned mode=0;mode<4;++mode) {
        check(plan(mode,false,0.f,1.f));
        check(plan(mode,false,1.1f,.5f));
        check(plan(mode,true,1.1f,.5f));
    }
    std::puts("PASS compensated emitter reservoirs");
}
