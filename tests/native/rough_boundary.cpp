#include "../../native/rough_boundary.cuh"
#include <array>
#include <cassert>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <algorithm>

namespace {
struct Energy { double reflected=0,transmitted=0; };
constexpr double pi=3.141592653589793;
double lambda(double cosine,double a) {
    return .5*(std::sqrt(1+a*a*std::max(0.,1-cosine*cosine)/(cosine*cosine))-1);
}
// Integrate projected GGX area directly. A reflected ray sees the
// same height quantile as the incident ray. A transmitted ray sees
// the opposite quantile, giving an integral of the beta function.
Energy orderOne(double mu,double a,double n,double m,int N=768,int P=512) {
    Energy out;
    double la=lambda(mu,a),sinI=std::sqrt(1-mu*mu);
    const double gamma=std::lgamma(la+1.);
    for(int i=0;i<N;i++) {
        // Cancel the 1/cos(theta_m) pole in projected area at grazing facets.
        const double u=(i+.5)/N,t=1.-u*u;
        const double ct=std::sqrt((1-t)/(1-t+a*a*t)),st=std::sqrt(1-ct*ct);
        for(int j=0;j<P;j++) {
            const double c=ct*mu-st*sinI*std::cos(2*pi*(j+.5)/P);
            if(c<=0.) continue;
            const double eta=n/m, r=1.-eta*eta*(1.-c*c);
            const double f=2*u*c/(mu*ct*N*P);
            double F=1.;
            if(r>0.) {
                const double k=std::sqrt(r),rs=(n*c-m*k)/(n*c+m*k),rp=(m*c-n*k)/(m*c+n*k);
                F=.5*(rs*rs+rp*rp);
                const double w=eta*mu+(k-eta*c)*ct;
                if(w>0.) {
                    const double lb=lambda(w,a);
                    out.transmitted+=f*(1-F)*std::exp(gamma+std::lgamma(lb+1.)-std::lgamma(la+lb+2.));
                }
            }
            const double z=2*c*ct-mu;
            if(z>0.) out.reflected+=f*F/(1+la+lambda(z,a));
        }
    }
    return out;
}

int maxOrder=0;
long long trials=0;
double maxError=0.,maxLoss=0.,quadError=0.;
constexpr int BINS=5;
struct Scores {
    double exit[2][BINS][BINS]{};
    double R=0,T=0,firstR=0,firstT=0;
};
Scores measure(float mu,float a,float ni,float nt,unsigned seed,int count) {
    Scores scores;
    trials+=count;
    for(int i=0;i<count;++i) {
        float c=mu>0.f?mu:std::sqrt(random01(seed));
        c=std::max(c,1.e-7f);
        const auto v=rough::sample(vec(std::sqrt(1.f-c*c),0,-c),vec(0,0,1),a,ni,nt,hash32(seed+i));
        maxOrder=std::max(maxOrder,v.order);
        if(v.weight==0) continue;
        assert(std::abs(dot3(v.dir,v.dir)-1)<1.e-5f);
        assert((v.dir.z<0)==v.transmitted);
        assert(std::isfinite(v.weight) && v.weight>=0.f);
        const float eta=v.transmitted?ni/nt:1.f;
        assert(std::abs(v.eta2-eta*eta)<1.e-5f);
        const int u=std::min(BINS-1,int(c*c*BINS));
        const int j=std::min(BINS-1,int(v.dir.z*v.dir.z*BINS));
        double w=double(v.weight)/count;
        scores.exit[v.transmitted][u][j]+=w;
        (v.transmitted?scores.T:scores.R)+=w;
        if(v.order==1) (v.transmitted?scores.firstT:scores.firstR)+=w;
    }
    maxLoss=std::max(maxLoss,std::abs(scores.R+scores.T-1));
    return scores;
}
} // namespace

int main() {
    unsigned seed=94091;
    for(float mu:{.15f,.65f,1.f}) for(float a:{.15f,.47f,.97f}) for(int side=0;side<2;side++) {
        const float ni=side?1.52f:1.f,nt=side?1.f:1.52f;
        auto q=orderOne(mu,a,ni,nt);
        auto prior=orderOne(mu,a,ni,nt,384,256);
        quadError=std::max({quadError,std::abs(q.reflected-prior.reflected),std::abs(q.transmitted-prior.transmitted)});
        auto p=measure(mu,a,ni,nt,seed+=533437,524288);
        const double e=std::max(std::abs(p.firstR-q.reflected),std::abs(p.firstT-q.transmitted));
        maxError=std::max(maxError,e);
        std::printf("%.2f %.2f side %d single %.6f %.6f vs %.6f %.6f all %.6f %.6f\n",
                    mu,a,side,p.firstR,p.firstT,q.reflected,q.transmitted,p.R,p.T);
        if(a>.9f) assert(p.R+p.T-p.firstT-p.firstR>.1);
    }
    constexpr int n=1048576;
    double worst=0.,balance=0.;
    for(float a:{.05f,.38f,.95f}) for(float k:{1.31f,1.52f}) {
        // A cosine-weighted constant-radiance bath on both sides.
        // Reciprocal transmission preserves etendue, n^2 dA cos dOmega.
        auto x=measure(0,a,1,k,seed+=913, n);
        auto y=measure(0,a,k,1,seed+=913, n);
        for(int i=0;i<BINS;i++) for(int j=0;j<BINS;j++) {
            for(const auto& z:{x,y}) worst=std::max(worst,std::abs(z.exit[0][i][j]-z.exit[0][j][i]));
            worst=std::max(worst,std::abs(x.exit[1][i][j]-k*k*y.exit[1][j][i]));
        }
        balance=std::max(balance,std::abs(x.T-k*k*y.T));
        std::printf("rough %.3f IOR %.2f T forward %.7f reverse %.7f adjusted %.7f\n",a,k,x.T,y.T,k*k*y.T);
    }
    // Very small slope widths, nearly matched media, grazing paths,
    // steep TIR and the programmable index endpoints.
    for(float mu:{1.e-6f,.005f,.9f,1.f}) for(float a:{1.e-5f,.011f,.73f,1.f})
        for(float k:{1.00001f,1.31f,4.f}) for(int side=0;side<2;side++)
            measure(mu,a,side?k:1.f,side?1.f:k,seed+=65821,65536);
    const auto c=rough::sample(vec(0,0,-1),vec(0,0,1),.85f,1.5f,1.5f,22);
    assert(c.order==0 && c.transmitted && c.dir.z==-1.f && c.eta2==1.f && c.weight==1.f);
    std::printf("trials %lld max order %d order one %.8f energy %.8f reciprocity %.8f imbalance %.8f\n",
                trials,maxOrder,maxError,maxLoss,worst,balance);
    std::printf("quadrature convergence %.8f\n",quadError);
    assert(quadError<.00025 && maxError<.005 && maxLoss<.0005 && worst<.0025 && balance<.004);
    std::puts("PASS rough boundary");
}
