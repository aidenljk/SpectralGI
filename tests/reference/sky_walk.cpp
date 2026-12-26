// Independent double-precision reference for clear sky radiance in units of incident solar irradiance.
// No renderer headers. Compile as C++17 with threads. Arguments are samples per band, workers, seed,
// optionally the solar_bands.py coefficients file and a zero-based view (the default is all).
// Band flux sets the radiance scale. Use 1 for unit irradiance in solar_rgb.py.
#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <random>
#include <fstream>
#include <thread>
#include <vector>

namespace {
constexpr double Pi=3.14159265358979323846,R=6360,Top=6460,G=.75;
struct Vec {
    double x,y,z;
    Vec operator+(Vec b) const { return {x+b.x,y+b.y,z+b.z}; }
    Vec operator*(double t) const { return {x*t,y*t,z*t}; }
    double dot(Vec b) const { return x*b.x+y*b.y+z*b.z; }
    Vec cross(Vec b) const { return {y*b.z-z*b.y,z*b.x-x*b.z,x*b.y-y*b.x}; }
    Vec unit() const { return *this*(1/std::sqrt(dot(*this))); }
};
struct Medium {
    double molecular,aerosol,ozone,albedo;
    double majorant() const { return molecular+aerosol+ozone; }
};
Medium medium(int band,double haze) {
    constexpr double rayleigh[]={.005802,.013558,.0331};
    constexpr double ozone[]={.000650,.001881,.000085};
    constexpr double ground[]={.12,.14,.10};
    return {rayleigh[band],.0044*(haze-.7),ozone[band],ground[band]};
}
struct Local {
    double r,m,total;
    Local(Medium a,double h) {
        r=a.molecular*std::exp(-h/8.);
        double extinction=a.aerosol*std::exp(-h/1.2);
        m=.908*extinction;
        total=r+extinction+a.ozone*std::max(0.,1-std::abs(h-25)/15.);
    }
};
double phaseR(double c) { return 3*(1+c*c)/(16*Pi); }
double phaseM(double c) {
    double u=1+G*G-2*G*c;
    return (1-G*G)/(4*Pi*u*std::sqrt(u));
}
struct Random {
    std::mt19937_64 engine;
    double unit() { return ((engine()>>12)+.5)*0x1p-52; }
    Vec around(Vec n,double c) {
        Vec b=(std::abs(n.y)<.9 ? Vec{0,1,0} : Vec{1,0,0}).cross(n).unit();
        double angle=2*Pi*unit(), sine=std::sqrt(std::max(0.,1-c*c));
        return n*c+b*(std::cos(angle)*sine)+n.cross(b)*(std::sin(angle)*sine);
    }
    Vec scatter(Vec axis,bool molecular) {
        double c;
        if(molecular) {
            do { c=2*unit()-1; } while(2*unit()>1+c*c);
        } else {
            const double f=(1-G*G)/(1-G+2*G*unit());
            c=(1+G*G-f*f)/(2*G);
        }
        return around(axis,c);
    }
};

// Gauss-Legendre abscissae on [0,1]. Split the line at every slope change in
// ozone density, and at closest approach, before quadrature. No LUT lookup.
template<int N> struct Rule {
    double x[N],w[N];
    Rule() {
        for(int i=0;i<N;i++) {
            double z=std::cos(Pi*(i+.75)/(N+.5)),derivative=0;
            for(int j=0;j<10;j++) {
                double u=1,v=z;
                for(int n=2;n<=N;n++) {
                    double f=((2*n-1)*z*v-(n-1)*u)/n;
                    u=v;v=f;
                }
                derivative=N*(z*v-u)/(z*z-1);
                const double step=v/derivative;
                z-=step;
                if(std::abs(step)<1.e-15) break;
            }
            x[i]=(z+1)*.5;
            w[i]=1/((1-z*z)*derivative*derivative);
        }
    }
};
template<int N> double solar(Vec p,Vec sun,Medium a) {
    static const Rule<N> rule;
    double start=p.dot(sun),q=std::max(0.,p.dot(p)-start*start);
    if(start<0 && q<R*R) return 0;
    double cuts[9],limit=std::sqrt(std::max(0.,Top*Top-q));
    int count=0;
    cuts[count++]=start;
    if(start<0) cuts[count++]=0;
    for(double altitude:{10.,25.,40.}) {
        double det=(R+altitude)*(R+altitude)-q;
        if(det<=0) continue;
        double t=std::sqrt(det);
        if(-t>start) cuts[count++]=-t;
        if(t>start) cuts[count++]=t;
    }
    cuts[count++]=limit;
    std::sort(cuts,cuts+count);
    double depth=0;
    for(int i=1;i<count;i++) {
        double base=cuts[i-1],width=cuts[i]-base;
        for(int k=0;k<N;k++) {
            double t=base+width*rule.x[k];
            depth+=Local(a,std::sqrt(q+t*t)-R).total*(width*rule.w[k]);
        }
    }
    return std::exp(-depth);
}
struct Value { double first=0,rest=0; };
struct Probe { double sun,y,side,turbidity,eye; };
const Probe cases[]={
    {.5,1, 1,2.2,.025}, {.5,.03, 1,2.2,.025}, {.5,.03,-1,2.2,.025},
    {.15,.03, 1,2.2,.025}, {0,.03,1,2.2,.025}, {-.08,.03,1,2.2,.025},
    {-.08,1,1,2.2,.025}, {.5,1,1,9,.025}, {.5,1,1,2.2,2.74}
};
Value walk(Random& r,Probe a,Medium gas) {
    Vec p{0,R+a.eye,0},v{a.side*std::sqrt(1-a.y*a.y),a.y,0},sun{std::sqrt(1-a.sun*a.sun),a.sun,0};
    Value light;
    double weight=1;
    for(int depth=0;;++depth) {
        double b=p.dot(v),q=p.dot(p)-b*b;
        bool hit=b<0 && q<R*R;
        double end=(hit ? -std::sqrt(R*R-q) : std::sqrt(Top*Top-q))-b;
        double t=0;
        // Delta tracking, including absorption through survival biasing at a collision.
        for(;;) {
            t-=std::log(r.unit())/gas.majorant();
            if(t>=end) {
                if(!hit) return light;
                p=p+v*end;
                Vec normal=p.unit();
                weight*=gas.albedo;
                double c=normal.dot(sun);
                if(c>0) (depth==0 ? light.first : light.rest)+=weight*c*solar<12>(p,sun,gas)/Pi;
                v=r.around(normal,std::sqrt(r.unit()));
                break;
            }
            Vec location=p+v*t;
            Local m(gas,std::sqrt(location.dot(location))-R);
            if(r.unit()*gas.majorant()>=m.total) continue;
            const double c=v.dot(sun);
            const double response=(m.r*phaseR(c)+m.m*phaseM(c))/m.total;
            p=location;
            (depth==0 ? light.first : light.rest)+=weight*response*solar<12>(p,sun,gas);
            weight*=(m.r+m.m)/m.total;
            v=r.scatter(v,r.unit()*(m.r+m.m)<m.r);
            break;
        }
        if(depth>=12 || weight<.0001) {
            double keep=std::min(.8,weight*5000);
            if(r.unit()>=keep) return light;
            weight/=keep;
        }
    }
}
struct Sum { double first=0,rest=0,squares=0; };
}

