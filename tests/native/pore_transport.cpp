// Compare the reduced scattering fit to geometrical optics on a smooth
// transparent grain. Numerical integration is confined to the test.
#include "../../native/optics.cuh"
#include "../../native/spectrum.cuh"
#include "../../native/graphics_eval.cuh"
static Params params{};
#include "../../native/scene.cuh"
#include <cassert>
#include <cstdio>
#include <cmath>

static double transport(double ambient) {
    // Uniform projected area. Integrate external reflection, transmitted
    // rays with successive internal reflections and their angular losses.
    constexpr int bins=65536;
    constexpr double grain=1.5,pi=3.141592653589793;
    double sum=0;
    for(int j=0;j<bins;j++) {
        const double ca=std::sqrt((j+.5)/bins);
        const double cb=std::sqrt(1-(ambient/grain)*(ambient/grain)*(1-ca*ca));
        const double a=std::acos(ca),b=std::acos(cb);
        const double s=(ambient*ca-grain*cb)/(ambient*ca+grain*cb);
        const double p=(grain*ca-ambient*cb)/(grain*ca+ambient*cb);
        const double f=.5*(s*s+p*p);
        sum+=f*(1-std::cos(pi-2*a));
        double mass=(1-f)*(1-f);
        for(int n=0;mass>1.e-14 && n<4096;n++,mass*=f)
            sum+=mass*(1-std::cos(2*(a-b)+n*(pi-2*b)));
    }
    return sum/bins;
}

int main() {
    const double air=transport(1),water=transport(1.3335),ratio=water/air;
    assert(std::abs(ratio-immersion::FilledRatio)<2.e-6);
    double worst=0;
    for(int i=0;i<=4096;i++) {
        const float dry=float(i)/4096;
        float previous=dry;
        for(unsigned pore=0;pore<=64;pore++) {
            const double factor=1.-(1.-ratio)*(pore/64.);
            const float wet=immersion::saturated(gray(dry),pore).x;
            assert(wet>=0 && wet<=previous+2.e-7 && wet<=1);
            double reference=0.;
            if(dry>0.f) {
                const double t=(1.-dry)*(1.-dry)/(2.*dry*factor);
                reference=1+t-std::sqrt(t*(t+2));
            }
            worst=std::max(worst,std::abs(wet-reference));
            previous=wet;
        }
    }
    assert(worst<4.e-7);
    // The side and medium are only known at BSDF construction time.
    Surface s{};
    s.ng=s.ns=vec(0,1,0); s.albedo=vec(.2f,.5f,.77f); s.f0=gray(.04f); s.alpha=.72f;
    for(unsigned m:{0u,1u,3u,6u,0x3f76e403u}) {
        for(unsigned pore:{0u,40u,64u}) {
            s.pores=static_cast<unsigned char>(pore);
            const V want=kind(m)==3 && pore?immersion::saturated(s.albedo,pore):s.albedo;
            const V a=makeBsdf(s,s.ns,m).diffuse,b=makeBsdfRaw(s,-s.ns,m).diffuse;
            assert(dot3(a-want,a-want)<1.e-12f && dot3(b-want,b-want)<1.e-12f);
        }
    }
    std::printf("PASS pore transport, air %.8f water %.8f ratio %.8f max error %.3g\n",air,water,ratio,worst);
}
