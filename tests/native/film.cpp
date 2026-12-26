// Colour and exposure sweeps independent of GPU reconstruction, bloom and packs.
#include "../../native/film.cuh"
#include "../../native/spectrum.cuh"
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <stdexcept>

namespace {
struct Lab { double L,a,b; };
Lab measure(V c) {
    double l=std::cbrt(.4122214708*c.x+.5363325363*c.y+.0514459929*c.z);
    double m=std::cbrt(.2119034982*c.x+.6806995451*c.y+.1073969566*c.z);
    double s=std::cbrt(.0883024619*c.x+.2817188376*c.y+.6299787005*c.z);
    return {.2104542553*l+.7936177850*m-.0040720468*s,
            1.9779984951*l-2.4285922050*m+.4505937099*s,
            .0259040371*l+.7827717662*m-.8086757660*s};
}
double hue(Lab a,Lab b) {
    return std::abs(std::atan2(a.a*b.b-a.b*b.a,a.a*b.a+a.b*b.b))*180./3.141592653589793;
}
float absmax(V a) { return std::max(maximum(a),maximum(-a)); }
void check(bool ok,const char* error) { if(!ok) throw std::runtime_error(error); }
}

int main() {
    double angle=0,drift=0,delta=0,legacy=0;
    float back=0,neutral=0;
    int count=0, vivid=0;
    for(int i=0;i<65536;++i) {
        float y=i/65535.f;
        back=std::max(back,std::abs(filmEncode(film::inverse(y))-displayEncode(y)));
    }
    for(float roll:{0.f,.25f,1.f}) {
        float last=0;
        for(int n=-768;n<1664;++n) {
            float x=std::exp2(n/64.f);
            V y=film::map(gray(x),roll);
            neutral=std::max(neutral,absmax(y-gray(film::tone(x,roll))));
            check(y.x+3e-6>=last,"grey must be monotone");
            last=y.x;
        }
        for(int nm=360;nm<=830;nm++) {
            V c=xyzToRgbE(cieXYZ(float(nm)));
            c=c/maximum(c);
            const auto source=measure(c);
            Lab prior{};
            for(int i=-160;i<=288;i++) {
                float exposure=std::exp2(i/32.f);
                const V rgb=c*exposure, m=film::map(rgb,roll);
                ++count;
                check(std::isfinite(m.x+m.y+m.z) && maximum(m)<=1.f && maximum(-m)<=0.f,"display gamut");
                const auto y=measure(m);
                if(i>-160) {
                    drift=std::max(drift,prior.L-y.L);
                    delta=std::max(delta,std::hypot(y.a-prior.a,y.b-prior.b));
                }
                prior=y;
                if(std::hypot(y.a,y.b)>=.005) {
                    angle=std::max(angle,hue(source,y));
                    V old=film::encode(rgb,roll,false);
                    Lab before=measure(linear(old));
                    if(std::hypot(before.a,before.b)>.005) { legacy+=hue(source,before); ++vivid; }
                }
            }
        }
    }
    std::printf("%d spectra: grey %.8f inverse %.8f lightness reversal %.8f max chroma step %.6f "
                "max hue error %.6f deg (legacy mean %.2f deg)\n",count,neutral,back,drift,delta,angle,legacy/vivid);
    std::fflush(stdout);
    check(neutral<3e-6 && back<2e-6,"neutral axis or legacy interchange");
    check(drift<5e-6 && delta<.008,"discontinuous exposure sweep");
    check(angle<.02,"spectral hue");
}
