// g++ -std=c++17 -O2 tests/native/mist.cpp
#include "../../native/mist_field.h"
#include "../../native/mist.cuh"
#include <cassert>
#include <cstdio>
#include <cstring>
using namespace weather;
using namespace plume;

struct Rng {
    unsigned seed;
    int calls;
    float next() { ++calls; return random01(seed); }
};

static double density(V p,const std::vector<Kernel>& kernels) {
    double rho=0;
    for(auto k:kernels) {
        V x=p-k.centre;
        auto sq=[](double v){ return v*v; };
        double m=std::max(0.,1.-sq(x.x/k.radius.x)-sq(x.y/k.radius.y)-sq(x.z/k.radius.z));
        rho+=k.density*m*m;
    }
    return rho;
}

// Three-point Gauss-Legendre integrates the quartic density exactly.
// Use the small side of the CDF so the oracle can resolve the tips.
static double integral(double a,double b) {
    auto kernel=[](double x) { double q=1.-x*x; return q*q; };
    double m=(a+b)*.5,h=(b-a)*.5,s=h*std::sqrt(.6);
    return h*(5*(kernel(m-s)+kernel(m+s))+8*kernel(m))/9;
}

static void checkInverse() {
    Rng r{35192,0};
    double position=0,depth=0;
    for(int i=0;i<40000;++i) {
        float a=2*r.next()-1,b=2*r.next()-1;
        if(b<a) std::swap(a,b);
        switch(i%5) {
            case 0: a=-1; b=1; break;
            case 1: a=-1; b=a+std::ldexp(.5f+r.next(),-(i%23)); break;
            case 2: b=1; a=b-std::ldexp(.5f+r.next(),-(i%23)); break;
            case 3: b=std::min(1.f,a+std::ldexp(1.f,-(i%23))); break;
        }
        if(!(a<b)) continue;
        mist::Chord c{0,1,std::ldexp(.5f+r.next(),i%33-16),a,b};
        float tau=c.depth();
        const double exact=integral(a,b);
        depth=std::max(depth,std::abs(tau/(exact*c.peak)-1));
        for(float v : {0.f,tau*r.next(),tau*.5f,std::nextafter(tau,0.f),tau}) {
            double lo=a,hi=b;
            const bool right=v>tau*.5f;
            const double goal=exact*(right?tau-v:v)/tau;
            for(int j=0;j<36;++j) {
                double m=(lo+hi)*.5;
                if(right?integral(m,b)>goal:integral(a,m)<goal) lo=m;
                else hi=m;
            }
            const float actual=c.invert(v);
            assert(actual>=a && actual<=b);
            position=std::max(position,std::abs(actual-(lo+hi)*.5));
        }
    }
    mist::Chord full{0,1,1,-1,1};
    constexpr int n=1<<20;
    float previous=-2;
    for(int i=0;i<=n;++i) {
        float x=full.invert(full.depth()*(float(i)/n));
        assert(x>previous);
        previous=x;
    }
    std::printf("chord position %.7g radii, relative depth %.7g\n",position,depth);
    std::fflush(stdout);
    assert(position<8e-7 && depth<1e-6);
}

