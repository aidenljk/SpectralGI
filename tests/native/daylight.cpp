#include "../../native/atmosphere/daylight.h"
#include <cassert>
#include <cstdio>
#include <cmath>
#include <vector>

using namespace atmosphere;
namespace {
float distance(V a,V b) {
    const V e=a-b;
    return sqrtf(dot3(e,e)/dot3(b,b));
}
template<int N>
void checkBands(const Group (&groups)[N],const F4* data) {
    float worst=0,solarError=0;
    for(int mode=0;mode<5;++mode) {
        // Analytical smooth spectral responses. No lookup of a rendered colour.
        auto response=[&](float nm) {
            const float x=(nm-360.f)/470.f;
            return mode==0?1.f:mode==1?x:mode==2?x*x:mode==3?x*x*x:expf(-3.f*x);
        };
        V reference{},weighted{};
        for(int i=0;i<N;i++) {
            const float u=470.f/(N*3-1);
            weighted=weighted+project(groups[i],vec(response(360+i*3*u),response(360+(i*3+1)*u),response(360+(i*3+2)*u)));
        }
        double X=0,Y=0,Z=0;
        for(int i=0;i<FINE;i++) {
            const float nm=360.f+i/float(SUBDIVISIONS);
            const auto b=basis(nm,N*3);
            assert(b.first>=0 && b.first+3<N*3);
            float value=0;
            for(int j=0;j<4;++j) value+=response(360.f+(b.first+j)*470.f/(N*3-1))*element(b.weight,j);
            if(mode<=1) assert(fabsf(value-response(nm))<.000001f);
            const float solar=solarSampleAt(data,i);
            solarError=std::max(solarError,fabsf(extraterrestrial(data,nm)-solar));
            const V a=cieXYZ(nm);
            const double s=value*solar*((i==0 || i==FINE-1)?.5:1.)/SUBDIVISIONS/CIE_Y_INTEGRAL;
            X+=s*a.x; Y+=s*a.y; Z+=s*a.z;
        }
        reference=xyzToRgbE(vec(float(X),float(Y),float(Z)));
        if(mode==0) {
            assert(std::abs(Y-14.7)<.00001);
            std::printf("%d bands, solar RGB %.7f %.7f %.7f, Y %.7f\n",N*3,reference.x,reference.y,reference.z,Y);
        }
        worst=std::max(worst,distance(weighted,reference));
    }
    std::printf("projection error %.7g, lookup roundoff %.7g\n",worst,solarError);
    assert(worst<.000003f && solarError<.01f);
}
}

int main() {
    Tables table{};
    daylight::build(table);
    std::vector<F4> packed(DIFFUSE+1);
    std::copy(std::begin(table.data),std::end(table.data),packed.data()+FLUX);
    const F4* data=packed.data();
    const auto green=daylight::properties(550.);
    assert(green.x*8.f>.095f && green.x*8.f<.101f && green.y==1.f);
    assert(green.z>.001f && green.z<.005f);
    checkBands(table.live,data);
    checkBands(table.photo,data);
    // Fraunhofer H-alpha must survive both the quantisation and sub-nm lookup.
    const float line=extraterrestrial(data,656.46f);
    const float side=.5f*(extraterrestrial(data,655.6f)+extraterrestrial(data,657.4f));
    std::printf("solar H-alpha %.6f / %.6f\n",line,side);
    assert(line<side*.55f && line>0.f);
    std::puts("PASS daylight");
}
