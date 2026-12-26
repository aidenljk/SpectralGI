// Independent integration of two overlapping air clouds in liquid,
// with wavelength-dependent competing scattering and absorption.
#include "../../native/optics.cuh"
#include "../../native/spectrum.cuh"
#include "../../native/graphics_eval.cuh"
static Params params{};
#include "../../native/scene.cuh"
#include "../../native/offline.cuh"
#include "../../native/live/fog.cuh"
#include <cassert>
#include <cstdio>

namespace {
double rho(double s) {
    auto kernel=[](double x) { const double h=std::max(0.,1.-x*x); return h*h; };
    return .9*kernel(s-1.)+.6*kernel(2.*(s-1.4));
}
constexpr unsigned water=3;
const V o=vec(0,0,0),d=vec(1,0,0);

// Reference for BubbleLightingTest. The camera lies on a unit cloud.
// Integrate the clipped chord analytically in double precision from
// its entry point. At a collision reverse the exit segment so the same
// primitive applies from the other end. Integrate through the actual
// rectangular film, independently of the flight and phase samplers.
void bubbleDome() {
    constexpr double s=1.8;
    auto depth=[](double length,double mu) {
        return s*length*length*length*(4*mu*mu/3.-mu*length+length*length/5.);
    };
    constexpr double node[]={.3399810435848563,.8611363115940526};
    constexpr double weight[]={.6521451548625461,.3478548451374539};
    constexpr int T=48,A=12;
    double direct=0.,one[bubble::wavelengths]{};
    for(int x=0;x<2;x++) for(int y=0;y<2;y++) {
        const double a=node[x]*.1*4/3, b=node[y]*.1, w=weight[x]*weight[y];
        const double mu=1./sqrt(1+a*a+b*b), impact=sqrt(1-mu*mu);
        direct+=w*exp(-depth(2*mu,mu));
        for(int j=1;j<T;j++) {
            const double t=j*(2*mu/T), h=t*(2*mu-t);
            const double flight=w*(2*mu/T)*(j%2?4:2)/3.*s*h*h*exp(-depth(t,mu));
            for(int i=0;i+1<bubble::count;i++) {
                const auto& left=bubble::knots[i];
                const auto& right=bubble::knots[i+1];
                const double dq=double(right.q)-left.q;
                for(double u:{.2113248654051871,.7886751345948129}) {
                    const double q=left.q+u*dq;
                    double sum=0.;
                    for(int l=0;l<A;++l) {
                        const double proj=(t-mu)*(1-2*q)+2*impact*sqrt(q*(1-q))*cos((2*l+1)*3.141592653589793/A);
                        const double root=sqrt(proj*proj+h);
                        sum+=exp(-depth(root-proj,root));
                    }
                    const double factor=flight*dq*.5*sum/A;
                    for(int k=0;k<bubble::wavelengths;k++)
                        one[k]+=factor*((1-u)*left.density[k]+u*right.density[k]);
                }
            }
        }
    }
    const double green=direct+one[5];
    std::printf("dome zero %.8f, zero or one 350/550/830 nm %.8f %.8f %.8f\n",
                direct,direct+one[0],green,direct+one[bubble::wavelengths-1]);
    assert(std::abs(green-.47025)<.0001);
    for(double v:one) assert(std::abs(direct+v-green)<.0015);
}
}

