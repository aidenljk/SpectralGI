// Direct equal-solid-angle quadrature, independent of the ellipse integral.
#include "../../native/bsdf.cuh"
#include "../../native/live/water_glint.cuh"
#include <cassert>
#include <cmath>
#include <cstdio>

constexpr V up={0.f,1.f,0.f};
constexpr double pi=3.1415926535897932;
static double reference(V v,V axis,float om) {
    using namespace waterGlint;
    const Frame f=frameOf(axis);
    double sum=0.;
    constexpr int N=65536;
    for(int i=0;i<N;++i) {
        const double d=om*(i+.5)/N,angle=2.399963229728653*i;
        const double radius=std::sqrt(d*(2.-d));
        const V l=axis*float(1.-d)+f.t*float(radius*std::cos(angle))+f.b*float(radius*std::sin(angle));
        if(l.y<=0.f) continue;
        const V h=unit(l+v);
        const double q=h.x*h.x+h.z*h.z+h.y*h.y*Alpha2;
        const double D=Alpha2/(pi*q*q);
        const double F=solveInterface(-v,h,1.f,1.3335f).fresnel;
        sum+=D*F*smithVis(l.y,v.y,Alpha2)*l.y;
    }
    return sum/N;
}
int main() {
    using namespace waterGlint;
    double worst=0.;
    for(float nv:{.998f,.68f,.28f,.08f}) {
        const V v=vec(-std::sqrt(1.f-nv*nv),nv,0.f);
        const Interface face=solveInterface(-v,up,1.f,1.3335f);
        for(float om:{1.105e-5f,5.9495e-5f}) {
            double referenceSum=0.,error=0.;
            for(int k=-2;k<=2;++k) for(int j=-2;j<=2;++j) {
                const V tangent=vec(-nv,-v.x,0.f);
                const V axis=unit(face.reflected+(tangent*float(k)+vec(0.f,0.f,float(j)))*(.42f*std::sqrt(2.f*om)));
                const double target=reference(v,axis,om);
                const auto g=disc(up,v,face.reflected,axis,om,face.fresnel);
                const V delta=g.direction-axis;
                assert(std::isfinite(g.power) && g.power>0.f && dot3(delta,delta)<2.02f*om);
                error+=std::abs(g.power-target);
                referenceSum+=target;
                if(!k && !j) assert(std::abs(g.power/target-1.)<.02);
            }
            std::printf("cos %.3f cone %.6g normalized L1 %.5f\n",nv,om,error/referenceSum);
            worst=std::max(worst,error/referenceSum);
        }
    }
    for(float a:{.05f,1.f,4.76f,48.7f}) for(float b:{a,3.f*a,1.e4f*a}) {
        const Mean m=average(0.f,0.f,a,b);
        assert(std::abs(m.density*std::sqrt((1.+a)*(1.+b))-1.)<2.e-5);
    }
    assert(worst<.055);
    std::puts("PASS angular width and capillary reflection");
}
