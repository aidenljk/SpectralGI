// Offline Lorenz-Mie ensemble and finite-disc convolution for liquid
// clouds. See tools/spectrum/README.md for the size law and quadrature.
#include "mie.h"
#include "../../native/cloud_angles.h"
#include <array>
#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <thread>

namespace {
using namespace cloudDrops;
constexpr int batch=64, nodes=2112;
static_assert(nodes%batch==0);
constexpr double limit=56., variance=.1, disc=1.105e-5;
using Row=std::array<double,nodes>;
using Output=std::array<std::array<double,angles>,profiles>;

template<class Visitor>
void legendre(double x,int n,Visitor f) {
    double a=0.,b=1.;
    for(int j=0;j<n;++j) {
        f(j,b);
        double c=((2*j+1)*x*b-j*a)/(j+1);
        a=b;
        b=c;
    }
}

// Sphere amplitudes of order n are polynomials of degree n in cos(theta).
// Their intensities and the Legendre polynomials through degree 2n have
// products of degree <= 4n. A (2n+1)-point Gauss rule is sufficient.
// Share a few rounded orders and accumulate *moments* when the rule grows.
// Small radii and long wavelengths then avoid the maximum ultraviolet grid.
struct Rule {
    int size;
    std::vector<double> mu, matrix;

    explicit Rule(int points):size(points),mu(size),matrix(size*size/2) {
        if(size%batch) std::abort();
        for(int i=0;i<size/2;i++) {
            double x=std::cos(mie::pi*(i+.75)/(size+.5));
            double slope=0.;
            for(int k=0;k<12;k++) {
                double p=0.,q=0.;
                legendre(x,size+1,[&](int,double y){p=q;q=y;});
                slope=size*(p-x*q)/(1.-x*x);
                const double step=q/slope;
                x-=step;
                if(std::abs(step)<1.e-15) break;
            }
            mu[i]=x;
            mu[size-1-i]=-x;
            const double w=4.*mie::pi/((1.-x*x)*slope*slope);
            legendre(x,size,[&](int n,double p){ matrix[i*size+n]=p*w; });
        }
    }
    void project(const Row& samples,Row& moments) const {
        for(int i=0;i<size/2;i++) {
            const double even=samples[i]+samples[size-1-i];
            const double odd=samples[i]-samples[size-1-i];
            const double* m=matrix.data()+i*size;
            for(int k=0;k<size;k+=2) {
                moments[k]+=m[k]*even;
                moments[k+1]+=m[k+1]*odd;
            }
        }
    }
};

struct Projector {
    std::vector<Rule> rules;
    std::vector<Row> synthesize{angles};

    explicit Projector(double aperture) {
        // At 360 nm and r = 56 um we need fewer than 1056 amplitude
        // coefficients. Check the exact order before each integration.
        for(int size:{128,256,384,512,640,768,960,1152,1408,1728,nodes})
            rules.emplace_back(size);
        // The average of P_n over a uniform source cap is its zonal
        // convolution multiplier. Fold in (2n+1)/(4 pi) for synthesis.
        std::array<double,nodes+1> limb{};
        legendre(1.-aperture,nodes+1,[&](int n,double p){ limb[n]=p; });
        for(int i=0;i<angles;i++) {
            const double x=std::cos(degrees(i)*mie::pi/180.);
            legendre(x,nodes,[&](int n,double p) {
                const double scale=!aperture?2*n+1:n==0?1.:(limb[n-1]-limb[n+1])/aperture;
                synthesize[i][n]=p*scale/(4.*mie::pi);
            });
        }
    }