int main() {
    checkInverse();
    std::vector<Kernel> kernels={
        {{0,0,0},{1,1,1},.75f,0},{{.36f,.05f,.1f},{1.3f,.66f,1.f},.86f,1},
        {{.56f,-.02f,0},{.18f,.9f,1.f},2.4f,2},{{2.3f,0,0},{.4f,.5f,2.f},1.3f,3},
        {{5,0,0},{.2f,.5f,2.f},1.3f,4},{{5,4,-2},{.3f,1.f,2.f},.1f,5}};
    std::vector<MistNode> nodes;
    pack(nodes,kernels.data(),kernels.data()+kernels.size());
    const MistField f{nodes.data(),unsigned(nodes.size())};
    Rng rng{8931,0};
    const V x=vec(1,0,0),start=vec(-2,0,0);
    assert(mist::collision(f,start,-x,8,rng)==1.e30f && !rng.calls);
    assert(!mist::any(f,start,x,.5f) && mist::any(f,start,x,3.f));
    for(V origin:{start,vec(-11,3,-21),vec(200,5,100)}) {
        const float bound=mist::radius(f,origin);
        assert(bound>0.f && bound<260.f && mist::radius({},origin)==0.f);
        for(auto k:kernels) for(int i=0;i<8;i++) {
            const V corner=k.centre+k.radius*vec(i&1?1.f:-1.f,i&2?1.f:-1.f,i&4?1.f:-1.f)-origin;
            assert(dot3(corner,corner)<=bound*bound+.001f);
        }
    }
    float firstHit,lastHit;
    assert(mist::span(f,start,x,8,firstHit,lastHit) && firstHit==1.f && fabsf(lastHit-7.2f)<.0001f);
    assert(mist::span(f,gray(0),x,.5f,firstHit,lastHit) && firstHit==0.f && lastHit==.5f);
    assert(!mist::span(f,start,x,.5f,firstHit,lastHit));
    double error=0,momentError=0,reciprocal=0,split=0,inverseError=0,endpoint=0;
    for(int i=0;i<5000;++i) {
        auto r=[&](){return rng.next()-.5f;};
        const V o=vec(6*r(),2*r(),2*r()),d=unit(vec(r(),r(),r()));
        const float end=8*rng.next(),boundary=rng.next()*end;
        float moment=0;
        const float tau=mist::depth<mist::Extra::Moment>(f,o,d,end,&moment);
        assert(tau>=0.f && moment>=-.0001f && moment<=end*tau+.0001f);
        float rho=0;
        const float t2=mist::depth<mist::Extra::Density>(f,o,d,end,&rho);
        endpoint=std::max(endpoint,std::abs(double(rho)-density(o+d*end,kernels)));
        assert(t2==tau && mist::span(f,o,d,end,firstHit,lastHit)==mist::any(f,o,d,end));
        const float rev=mist::depth(f,o+d*end,-d,end);
        reciprocal=std::max(reciprocal,std::abs(double(tau)-rev));
        const float pieces=mist::depth(f,o,d,boundary)+mist::depth(f,o+d*boundary,d,end-boundary);
        split=std::max(split,std::abs(double(tau)-pieces));
        double sum=0,first=0;
        for(int j=0;j<1024;++j) {
            const float t=end*((j+.5f)/1024);
            const double rho=density(o+d*t,kernels);
            sum+=rho; first+=rho*t;
        }
        error=std::max(error,std::abs(tau-sum*end/1024.));
        momentError=std::max(momentError,std::abs(moment-first*end/1024.));
        unsigned p=0;
        mist::Chord c;
        auto ray=mist::ray(o,d);
        while(ray.next(f,p,end,c)) {
            const float a=c.depth()*rng.next();
            float t=c.invert(a),u=(t-c.centre)/c.halfLength;
            const float actual=c.peak*c.halfLength*c.area(c.lo,u);
            inverseError=std::max(inverseError,std::abs(double(actual)-a));
        }
    }
    std::printf("depth %.7g moment %.7g reverse %.7g split %.7g inverse %.7g\n",
                error,momentError,reciprocal,split,inverseError);
    std::fflush(stdout);
    assert(error<.00014 && momentError<.0006 && reciprocal<.00004 && split<.00004 && inverseError<.00003);
    std::printf("endpoint scattering coefficient max error %.8g\n",endpoint);
    assert(endpoint<.0001);
    constexpr int N=1<<20;
    int bins[97]={};
    for(int i=0;i<N;++i) {
        const float t=mist::collision(f,start,x,8,rng);
        assert(t>=0.f && (t<=8 || t==1.e30f));
        ++bins[t>=8?96:int(12*t)];
    }
    int survived=N;
    double maxError=0;
    for(int i=1;i<=96;++i) {
        survived-=bins[i-1];
        const double truth=std::exp(-double(mist::depth(f,start,x,i/12.f)));
        maxError=std::max(maxError,std::abs(double(survived)/N-truth));
    }
    std::printf("first collision CDF max error %.7g (%d trials)\n",maxError,N);
    assert(maxError<.0024);

    SurfaceAtlas atlas;
    atlas.begin(29999872,29999872,32);
    atlas.falls.sheets={{16,7,21,11,4,-1}};
    auto grid=atlas.view(atlas.x,atlas.z,atlas.data.data());
    const V wind=vec(0,0,.42f);
    build(nodes,atlas,grid,5.25f,wind);
    const auto stable=nodes;
    build(nodes,atlas,grid,5.25f+4096,wind);
    assert(nodes.size()==83 && !std::memcmp(nodes.data(),stable.data(),nodes.size()*sizeof(MistNode)));
    grid.x-=16;
    build(nodes,atlas,grid,5.25f,wind);
    const V eye=vec(8,4.3f,10);
    float a=mist::depth({stable.data(),unsigned(stable.size())},eye,x,8.f);
    float b=mist::depth({nodes.data(),unsigned(nodes.size())},eye-x*16,x,8.f);
    assert(a>.02f && std::abs(a-b)<.00001f);
    std::puts("PASS compact mist, clipped chords, first moments, rebase and overlapping media");
}