int main(int argc,char** argv) {
    int paths=argc>1?std::atoi(argv[1]):1048576;
    int threads=argc>2?std::atoi(argv[2]):8;
    unsigned seed=argc>3?std::strtoul(argv[3],nullptr,10):19274;
    if(paths<100 || threads<1 || threads>256) return 2;
    struct Band { double nm; Medium gas; double flux; };
    std::vector<Band> bands;
    if(argc>4) {
        std::ifstream file(argv[4]);
        if(!file) return 2;
        Band b{};
        while(file>>b.nm>>b.gas.molecular>>b.gas.aerosol>>b.gas.ozone>>b.gas.albedo>>b.flux) {
            if(!(b.nm>=360 && b.nm<=830 && b.gas.molecular>0 && b.gas.aerosol>=0 &&
                 b.gas.ozone>=0 && b.gas.albedo>=0 && b.gas.albedo<=1 && b.flux>0)) return 2;
            bands.push_back(b);
        }
        if(!file.eof() || bands.empty() || bands.size()>512) return 2;
    }
    const int only=argc>5?std::atoi(argv[5]):-1;
    if(only<-1 || only>=int(sizeof(cases)/sizeof(cases[0]))) return 2;
    const int count=bands.empty()?3:int(bands.size());
    auto getMedium=[&](int j,double turbidity) {
        if(bands.empty()) return medium(j,turbidity);
        auto m=bands[j].gas;
        m.aerosol*=turbidity-.7;
        return m;
    };
    double err=0;
    for(int h=0;h<=95;++h) for(int i=-40;i<=200;i++) {
        double mu=.005*i;
        Vec p{0,R+h,0},s{std::sqrt(1-mu*mu),mu,0};
        for(int j=0;j<count;j++) {
            auto m=getMedium(j,9);
            err=std::max(err,std::abs(solar<12>(p,s,m)-solar<24>(p,s,m)));
        }
    }
    std::fprintf(stderr,"Sun transmission quadrature error %.9g\n",err);
    if(err>1.e-5) return 1;
    std::printf("case,%s,paths,first,higher,total,stderr\n",bands.empty()?"band":"nm");
    constexpr int group=8192;
    int groups=(paths-1)/group+1;
    for(int test=0;test<int(sizeof(cases)/sizeof(cases[0]));test++) {
        if(only>=0 && test!=only) continue;
        std::atomic<int> index{0};
        std::vector<Sum> sums(count*groups);
        auto work=[&] {
            for(;;) {
                int k=index.fetch_add(1);
                if(k>=count*groups) return;
                std::seed_seq seq{seed,unsigned(test),unsigned(k%groups),unsigned(k/groups)};
                Random rng{std::mt19937_64(seq)};
                auto& sum=sums[k];
                auto param=cases[test];
                auto gas=getMedium(k/groups,param.turbidity);
                for(int i=0;i<std::min(group,paths-(k%groups)*group);i++) {
                    Value v=walk(rng,param,gas);
                    sum.first+=v.first;
                    sum.rest+=v.rest;
                    sum.squares+=(v.first+v.rest)*(v.first+v.rest);
                }
            }
        };
        std::vector<std::thread> workers;
        for(int i=1;i<threads;i++) workers.emplace_back(work);
        work();
        for(auto& t:workers)t.join();
        for(int band=0;band<count;band++) {
            Sum total{};
            for(int j=0;j<groups;j++) {
                auto u=sums[band*groups+j];
                total.first+=u.first;
                total.rest+=u.rest;
                total.squares+=u.squares;
            }
            double mean=(total.first+total.rest)/paths;
            double se=std::sqrt(std::max(0.,total.squares/paths-mean*mean)/(paths-1.));
            double flux=bands.empty()?1.:bands[band].flux;
            const double nm=bands.empty()?double(band):bands[band].nm;
            std::printf("%d,%.8g,%d,%.10g,%.10g,%.10g,%.10g\n",test,nm,paths,
                        flux*total.first/paths,flux*total.rest/paths,flux*mean,flux*se);
        }
        std::fflush(stdout);
    }
}
