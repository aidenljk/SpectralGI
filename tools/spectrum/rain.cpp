// Offline angular scattering tables for unresolved, approximately
// spherical rain. Usage and normalisation in tools/spectrum/README.md.
#include "mie.h"
#include "../../native/rainfall.h"
#include <array>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <thread>

namespace {
constexpr int ANGLES=641, SAMPLES=20, MARGIN=64, VECTOR=16;
constexpr int STEPS=(ANGLES-1)*SAMPLES+2*MARGIN;
constexpr double FIRST=12.,STEP=.1, RAD=mie::pi/180., BEAM=1.105e-5;
constexpr int RATES=3;
constexpr double RATE[RATES]={.6,4.,24.};
using Row=std::array<double,ANGLES>;

// Integrate over the intersection of a ring of fixed scattering angle
// and the uniform disc used by dome.cuh. The narrowest fringes in the
// point-source solution disappear once the solar disc is resolved.
struct Filter {
    std::array<double,STEPS> mu{};
    std::array<std::array<double,2*MARGIN>,ANGLES> weights{};
    Filter() {
        for(int i=0;i<STEPS;++i) mu[i]=-std::cos((FIRST+(i-MARGIN)*STEP/SAMPLES)*RAD);
        for(int j=0;j<ANGLES;++j) {
            const double a=(FIRST+j*STEP)*RAD;
            double sum=0.;
            auto& row=weights[j];
            for(int k=0;k<2*MARGIN;++k) {
                const double b=a+(k-MARGIN)*STEP*RAD/SAMPLES;
                const double q=(1.-BEAM-std::cos(a)*std::cos(b))/(std::sin(a)*std::sin(b));
                row[k]=std::sin(b)*std::acos(std::clamp(q,-1.,1.));
                sum+=row[k];
            }
            for(double& t:row) t/=sum;
        }
    }
    Row resolve(const std::vector<double>& p) const {
        Row out{};
        for(int j=0;j<ANGLES;++j)
            for(int k=0;k<2*MARGIN;++k) out[j]+=weights[j][k]*p[j*SAMPLES+k];
        return out;
    }
};
using Sample=std::array<Row,RATES>;

Sample integrate(const Filter& filter,double nm,int strata) {
    const double eta=mie::index(nm);
    const double limit=sgi::rainfall::edges[0];
    std::array<sgi::rainfall::Distribution,RATES> dist{
        sgi::rainfall::Distribution(RATE[0]),sgi::rainfall::Distribution(RATE[1]),
        sgi::rainfall::Distribution(RATE[2])};
    std::array<std::vector<double>,RATES> profile;
    for(auto& p:profile) p.resize(STEPS);
    std::vector<double> p(STEPS);
    // Vary the spacing smoothly across diameters. Uniform diameter
    // steps alias phase terms that are periodic in the size parameter.
    auto edge=[&](double i) {
        const double t=i/strata;
        return limit*t*(.58+.42*t);
    };
    for(int i=0;i<strata;++i) {
        const double lo=edge(i),hi=edge(i+1),diameter=.5*(lo+hi);
        mie::Sphere sphere(mie::pi*diameter*1.e6/nm,eta);
        for(int j=0;j<STEPS;j+=VECTOR) sphere.evaluate<VECTOR>(filter.mu.data()+j,p.data()+j);
        for(int r=0;r<RATES;++r) {
            auto& d=dist[r];
            const double a=d.areaAbove(lo)-d.areaAbove(hi);
            const double weight=a/(d.areaAbove(0.)-d.areaAbove(limit));
            for(int k=0;k<STEPS;++k) profile[r][k]+=weight*p[k];
        }
    }
    Sample s{};
    for(int r=0;r<RATES;++r) s[r]=filter.resolve(profile[r]);
    return s;
}
} // namespace

int main(int argc,char** argv) {
    if(argc<2 || argc>7) {
        std::fputs("rain output.f64 [threads [diameters [first-nm [step-nm [count]]]]]\n",stderr);
        return 1;
    }
    const int jobs=argc>2?std::atoi(argv[2]):4;
    const int strata=argc>3?std::atoi(argv[3]):1024;
    const double first=argc>4?std::atof(argv[4]):360.;
    const double step=argc>5?std::atof(argv[5]):5.;
    const int count=argc>6?std::atoi(argv[6]):95;
    if(jobs<1 || jobs>256 || strata<1 || count<1 || step<=0 || first<360. || first+step*(count-1)>830.) return 1;
    auto start=std::chrono::steady_clock::now();
    const Filter filter;
    std::vector<Sample> table(count);
    std::atomic<int> counter{0};
    std::vector<std::thread> workers;
    for(int i=0;i<std::min(count,jobs);++i) workers.emplace_back([&] {
        for(int j=counter++;j<count;j=counter++) {
            const double nm=first+j*step;
            table[j]=integrate(filter,nm,strata);
            std::printf("wavelength %.2f nm complete\n",nm);
            std::fflush(stdout);
        }
    });
    for(auto& thread:workers) thread.join();
    std::ofstream out(argv[1],std::ios::binary);
    for(auto& sample:table) for(auto& row:sample)
        out.write(reinterpret_cast<const char*>(row.data()),row.size()*sizeof(double));
    out.close();
    std::printf("%.3f seconds\n",std::chrono::duration<double>(std::chrono::steady_clock::now()-start).count());
    return out?0:1;
}
