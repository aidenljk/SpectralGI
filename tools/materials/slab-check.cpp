// Hold out the layer thicknesses, wavelengths and seeds. No external dependencies.
// Usage: slab-check [HG g] [photons per case] [threads]
#include "slab-reference.h"
#include "../../native/slab_grid.h"
#include "../../native/slab_radius.cuh"
#include <array>
#include <atomic>
#include <thread>

namespace {
using namespace slab_reference;
constexpr int jobs=98;
constexpr int bands[]{396,445,474,518,577,642,694};
constexpr double layers[]{1.125,1.75,2.5,4.5,6.5,9.,14.};
struct Error { double distance=0.,ks=0.; };
struct Case {
    unsigned m;
    double d;
    int nm;
    Error original,fitted;
};
std::array<Case,jobs> result;
std::atomic<int> next{0};

// Integrate the absolute CDF gap (1-Wasserstein distance). Use sample
// radii as breakpoints, independent of the bins used for fitting.
template<class Profile>
Error measure(const Exits& exit,Profile cdf) {
    Error e{};
    double x=0,a=0,gap=0;
    for(const auto& p:exit.samples) {
        const double y=cdf(float(p.radius));
        e.distance+=.5*(p.radius-x)*(std::abs(y-a)+std::abs(gap));
        x=p.radius;
        e.ks=std::max(e.ks,std::abs(y-a));
        a+=p.weight/exit.flux;
        gap=y-a;
        e.ks=std::max(e.ks,std::abs(gap));
    }
    e.distance+=.5*(SUPPORT-x)*std::abs(gap);
    return e;
}

void worker(int n,double g) {
    for(;;) {
        const int j=next.fetch_add(1);
        if(j>=jobs) return;
        auto& r=result[j];
        r.m=j<49?Ice:Packed; r.d=layers[(j/7)%7]/16.; r.nm=bands[j%7];
        Exits side[2];
        simulate(side,coefficients(r.m,float(r.nm)),r.d,n,g,0x73c1e071u+2029u*j);
        side[0].samples.insert(side[0].samples.end(),side[1].samples.begin(),side[1].samples.end());
        side[0].flux+=side[1].flux;
        side[0].sort();
        const auto scale=wavelengthScale(model(r.m).scale,float(r.nm));
        const auto fit=radiusFit(ice_grid::row(r.m==Packed,float(r.d)),float(r.nm));
        r.original=measure(side[0],[=](float x){return distribution(x,scale).cdf;});
        r.fitted=measure(side[0],[=](float x){return iceDistribution(x,fit).cdf;});
    }
}
} // namespace

int main(int argc,char** argv) {
    const double g=argc>1?std::atof(argv[1]):.79;
    const int n=argc>2?std::atoi(argv[2]):131072;
    const int threads=argc>3?std::atoi(argv[3]):1;
    if(!(g>=0 && g<.99) || n<4096 || threads<1 || threads>64) return 2;
    std::vector<std::thread> pool;
    for(int i=0;i<threads;i++) pool.emplace_back(worker,n,g);
    for(auto& t:pool) t.join();
    std::puts("material depth nm g oldW1_mm fitW1_mm oldKS fitKS");
    Error original,fitted,peak;
    for(auto& r:result) {
        std::printf("%u %.7g %d %.4f %.5f %.5f %.6f %.6f\n",r.m,r.d,r.nm,g,
                    1000*r.original.distance,1000*r.fitted.distance,r.original.ks,r.fitted.ks);
        original.distance+=r.original.distance; original.ks+=r.original.ks;
        fitted.distance+=r.fitted.distance; fitted.ks+=r.fitted.ks;
        peak.distance=std::max(peak.distance,r.fitted.distance); peak.ks=std::max(peak.ks,r.fitted.ks);
    }
    std::printf("g=%.4f n=%d cases=%d W1_mm %.5f -> %.5f (worst %.5f) KS %.6f -> %.6f (worst %.6f)\n",
                g,n,jobs,1000*original.distance/jobs,1000*fitted.distance/jobs,1000*peak.distance,
                original.ks/jobs,fitted.ks/jobs,peak.ks);
}