    void resolve(const Row& moments,double q,std::array<double,angles>& output,int order) const {
        if(!(std::abs(moments[0]/q-1.)<1.e-7)) {
            std::fprintf(stderr,"invalid cross section %.12g\n",moments[0]/q);
            std::abort();
        }
        for(int i=0;i<angles;i++) {
            double value=0;
            for(int k=0;k<=order;k++) value+=moments[k]*synthesize[i][k];
            if(!(value>0 && std::isfinite(value))) std::abort();
            output[i]=value/q;
        }
    }
};

Output calculate(const Projector& grid,double nm,int steps,bool uniform) {
    std::array<Row,profiles> rows{},moments{};
    double total[profiles]{};
    int order=0;
    auto rule=grid.rules.begin();
    auto flush=[&] {
        for(int j=0;j<profiles;j++) {
            rule->project(rows[j],moments[j]);
            rows[j].fill(0.);
        }
    };
    for(int t=0;t<steps;t++) {
        // Spend more steps on sub-20 um drops. A uniform radius grid
        // provides an independent check on the transformed quadrature.
        const double u=(t+.5)/steps,u3=u*u*u,u9=u3*u3*u3;
        const double r=uniform?u*limit:u*(23.+(limit-23.)*u9);
        const double dr=uniform?limit:23.+10.*(limit-23.)*u9;
        const mie::Sphere sphere(2.*mie::pi*r*1000./nm,mie::index(nm));
        order=2*int(sphere.terms.size());
        if(order>=nodes) std::abort();
        if(order>=rule->size) {
            flush();
            do ++rule; while(order>=rule->size);
        }
        double weight[profiles];
        // The gamma number distribution times geometric area is
        // proportional to r^(1/v-1) exp(-r/(v r_eff)). Its normalising
        // constants and the common step cancel in each phase function.
        const double area=dr*std::pow(r,1./variance-1.);
        for(int j=0;j<profiles;j++) {
            weight[j]=area*std::exp(-r/(variance*effective[j]));
            total[j]+=weight[j]*sphere.scatter;
        }
        for(int i=0;i<rule->size;i+=batch) {
            double q[batch];
            sphere.evaluate<batch>(rule->mu.data()+i,q);
            for(int j=0;j<profiles;j++)
                for(int k=0;k<batch;k++) rows[j][i+k]+=weight[j]*q[k];
        }
    }
    flush();
    Output result;
    for(int j=0;j<profiles;j++) grid.resolve(moments[j],total[j],result[j],order);
    return result;
}
} // namespace

int main(int argc,char** argv) {
    if(argc<2 || argc>9) {
        std::fputs("cloud output.f64 [threads [radii [first-nm [step-nm [count [uniform [diameter-deg]]]]]]]\n",stderr);
        return 1;
    }
    const int jobs=argc>2?std::atoi(argv[2]):4;
    const int steps=argc>3?std::atoi(argv[3]):32768;
    const double start=argc>4?std::atof(argv[4]):360.;
    const double step=argc>5?std::atof(argv[5]):5.;
    const int count=argc>6?std::atoi(argv[6]):wavelengths;
    const bool uniform=argc>7 && std::atoi(argv[7])!=0;
    // A zero diameter records the point response for a runtime cap.
    const double degrees=argc>8?std::atof(argv[8]):0.;
    if(!(degrees>=0. && degrees<=6.5)) return 1;
    const double s=std::sin(degrees*mie::pi/720.);
    if(jobs<1 || jobs>256 || steps<8 || count<1 || !(step>0 && start>=360. && start+step*(count-1)<=830.))
        return 1;
    auto now=std::chrono::steady_clock::now();
    const Projector grid(argc>8?2.*s*s:disc);
    std::atomic<int> next{0};
    std::vector<Output> data(count);
    std::vector<std::thread> workers;
    for(int i=0;i<std::min(jobs,count);i++) workers.emplace_back([&] {
        for(int k=next++;k<count;k=next++) {
            double nm=start+step*k;
            data[k]=calculate(grid,nm,steps,uniform);
            std::printf("%.2f nm complete\n",nm);
            std::fflush(stdout);
        }
    });
    for(auto& worker:workers) worker.join();
    std::ofstream out(argv[1],std::ios::binary);
    for(const auto& band:data) for(const auto& row:band)
        out.write(reinterpret_cast<const char*>(row.data()),row.size()*sizeof(double));
    out.close();
    std::printf("%.2f seconds\n",std::chrono::duration<double>(std::chrono::steady_clock::now()-now).count());
    return out?0:1;
}
