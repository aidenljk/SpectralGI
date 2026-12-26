#include "../../native/phase_profiles.h"
#include "../../native/rainbow.cuh"
#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdio>

static rainfall::Tables data;
int main() {
    using namespace rainbow;
    rainfall::expand(data);
    float worst=0.f,weak=100.f;
    for(int r=0;r<5;r++) {
        const int lower=std::min(1,r/2);
        const RainOptics rain{data.data(),lower,r*.5f-lower,0,0,0};
        float prevPrimary=0.f,prevSecondary=90.f;
        for(int nm:{450,550,650}) {
            auto peak=[&](int i,int j) {
                float best=0.f,at=-1.f;
                for(int a=i;a<=j;++a) {
                    const float p=phase(rain,angle(.1f*a),float(nm));
                    if(p>best) { best=p; at=.1f*a; }
                }
                return at;
            };
            const float primary=peak(375,440),secondary=peak(480,575);
            std::printf("profile %g nm %d primary %.2f secondary %.2f\n",r*.5,nm,primary,secondary);
            assert(primary>39.f && primary<43.5f && secondary>49.f && secondary<56.f);
            assert(primary>prevPrimary && secondary<prevSecondary);
            const float p=phase(rain,angle(primary),nm),s=phase(rain,angle(secondary),nm);
            const float band=phase(rain,angle(46.f),nm);
            assert(p>3*s && s>3*band);
            prevPrimary=primary;
            prevSecondary=secondary;
        }
        for(int i=0;i<=1280;i++) {
            const auto a=angle(12.f+i*.05f);
            V sum=gray(0.f);
            for(int nm=360;nm<830;nm++) {
                float p=phase(rain,a,nm+.5f);
                assert(std::isfinite(p) && p>0.f);
                sum=sum+cieXYZ(nm+.5f)*p;
            }
            const V y=xyzToRgbE(sum/CIE_Y_INTEGRAL),x=rgb(rain,a);
            for(int c=0;c<3;c++) {
                weak=std::min(weak,component(x,c));
                worst=std::max(worst,std::abs(component(y-x,c)));
            }
            assert(phase(rain,a,360.f)>0 && phase(rain,a,830.f)>0);
        }
    }
    std::printf("observer max error %.9g, minimum RGB %.9g\n",worst,weak);
    assert(worst<1.e-6f);
    double error=0.;
    for(int i=0;i<1024;++i) {
        const float a=i/100.f,b=i%5?std::sin(i*.38f)+1.2f:a+(i%17)*.0002f;
        const double avg=a==b?std::exp(-double(a)):(std::exp(-double(a))-std::exp(-double(b)))/(double(b)-a);
        error=std::max(error,std::abs(exponentialMean(a,b)-avg));
    }
    std::printf("integral absolute error %.8g\n",error);
    assert(error<1.e-6);
    std::puts("PASS solar disc in rain");
}
