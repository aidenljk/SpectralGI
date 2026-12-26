// Validation of azimuthal moments, C++17. Photons per case, HG g, seed.
// This compares the angular law at measured radii, zeniths and sides.
// slab-radius.cpp and slab-walk.cpp evaluate the radial and side models.
#include "slab-reference.h"
#include "../../native/slab.cuh"
#include <array>
#include <atomic>
#include <thread>

namespace {
using namespace diffusion;
struct Case { unsigned profile; float wavelength,depth,sine; };
struct Sums {
    double mass{},initial[3]{},estimate[3]{};
};
struct Result { Sums exits[2]; };
Result measure(Case s,int samples,double g,unsigned seed) {
    const auto c=coefficients(s.profile,s.wavelength);
    const double gamma=c.attenuation,scatter=c.scattering;
    const double k=gamma*gamma/(std::hypot(gamma,scatter)+scatter);
    const double ka=k*.5,ks=(2*(k+2*scatter)/3-ka)/(1-g);
    const float row=ice_grid::row(s.profile==Packed,s.depth);
    const auto fit=radiusFit(row,s.wavelength);
    const float mean=partition(s.profile,s.depth,c);
    slab_reference::Walker ray{std::mt19937(seed)};
    Result result;
    for(int j=0;j<samples;j++) {
        ray.incident(s.depth,ka+ks,ks/(ka+ks),g,s.sine,[&](double r,double weight) {
            const double horizontal=std::hypot(ray.dx,ray.dy);
            if(r>SUPPORT || r==0 || horizontal==0) return;
            const double exitSine=std::min(1.,horizontal*slab_reference::index);
            const bool far=ray.dz>0;
            auto& out=result.exits[far];
            out.mass+=weight;
            out.initial[0]+=weight*ray.x/r;
            out.initial[1]+=weight*(ray.x*ray.dx+ray.y*ray.dy)/(horizontal*r);
            out.initial[2]+=weight*ray.dx/horizontal;

            const float t=farProbability(c,s.depth,mean,iceDistribution(float(r),fit).cdf);
            // P(broad | exit side). This form also works at zero mass.
            const double p=(far?.25:.0625)/(.25+.75*t);
            const double a=iceDirection::memory(row,float(r),iceDirection::Broad);
            const double b=iceDirection::memory(row,float(r),iceDirection::Forward);
            const double first=p*a+(1-p)*b,second=p*a*a+(1-p)*b*b;
            out.estimate[0]+=weight*.5*first*s.sine;
            out.estimate[1]+=weight*.5*first*exitSine;
            out.estimate[2]+=weight*.125*second*s.sine*exitSine;
        });
    }
    return result;
}
}

int main(int argc,char** argv) {
    const int samples=argc>1?std::atoi(argv[1]):49152;
    const double g=argc>2?std::atof(argv[2]):.78;
    const unsigned seed=argc>3?unsigned(std::atoi(argv[3])):80455u;
    if(samples<1024 || !(g>=0. && g<1.)) return 2;
    std::vector<Case> cases;
    for(float nm:{423.f,573.f,672.f}) for(unsigned kind:{3u,4u})
        for(float depth:{.078125f,.105f,.21f,.42f,.84f,1.68f})
            for(float u:{0.f,.33f,.62f,.85f,.974f}) cases.push_back({kind,nm,depth,u});
    std::vector<Result> results(cases.size());
    std::atomic<size_t> next{0};
    auto run=[&] {
        for(auto i=next++;i<cases.size();i=next++)
            results[i]=measure(cases[i],samples,g,seed+unsigned(i)*10357u);
    };
    std::array<std::thread,3> helpers;
    for(auto& t:helpers) t=std::thread(run);
    run();
    for(auto& t:helpers) t.join();
    std::printf("Flux-weighted angular errors, g=%.4f N=%d cases=%d seed=%u\n",g,samples,int(cases.size()),seed);
    for(int group=0;group<4;++group) {
        double flux=0,error[3][2]{};
        int n=0;
        for(size_t i=0;i<cases.size();++i) for(int far:{0,1}) {
            if((group==1 && far) || (group==2 && !far) ||
               (group==3 && (!far || cases[i].depth<=.5f))) continue;
            const auto& s=results[i].exits[far];
            if(s.mass<100.) continue;
            flux+=s.mass;
            ++n;
            for(int j=0;j<3;++j) {
                error[j][0]+=std::abs(s.initial[j]);
                error[j][1]+=std::abs(s.estimate[j]-s.initial[j]);
            }
        }
        if(!(flux>0)) return 3;
        const char* title[]={"All","Near","Far","Far over 0.5 m"};
        std::printf("%-15s n=%3d",title[group],n);
        for(auto& e:error) std::printf(" %.6f -> %.6f",e[0]/flux,e[1]/flux);
        std::puts("");
    }
}