int main() {
    bubbleDome();
    OfflineParams off{};
    off.volumes=1;
    off.sceneRadius=2.5f;
    params.offline=&off;
    params.camera[C_FEATURES]=NATURAL_WATER;
    // The large last kernel lies outside the open-water boundary.
    const MistNode clouds[]={{1,0,0,.9f,1,1,1,0},{1.4f,0,0,.6f,2,3,4,0},{4,0,0,10,1,1,1,0}};
    params.waves.bubbles={clouds,3};
    const MistNode air{1,0,0,3,1,1,1,0};
    params.waves.mist={&air,1};
    Wavelengths w{};
    SP source;
    MediumSpec ms{};
    for(int k=0;k<NW;k++) {
        w.pdf[k]=1.f;
        w.l[k]=410.f+85.f*k;
        source.v[k]=float(k+1);
        ms.sigmaS.v[k]=.048f+.14f*k;
        ms.sigmaA.v[k]=.08f+.07f*k;
    }
    constexpr int bins=8192;
    const double dt=off.sceneRadius/bins;
    double expect[3]={},weighted[3][NW]={},tau=0.,densityError=0.;
    for(int i=0;i<bins;i++) {
        const double x=(i+.5)*dt,h=rho(x),half=tau+h*dt*.5;
        const auto pdf=flightPdf(ms,water,o,d,false,0,source,w,float(x));
        const double point=mist::density(params.waves.bubbles,vec(float(x),0,0));
        double pg=0.,pw=0.;
        for(int k=0;k<NW;k++) {
            const double a=ms.sigmaA.v[k],s=ms.sigmaS.v[k];
            const double p=exp(-s*x-half)*source.v[k];
            const double norm=2./(NW*(NW+1));
            pg+=p*norm*h;
            pw+=p*norm*s;
            weighted[1][k]+=dt*p*exp(-a*x)*s;
            weighted[2][k]+=dt*p*exp(-a*x)*h;
        }
        expect[1]+=dt*pw;
        expect[2]+=dt*pg;
        assert(pdf.rhoLayer==0 && pdf.layer==0);
        densityError=fmax(densityError,fmax(fabs(pdf.medium-pw),fabs(pdf.local-pg)));
        densityError=fmax(densityError,fmax(fabs(pdf.rhoLocal-h),fabs(point-h)));
        tau+=h*dt;
    }
    expect[0]=1.-expect[1]-expect[2];
    for(int k=0;k<NW;k++) {
        const double t=(ms.sigmaS.v[k]+ms.sigmaA.v[k])*off.sceneRadius;
        weighted[0][k]=source.v[k]*exp(-tau-t);
    }
    constexpr int trials=1<<20;
    unsigned counts[3]={},seed=2834;
    SeedRng rng{seed};
    double actual[3][NW]={};
    for(int i=0;i<trials;i++) {
        auto beta=source;
        const auto e=freeFlight(ms,water,o,d,false,0,beta,w,rng);
        const int index=e.local?2:e.medium?1:0;
        assert(!e.fog && (!e.medium || (e.t>=0 && e.t<off.sceneRadius)));
        counts[index]++;
        for(int k=0;k<NW;k++) actual[index][k]+=double(beta.v[k])/trials;
    }
    double error=0.;
    for(int i=0;i<3;i++) {
        std::printf("kind %d observed %.6f model %.6f\n",i,double(counts[i])/trials,expect[i]);
        assert(fabs(double(counts[i])/trials-expect[i])<.0025);
        for(int k=0;k<NW;k++) error=fmax(error,fabs(actual[i][k]-weighted[i][k])/source.v[k]);
    }
    const SP waterT=segmentTransmittance(sp(1.f),water,o,d,1.e30f,true,w);
    const SP airT=segmentTransmittance(sp(1.f),0u,o,d,2.f,false,w);
    const V rgb=liveFog::shadow(water,o,d,2.5f,true);
    const V bare=mediumTransmittance(water,2.5f);
    params.waves.bubbles={};
    const SP reference=segmentTransmittance(sp(1.f),water,o,d,1.e30f,true,w);
    for(int k=0;k<NW;k++) {
        assert(fabs(waterT.v[k]/reference.v[k]-exp(-tau))<2.e-6);
        assert(fabs(airT.v[k]-exp(-3.2))<2.e-6);
    }
    assert(fabs(rgb.x/bare.x-exp(-tau))<2.e-6 && fabs(rgb.z/bare.z-exp(-tau))<2.e-6);
    std::printf("joint density %.3g packet energy %.3g depth %.6g\n",densityError,error,tau);
    assert(densityError<2.e-6 && error<.003 && fabs(tau-1.28)<1.e-6);
    std::puts("PASS submerged cloud competition, mixture weights and spectral and RGB shadows");
}
