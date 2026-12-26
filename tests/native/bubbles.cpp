// The inverse and the spectral PDFs operate on rounded float knots.
// Integrate them independently, including the unresolved forward cone.
#include "../../native/optics.cuh"
static Params params{};
#include "../../native/scene.cuh"
#include "../../native/transport/bubbles.cuh"
#include <cassert>
#include <cstdio>

namespace {
double cumulative(double q) {
    using namespace bubble;
    int i=0,j=count-1;
    while(j-i>1) {
        const int k=(i+j)/2;
        if(q>knots[k].q) i=k;
        else j=k;
    }
    const auto& a=knots[i];
    const auto& b=knots[j];
    const double t=(q-a.q)/(double(b.q)-a.q);
    const double p=(1.-t)*a.proposal+t*b.proposal;
    return a.cdf+(b.cdf-a.cdf)*t*(a.proposal+p)/(double(a.proposal)+b.proposal);
}
}
int main() {
    using namespace bubble;
    const double sphere=4.*acos(-1.);
    assert(knots[0].q==0 && knots[0].cdf==0);
    assert(knots[count-1].q==1 && knots[count-1].cdf==1);
    double maxRatio=0.,norm=0.,moment=0.,roundTrip=0.;
    for(int nm=350;nm<=830;nm+=5) {
        double mass=0.,avg=0.,proposal=0.;
        for(int i=0;i+1<count;i++) {
            const double a=knots[i].q,b=knots[i+1].q;
            assert(a<b && knots[i].cdf<knots[i+1].cdf);
            for(double x:{.5-sqrt(1./12.),.5+sqrt(1./12.)}) {
                const float q=float(a+x*(b-a));
                const Phase f=locate(q);
                assert(f.i==i);
                const double v=f.value(float(nm)),p=f.pdf();
                assert(std::isfinite(v+p) && v>0. && p>0.);
                const double weight=.5*sphere*(b-a);
                mass+=weight*v;
                proposal+=weight*p;
                avg+=weight*v*(1.-2.*q);
                maxRatio=fmax(maxRatio,v/p);
            }
        }
        norm=fmax(norm,fmax(fabs(mass-1.),fabs(proposal-1.)));
        moment=fmax(moment,fabs(avg-cosine(float(nm))));
        assert(avg>.83 && avg<.86);
    }
    float prev=-1.f;
    constexpr int N=1<<21;
    for(int i=0;i<=N;i++) {
        const float u=float(i)/N,q=quantile(u);
        assert(q>=prev && q>=0 && q<=1);
        prev=q;
        roundTrip=fmax(roundTrip,fabs(cumulative(q)-u));
    }
    // At this wavelength refraction through the density contrast raises
    // the phase around the critical angle. Also test true chord distance
    // where dot(in,out) alone would classify a pair of rays as parallel.
    const auto at=[](float deg) {
        const float s=sinf(PI*deg/360.f);
        return locate(s*s).value(550.f);
    };
    assert(at(77)>at(70)*1.15f && at(77)>at(90)*6.f);
    assert(at(0)>50000.f && at(.1f)<.3f*at(0));
    const V d=vec(0.f,0.f,1.f),w=vec(.0002f,0.f,1.f);
    assert(dot3(d,w)==1.f && phase(d,w).value(550.f)<.99f*phase(d,d).value(550.f));
    double mean=0.,mass=0.;
    unsigned seed=17;
    for(int i=0;i<N;i++) {
        const V out=sample(d,seed);
        const auto a=phase(d,out);
        const double weight=a.value(410.f)/a.pdf();
        assert(a.pdf()==phase(-out,-d).pdf());
        mean+=weight*dot3(d,out)/N;
        mass+=weight/N;
    }
    std::printf("norm %.3g mean error %.3g CDF %.3g envelope %.6f sampled %.6f %.6f\n",
                norm,moment,roundTrip,maxRatio,mass,mean);
    assert(fabs(mean-cosine(410.f))<.001 && fabs(mass-1.)<.001);
    assert(norm<3.e-7 && moment<3.e-7 && roundTrip<3.e-7 && maxRatio<1.26);
}
