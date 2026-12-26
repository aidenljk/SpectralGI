#include "../../native/live/first_collision.cuh"
#include "../../native/live/camera_distance.h"
#include <cmath>
#include <cstdio>
#include <stdexcept>

static void check(bool ok,const char *what) {
    if(!ok) throw std::runtime_error(what);
}

int main() {
    // An arbitrary stratified fog with optical depth F(t)=f*(t/L)^2.
    // Compare the two event densities and their first moments separately,
    // including absorption and cases in which a channel cannot scatter.
    constexpr int n=1<<17;
    double maxError=0.,maxZ=0.;
    int cases=0;
    const V pick=vec(.2f,.45f,.35f);
    unsigned rng=193855;
    for(const V sigma:{vec(0,0,0),vec(.0000009f,.000001f,.000002f),vec(.1f,.16f,.22f),
                       vec(.58f,.31f,.18f),vec(0,.15f,.18f)})
    for(float f:{0.f,.0003f,.35f,2.3f,12.f}) for(float L:{.13f,3.f,20.f}) {
        ++cases;
        const double rate[3]{sigma.x,sigma.y,sigma.z},prob[3]{pick.x,pick.y,pick.z};
        double expected[12]{},second[12]{},sum[12]{},sq[12]{},p=1.;
        for(int c=0;c<3;++c) p-=prob[c]*std::exp(-rate[c]*L-f);
        for(int c=0;c<3;++c) {
            const double r=rate[c]*L;
            constexpr int bins=8192;
            for(int i=0;i<bins;++i) {
                const double x=(i+.5)/bins, trans=std::exp(-(r+.06*L)*x-f*x*x)/bins;
                expected[c]+=r*trans;
                expected[3+c]+=2*f*x*trans;
                expected[6+c]+=x*r*trans;
                expected[9+c]+=2*f*x*x*trans;
                // A one-in-a-million event may never occur in the run.
                // Estimate its standard error from the proposal itself.
                double survival=0.,collision=0.;
                for(int k=0;k<3;++k) {
                    const double s=prob[k]*std::exp(-rate[k]*L*x);
                    survival+=s;
                    collision+=s*rate[k]*L;
                }
                const double numerator=p*std::exp(-(r+.06*L)*x);
                const double h=collision>0?r*trans*numerator*r/collision:0.;
                const double g=2*f*x*trans*numerator/survival;
                second[c]+=h;
                second[3+c]+=g;
                second[6+c]+=h*x*x;
                second[9+c]+=g*x*x;
            }
        }
        for(int i=0;i<n;++i) {
            const float a=random01(rng),b=random01(rng),u=random01(rng);
            auto q=firstCollision::conditional(pick,sigma,L,f,a,b);
            check(std::abs(q.probability-p)<2e-7 && q.distance>=0 && q.distance<=L,"event probability");
            if(!q.probability) continue;
            const double h=q.distance/L;
            const double g=f>0?std::sqrt(-std::log1p(-double(u)*q.fogChance)/f):1e8;
            const bool fog=g<h;
            const double t=fog?g:h;
            check(t<1. && t>=0.,"no collision in a conditional flight");
            double proposal=0.;
            for(int c=0;c<3;++c) proposal+=prob[c]*std::exp(-rate[c]*t*L)*(fog?1.:rate[c]);
            for(int c=0;c<3;++c) {
                const double e=q.probability*std::exp(-(rate[c]+.06)*t*L)*(fog?1.:rate[c])/proposal;
                int j=(fog?3:0)+c;
                sum[j]+=e; sq[j]+=e*e;
                sum[j+6]+=e*t; sq[j+6]+=e*e*t*t;
            }
        }
        for(int j=0;j<12;++j) {
            const double mu=sum[j]/n, delta=std::abs(mu-expected[j]);
            const double se=std::sqrt(std::max({0.,sq[j]/n-mu*mu,second[j]-expected[j]*expected[j]})/(n-1));
            maxError=std::max(maxError,delta);
            maxZ=std::max(maxZ,delta/(se+1.e-7));
            if(!(delta<6.*se+1.e-6)) {
                std::fprintf(stderr,"rate=%.6f f=%.4f L=%.2f j=%d estimate %.9g expected %.9g se %.3g\n",
                    rate[0],f,L,j,mu,expected[j],se);
                check(false,"conditional colour or event density");
            }
        }
    }

    double err=0;
    for(unsigned i=0;i<300000;++i) {
        const float d=random01(rng)*8.f, eta=.25f+.75f*random01(rng);
        const unsigned index=i%6, flags=randomWord(rng)&16383u;
        const float value=cameraDistance::apparent(d,eta,false);
        const unsigned bits=cameraDistance::pack(index,value)|flags;
        check(cameraDistance::branch(bits)==index && (bits&16383u)==flags,"start flags");
        check(cameraDistance::apparent(d,eta,true)==0.f,"mirror plate");
        err=std::max(err,std::abs(double(cameraDistance::glass(bits))-d*eta));
    }
    check(err<=.000245,"glass length quantization");
    std::printf("%d flights x %d, max absolute %.7g z %.4g, 300k glass lengths max %.6g m\n",cases,n,maxError,maxZ,err);
}
