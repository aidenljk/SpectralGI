// The resampling correction must work even when a material program
// emits light on a candidate that the cheap score says is black.
#include "../../native/optics.cuh"
#include "../../native/resampling.cuh"
#include <cassert>
#include <cmath>
#include <cstdio>
#include <limits>

static void finiteSet(int mode) {
    constexpr int K=8,N=1<<20;
    constexpr float floor=.125f;
    float scores[K]={1.f,2.f,5.f,0.f,10.f,0.f,0.f,0.f};
    if(mode==1) for(float& w:scores) w=0.f;
    if(mode==2) {
        scores[0]=std::numeric_limits<float>::quiet_NaN();
        scores[1]=-1.f;
        scores[2]=std::numeric_limits<float>::infinity();
        scores[4]=4.e-29f;
    }
    if(mode==3) for(float& w:scores) w=1.f;
    unsigned seed=9812;
    int bins[K]{};
    double moments[K]{},mean=0.,sq=0.;
    for(int a=0;a<N;++a) {
        auto r=resampling::begin(K,floor,seed);
        int j=-1;
        for(int i=0;i<K;++i)
            if(resampling::accept(r,scores[i],i,random01(seed))) j=i;
        assert(j>=0 && j<K);
        const float weight=resampling::correction(r,K,floor);
        assert(weight>0.f && weight<=1.f/floor);
        ++bins[j];
        moments[j]+=weight;
        // Positive and negative channels can arise in film space.
        const double v=weight*(j%2?-1:1)*(j+1);
        mean+=v/N;
        sq+=v*v/N;
    }
    double err=0.;
    for(int j=0;j<K;++j) {
        double p=1./K;
        if(mode==0) p=floor/K+(1.-floor)*scores[j]/18.;
        if(mode==2) p=floor/K+(j==4?1.-floor:0.);
        const double se=std::sqrt(N*p*(1.-p));
        assert(std::abs(bins[j]-p*N)<6*se);
        err=std::max(err,std::abs(moments[j]*K/N-1.));
    }
    std::printf("set %d mean %.7f max mass error %.7f\n",mode,mean,err);
    assert(std::abs(mean+.5)<6*std::sqrt((sq-mean*mean)/N));
    assert(err<.04);
}
static void shifted() {
    constexpr int K=16,N=1<<18;
    constexpr float floor=.0625f;
    unsigned seed=908342;
    double a=0.,b=0.,s=0.,t=0.,mom=0.;
    for(int i=0;i<N;++i) {
        auto r=resampling::begin(K,floor,seed);
        const unsigned shift=unsigned(random01(seed)*16777216.f);
        unsigned mask=0;
        double x=0.,f=0.,base=0.;
        for(int j=0;j<K;++j) {
            const float u=resampling::stratum(shift,j,K);
            assert(u>=0.f && u<1.f);
            mask|=1u<<int(u*K);
            const float score=u*u*u*u;
            if(!j) base=score;
            if(resampling::accept(r,score,j,random01(seed))) {
                x=u;
                f=score;
            }
        }
        assert(mask==65535);
        const double weight=resampling::correction(r,K,floor);
        f*=weight;
        a+=base/N; b+=f/N; s+=base*base/N; t+=f*f/N;
        mom+=x*weight/N;
    }
    const double ratio=(t-b*b)/(s-a*a);
    std::printf("direct %.7f selected %.7f first moment %.7f variance ratio %.7f\n",a,b,mom,ratio);
    assert(std::abs(b-.2)<.001 && std::abs(mom-.5)<.006 && ratio<.15);
    // Last ticket followed by wraparound.
    assert(resampling::stratum(16777215,0,K)<1.f);
    assert(resampling::stratum(16777215-(1<<20)+1,1,K)==0.f);
}

int main() {
    for(int mode=0;mode<4;++mode) finiteSet(mode);
    shifted();
    std::puts("PASS finite-set weights, support and cyclic stratification");
}
