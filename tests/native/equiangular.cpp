#include "../../native/optics.cuh"
#include "../../native/transport/direct_sampling.cuh"
#include <cassert>
#include <cmath>
#include <cstdio>
#include <initializer_list>

static long double width(long double first,long double last,long double tc,long double D) {
    return std::atan2(D*(last-first),D*D+(first-tc)*(last-tc));
}

static int crossings,missed,pdfErrors,nonmonotone,total;
static double worstPdf,worstU,overflow;
static void probe(float a,float b,float x,float h) {
    auto e=equiSetup(vec(0,0,0),vec(1,0,0),vec(x,h,0),a,b);
    long double D=std::max(h,.0001f),r=width(a,b,x,D);
    auto cdf=[&](float t) { return double(width(a,t,x,D)/r); };
    float last=a;
    for(int i=0;i<=1024;i++) {
        const float u=i==1024?.99999994f:float(i)/1024.f;
        const float raw=equiSample(e,u);
        const float t=clampf(raw,a,b);
        const float density=equiPdf(e,t);
        const long double delta=(long double)t-x;
        const double reference=double(D/(r*(D*D+delta*delta)));
        const double rel=std::abs(density/reference-1);
        const double err=std::abs(cdf(t)-u);
        worstPdf=std::max(worstPdf,rel);
        worstU=std::max(worstU,err);
        if(!(rel<2.e-5)) pdfErrors++;
        if(!(raw>=a && raw<=b)) crossings++;
        // A compact high-density cone can span less than one unit of
        // precision in a float distance. Bound the exact quantile from
        // both sides by an interval four representable values wide.
        float left=t,right=t;
        for(int k=0;k<2;k++) {
            left=std::nextafter(left,a);
            right=std::nextafter(right,b);
        }
        const double excess=std::max(cdf(left)-u,u-cdf(right));
        if(!(excess<=2.e-5)) {
            if(missed<4) std::printf("  case [%.6g,%.6g] tc %.7g D %.7g u %.7g -> %.9g recovery %.8g error %.7g\n",
                a,b,x,h,u,t,cdf(t),excess);
            missed++;
        }
        overflow=std::max(overflow,excess);
        if(last>right) nonmonotone++;
        last=t;
        total++;
    }
}
static void balance() {
    for(float scale:{1.e-37f,1.e-32f,1.e-21f,1.e-19f,1.e-8f,1.f,1.e8f,1.e18f,1.e20f,1.e30f,1.e37f,1.e38f}) {
        const float a=scale,b=3*scale,c=.125f*scale;
        assert(std::abs(misWeight(a,b)-.1)<2.e-7);
        assert(std::abs(misWeight3(a,b,c)-1/10.015625)<2.e-7);
        const float sum=misWeight3(a,b,c)+misWeight3(b,c,a)+misWeight3(c,a,b);
        assert(std::abs(sum-1.f)<3.e-7f);
    }
    assert(misWeight(0,0)==0.f && misWeight3(0,0,0)==0.f);
    assert(misWeight3(0,1.e-35f,0)==0.f && misWeight(1.e-35f,0)==1.f);
    assert(misWeight(INFINITY,1.f)==1.f && misWeight3(INFINITY,INFINITY,1.f)==.5f);
}

int main() {
    balance();
    for(float h:{0.f,.0001f,.0002f,.003f,.1f,1.f,12.f,3000.f})
        for(float x:{-5000.f,-32.f,-.02f,0.f,.0002f,.05f,.49f,1.f,1.5f,64.f,100.f,319.99f,320.f,4096.f})
            for(float b:{.00025f,.01f,.5f,1.f,3.f,16.f,320.f,1024.f}) {
                probe(0,b,x,h);
                probe(.35f*b,b,x,h);
            }
    std::printf("equiangular %d samples, out %d, non-monotone %d, quantile mismatches %d, pdf errors %d\n",
                total,crossings,nonmonotone,missed,pdfErrors);
    std::printf("max relative pdf %.9g max abs CDF %.9g excess %.9g\n",worstPdf,worstU,overflow);
    assert(!crossings && !nonmonotone && !missed && !pdfErrors);
    std::puts("PASS");
}
