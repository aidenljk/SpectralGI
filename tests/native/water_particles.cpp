// Numeric audit independent of the generated table and the device's inversion.
#include "../../native/optics.cuh"
static Params params{};
#include "../../native/scene.cuh"
#include "../../native/transport/aquatic.cuh"
#include <cassert>
#include <cstdio>

static double cumulative(double q) {
    if (q==0) return 0;
    const double d=400./3.,nu=(3.-3.5835)/2.,x=d*q,v=pow(x,nu);
    const double lead=fabs(x-1.)<1.e-10?1.+nu*(1.-q):(1.-x*v-q*(1.-v))/((1.-x)*v);
    return lead+.5*(pow(d,-nu)-1.)/(d-1.)*q*(1.-q)*(1.-2.*q);
}
static double density(double q) {
    const double d=400./3.,nu=(3.-3.5835)/2.,x=d*q,v=pow(x,nu),mu=1.-2.*q;
    return (nu*(1.-x)-(1.-v)+(x*(1.-v)-nu*(1.-x))/q)/((1.-x)*(1.-x)*v)
        +(pow(d,-nu)-1.)/(4.*(d-1.))*(3.*mu*mu-1.);
}
int main() {
    using namespace aquatic;
    const double sphere=4.*acos(-1.);
    double mass=0.,mean=0.,back=0.,peak=0.,inversion=0.;
    float last=-1.f;
    constexpr int S=4096;
    for(int i=0;i<Bins;++i) {
        const double a=curve[i].q,b=curve[i+1].q;
        for(int j=0;j<S;j++) {
            const double q=a+(j+.5)*(b-a)/S;
            const double p=sphere*particleDensity(float(q));
            assert(std::isfinite(p) && p>0.);
            const double dp=p*(b-a)/S;
            mass+=dp; mean+=dp*(1.-2.*q);
            if(q>.5) back+=dp;
            if(i && fabs(q*400./3.-1.)>1.e-4) peak=fmax(peak,fabs(p/density(q)-1.));
        }
    }
    constexpr int N=1<<21;
    for(int i=0;i<=N;i++) {
        const float u=float(i)/N,q=particleQuantile(u);
        assert(std::isfinite(q)&&q>=last&&q>=0.f&&q<=1.f);
        last=q;
        if(q>=curve[1].q) inversion=fmax(inversion,fabs(cumulative(q)-u));
    }
    printf("mass %.10f back %.10f cosine %.10f density max rel %.8g inversion max %.8g\n",
        mass,back,mean,peak,inversion);
    fflush(stdout);
    assert(fabs(mass-1.)<2.e-6 && fabs(back-.0183126758)<2.e-6 && fabs(mean-.92996306)<2.e-6);
    assert(peak<.0002 && inversion<2.e-6);
    assert(fabs(clear(400).absorption-.00663)<1.e-7 && fabs(clear(550).scattering-.0014)<1.e-7);
    assert(fabs(clear(705).absorption-.704)<1.e-6 && fabs(clear(742.5f).absorption-2.8115)<1.e-6);
    const V d=unit(vec(.45f,-.29f,.91f));
    unsigned seed=4143;
    for(float loading:{0.f,.012f,.28f}) {
        const float u=fraction(loading,550.f);
        double back=0.,mean=0.,norm=0.,first=0.;
        for(int i=0;i<N;i++) {
            const V v=sample(d,u,seed);
            const float mu=dot3(d,v);
            assert(fabs(dot3(v,v)-1.)<2.e-6f);
            const auto f=lobes(d,v),r=lobes(-v,-d);
            assert(f.value(u)==r.value(u) && f.value(u)>0.f);
            const double weight=f.value(fraction(loading,412.f))/f.value(u);
            norm+=weight; mean+=weight*mu;
            back+=weight*(mu<0);
            first+=weight*(.25*dot3(d-v,d-v)<curve[1].q);
        }
        const float m=fraction(loading,412.f);
        const double expected=.5*m+(1.-m)*.0183126758;
        printf("particles %.3g 412nm/550nm mass %.7f back %.7f (%.7f) cosine %.7f forward %.7f\n",
                loading,norm/N,back/N,expected,mean/N,first/N);
        assert(fabs(norm/N-1.)<.003);
        assert(fabs(mean/N-averageCosine(loading,412.f))<.002);
        assert(fabs(back/N-expected)<.002);
        assert(fabs(first/N-(1.-m)*curve[1].u)<.001);
    }
    puts("PASS molecular and particulate scattering");
}
