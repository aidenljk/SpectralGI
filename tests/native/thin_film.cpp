// Independent double-precision Airy sum with complex phase. Also
// exercise the opaque limit, matched interfaces and frustrated TIR.
#include "../../native/thin_film.cuh"
#include <algorithm>
#include <complex>
#include <cstdio>
#include <cstdlib>
#include <vector>

using namespace interference;
using C=std::complex<double>;
static void check(bool ok,const char* what) {
    if(!ok) {std::fprintf(stderr,"FAIL %s\n",what);std::exit(1);}
}
static double airy(const Stack& s,double c) {
    const C a=s.host,b=s.film,d(s.n,s.k);
    const C p=a*a*(1-c*c);
    const C A=a*c,B=std::sqrt(b*b-p),D=std::sqrt(d*d-p);
    const C turn=std::exp(C(0,2*s.phase)*B);
    auto sum=[&](C x,C y,C z) {
        const C r=(x-y)/(x+y),t=(y-z)/(y+z);
        return std::norm((r+turn*t)/(1.+turn*r*t));
    };
    return .5*(sum(A,B,D)+sum(a*a/A,b*b/B,d*d/D));
}
static double integrate(const Stack& s,int n) {
    double v=0;
    for(int i=0;i<n;i++) {
        double c=(i+.5)/n;
        v+=2*c*airy(s,c);
    }
    return v/n;
}
int main() {
    unsigned seed=3124;
    auto draw=[&] {return random01(seed);};
    double maxe=0,esq=0;
    constexpr int count=150000;
    for(int i=0;i<count;i++) {
        float lambda=360+470*draw();
        V nk=opticalConstants(230+(i%8),lambda);
        Stack s{1+draw(),1+2.1f*draw(),nk.x,nk.y,2*PI*draw()*2000/lambda};
        if(i%6==1) s.film=s.host;
        if(i%6==2) s.phase=0;
        if(i%6==3) {s.n=.001f+5.f*draw();s.k=.001f+8.f*draw();}
        if(i%6==4) {s.n=1.58f;s.k=0;}
        const float c=.0002f+.9998f*draw();
        double g=reflectance(s,c),v=airy(s,c);
        check(g>=0 && g<=1 && std::isfinite(v),"passivity and finiteness");
        maxe=std::max(maxe,std::abs(g-v));
        esq+=(g-v)*(g-v);
    }
    std::printf("Airy %d max %.9f RMS %.9f\n",count,maxe,std::sqrt(esq/count));
    check(maxe<.0002 && std::sqrt(esq/count)<.000002,"amplitudes");
    Stack ar{1,1.25f,1.5625f,0,PI/(2*1.25f)};
    check(reflectance(ar,1.f)<1.e-10f,"quarter-wave cancellation");
    Stack gap{1.6f,1,1.6f,0,0};
    check(reflectance(gap,.18f)<1.e-8f,"zero gap");
    gap.phase=.2f;
    float shortGap=reflectance(gap,.18f);
    gap.phase=20;
    check(shortGap>0 && shortGap<.9f && reflectance(gap,.18f)>.99999f,"frustrated TIR");
    gap.phase=3;
    const float critical=std::sqrt(1.f-1.f/(gap.host*gap.host));
    check(std::abs(reflectance(gap,critical)-airy(gap,double(critical)+1.e-7))<2.e-5,"critical limit");
    std::vector<double> err;
    for(int i=0;i<800;i++) {
        const float lambda=360+470*draw();
        auto nk=opticalConstants(230+i%8,lambda);
        Stack s{i%3?1.f:1.5f,1+1.95f*draw(),nk.x,nk.y,2*PI*draw()*1800/lambda};
        const double avg=moment(s);
        check(avg>=0 && avg<=1,"integrated passivity");
        err.push_back(std::abs(integrate(s,4096)-avg));
    }
    std::sort(err.begin(),err.end());
    std::printf("angular moment abs p50 %.7f p95 %.7f max %.7f\n",err[400],err[760],err.back());
    check(err[760]<.0005 && err.back()<.004,"directional average");
    std::puts("PASS coherent metallic film, transfer matrix, critical and evanescent regimes");
}
