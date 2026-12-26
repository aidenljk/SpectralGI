// Offline angular energy of randomly oriented hexagonal prisms.
// Output contains geometric optics only. encode_ice.py projects the
// measured bins over the source disc and adds forward diffraction.
#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <fstream>
#include <thread>
#include <vector>

namespace {
constexpr double pi=3.14159265358979323846, apothem=.86602540378443864676;
constexpr int bins=7200; // 1/40 degree
struct V {
    double x,y,z;
    V operator+(V b) const { return {x+b.x,y+b.y,z+b.z}; }
    V operator-(V b) const { return {x-b.x,y-b.y,z-b.z}; }
    V operator*(double t) const { return {x*t,y*t,z*t}; }
};
double dot(V a,V b) { return a.x*b.x+a.y*b.y+a.z*b.z; }
constexpr V faces[]={
    {1,0,0},{.5,apothem,0},{-.5,apothem,0},{-1,0,0},
    {-.5,-apothem,0},{.5,-apothem,0},{0,0,1},{0,0,-1}
};

struct Histogram {
    std::array<double,bins+1> flux{};
    double residual=0,reflection=0;
    void add(double cosine,double energy) {
        const double x=std::acos(std::clamp(cosine,-1.,1.))*(bins/pi);
        const int i=std::min(int(x),bins-1);
        const double b=energy*(x-i);
        flux[i]+=energy-b;
        flux[i+1]+=b;
    }
};

double sq(double x) { return x*x; }
// eta is the ratio of the incident to transmitted index. Propagate
// scalar power, with unpolarised Fresnel at each encounter.
double reflectance(double ci,double ct,double eta) {
    return .5*(sq((eta*ci-ct)/(eta*ci+ct))+sq((ci-eta*ct)/(ci+eta*ct)));
}

// For an isotropic orientation, sampling projected area is equivalent
// to sampling a uniform surface point and cosine-weighted incidence.
// Six rotations and a basal reflection reduce the entries to two faces.
struct Entry { V p,d; int face; double half; };
Entry sample(double shape,double u,double v,double a,double b) {
    // Equal projected area units, with plates, compact prisms and columns.
    const double h=shape<.25?.4:shape<.75?1.:2.25;
    const double f=shape<.25?4.*shape:shape<.75?2.*(shape-.25):4.*(shape-.75);
    const double c=std::sqrt(1.-a),s=std::sqrt(a);
    const double x=s*std::cos(2.*pi*b),y=s*std::sin(2.*pi*b);
    if(f<apothem/(apothem+2.*h)) {
        // A uniform triangle from the axis to one of the six edges.
        const double r=std::sqrt(u);
        return {{apothem*r,(v-.5)*r,h},{x,y,-c},6,h};
    }
    return {{apothem,u-.5,(2.*v-1.)*h},{-c,x,y},0,h};
}

void trace(Histogram& out,Entry ray,double n,double weight) {
    int entry=ray.face;
    V p=ray.p,normal=faces[entry];
    const double c=-dot(normal,ray.d);
    const double ct=std::sqrt(1.-(1.-c*c)/(n*n));
    const double r=reflectance(c,ct,1./n);
    out.add(1.-2.*c*c,r*weight);
    out.reflection+=r*weight;
    V d=ray.d*(1./n)+normal*(c/n-ct);
    double fraction=1.-r;
    for(int bounce=0;bounce<512 && fraction>1.e-8;++bounce) {
        int exit=-1;
        double distance=1.e30;
        for(int i=0;i<8;++i) {
            if(i==entry) continue;
            const double mu=dot(faces[i],d);
            if(mu<=0.) continue;
            const double t=((i<6?apothem:ray.half)-dot(faces[i],p))/mu;
            if(t<distance) { distance=t; exit=i; }
        }
        if(exit<0 || distance< -1.e-7) std::abort();
        normal=faces[exit];
        const double mu=dot(normal,d),k=1.-n*n*(1.-mu*mu);
        if(k>0.) {
            const double cosine=std::sqrt(k);
            const double f=reflectance(mu,cosine,n);
            const V refracted=d*n+normal*(cosine-n*mu);
            out.add(dot(ray.d,refracted),weight*fraction*(1.-f));
            fraction*=f;
        }
        p=p+d*distance;
        d=d-normal*(2.*mu);
        entry=exit;
    }
    out.residual+=weight*fraction;
}

template<int Base> double radical(unsigned k) {
    double x=0.,weight=1./Base;
    while(k) {
        x+=(k%Base)*weight;
        k/=Base;
        weight/=Base;
    }
    return x;
}

void calculate(Histogram& result,double nm,const std::vector<Entry>& samples,double weight) {
    const double n=1.302+.00243/sq(.001*nm); // iceIndex in spectrum.cuh
    for(auto ray:samples) trace(result,ray,n,weight);
}
} // namespace

int main(int argc,char** argv) {
    if(argc<2 || argc>7) {
        std::fputs("ice output.f64 [threads [paths [bands [offset [midpoints]]]]]\n",stderr);
        return 1;
    }
    const int jobs=argc>2?std::atoi(argv[2]):4;
    const int count=argc>3?std::atoi(argv[3]):67108864;
    const int bands=argc>4?std::atoi(argv[4]):189;
    const int skip=argc>5?std::atoi(argv[5]):0;
    const bool midpoints=argc>6 && std::atoi(argv[6])!=0;
    if(jobs<1 || jobs>256 || count<1 || skip<0 || bands<2 || bands>471) return 1;
    const auto start=std::chrono::steady_clock::now();
    // The same rays at all wavelengths reduce error in the spectral differences.
    // Reuse each batch across wavelengths without keeping the full ray set.
    std::vector<Histogram> data(bands);
    std::vector<Entry> samples;
    for(int first=0;first<count;) {
        samples.resize(std::min(count-first,1<<20));
        for(unsigned i=0;i<samples.size();++i) {
            const unsigned k=unsigned(first)+i+1u+unsigned(skip);
            samples[i]=sample(radical<2>(k),radical<3>(k),radical<5>(k),radical<7>(k),radical<11>(k));
        }
        std::atomic<int> next{0};
        std::vector<std::thread> workers;
        for(int i=0;i<std::min(jobs,bands);++i) workers.emplace_back([&] {
            for(int k=next++;k<bands;k=next++) {
                const double step=midpoints?470.*(k+.5)/bands:470.*k/(bands-1);
                calculate(data[k],360.+step,samples,1./count);
            }
        });
        for(auto& worker:workers) worker.join();
        first+=int(samples.size());
        std::printf("%d/%d paths per wavelength\n",first,count);
        std::fflush(stdout);
    }
    std::ofstream file(argv[1],std::ios::binary);
    for(const auto& band:data) {
        std::printf("unresolved %.7g reflected %.7g\n",band.residual,band.reflection);
        double sum=band.residual;
        for(double v:band.flux) sum+=v;
        if(!(std::abs(sum-1.)<1.e-8 && band.residual<.000006)) return 2;
        file.write(reinterpret_cast<const char*>(band.flux.data()),sizeof(double)*(bins+1));
    }
    file.close();
    std::printf("%.2f seconds\n",std::chrono::duration<double>(std::chrono::steady_clock::now()-start).count());
    return file?0:1;
}
