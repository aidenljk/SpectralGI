// A reference for the ORDER of the two exit radii, not an absolute
// reflectance fit. Compare with the production model in native/slab.cuh.
// Compile with C++17, e.g. g++ -O3 -std=c++17 slab-walk.cpp -o slab-walk.
// Usage: slab-walk [photons per case] [HG g] [holdout (0/1)] [seed] [thin (0/1)].
#include "slab-reference.h"
#include "../../native/slab.cuh"

namespace {
using namespace slab_reference;
// Reference: weighted fraction of pairs in which the transmitted
// displacement is larger. Independent of the choice of surface profile.
double probability(Exits (&side)[2]) {
    side[0].sort();side[1].sort();
    const auto& r=side[0].samples;
    size_t j=0; double cdf=0,area=0;
    for(const auto p:side[1].samples) {
        while(j<r.size() && r[j].radius<p.radius) cdf+=r[j++].weight;
        area+=p.weight*cdf;
    }
    return area/(side[0].flux*side[1].flux);
}

struct Statistics {
    double oldSum{},sum{},maxError{}; int n{};
    void run(unsigned material,int nm,double units,int samples,double g,unsigned seed) {
        const double depth=units/16.;
        const auto c=coefficients(material,float(nm));
        const float t=partition(material,float(depth),c);
        if(!(t>0.f && t<1.f)) return; // no conditional order with an empty branch
        Exits side[2];
        simulate(side,c,depth,samples,g,seed);
        const double reference=probability(side);
        constexpr int bins=32768;
        double predicted=0;
        for(int i=0;i<bins;i++) {
            const double rank=(i+.5)/bins;
            predicted+=rank*farProbability(c,float(depth),t,float(rank));
        }
        // If F=t F_T + (1-t) F_R then E[F | transmitted] =
        // t/2 + (1-t) P(X_T > X_R), for continuous radii X.
        predicted=(predicted/(bins*t)-t*.5)/(1.-t);
        const double e=std::abs(reference-predicted);
        oldSum+=std::abs(reference-.5); sum+=e; maxError=std::max(maxError,e); ++n;
        std::printf("%u %.7g %d %.3f %zu %zu %.6f %.6f %.6f %.6f %.6f\n",material,units,nm,g,
                    side[0].samples.size(),side[1].samples.size(),side[0].radial/side[0].flux,
                    side[1].radial/side[1].flux,reference,predicted,e);
        std::fflush(stdout);
    }
};
} // namespace

int main(int argc,char** argv) {
    const int n=argc>1?std::atoi(argv[1]):65536;
    const double g=argc>2?std::atof(argv[2]):0;
    const bool held=argc>3 && std::atoi(argv[3])!=0;
    const unsigned seed=argc>4?unsigned(std::strtoul(argv[4],nullptr,10)):293101;
    if(!(n>0 && g>=0 && g<.99)) return 2;
    Statistics result;
    std::puts("material depth16 nm g near far meanR meanT Pr(rT>rR) predicted absError");
    const int fit[5]={1,2,4,8,16},other[5]={1,3,6,10,14};
    const int bands[3]={460,550,650},unseen[3]={396,508,616};
    if(argc>5 && std::atoi(argv[5])!=0) {
        // Scan the transition in transport lengths, with disjoint
        // wavelengths and a half-step offset for validation.
        const int check[3]={430,579,677};
        for(unsigned j=0;j<2;j++) for(int i=0;i<29;i++) {
            const unsigned m=j==0?Ice:Packed;
            const int nm=held?check[i%3]:520;
            const double tau=.55+i*.145+(held?.0725:0.);
            const auto c=coefficients(m,float(nm));
            const double sigma=(2./3.)*(std::hypot(double(c.attenuation),double(c.scattering))+c.scattering);
            result.run(m,nm,16.*tau/sigma,n,g,seed+143*i+732*j);
        }
    } else for(unsigned m:{Ice,Packed,Snow}) for(int i=0;i<5;i++) {
        const int d=held?other[i]:fit[i];
        if(m==Snow && d>4) continue; // exceptionally rare, deep transmission
        for(int j=0;j<3;j++) {
            const int nm=held?unseen[j]:bands[j];
            result.run(m,nm,d,n,g,seed+17*m+nm*19+d);
        }
    }
    std::printf("%d cases, equal profiles MAE %.6f, conditional MAE %.6f, max %.6f\n",
                result.n,result.oldSum/result.n,result.sum/result.n,result.maxError);
}
