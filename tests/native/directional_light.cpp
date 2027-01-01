#include "../../native/optics.cuh"
static Params params{};
#include "../../native/scene.cuh"
#include "../../native/transport/aquatic.cuh"
#include "../../native/live/solar.cuh"
#include "../../native/live/photon_direction.cuh"
#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdio>
#include <random>

namespace {
void directions() {
    using namespace directional;
    std::mt19937 rng(8902);
    std::normal_distribution<float> gaussian(0.f,1.f);
    float worst=0.f;
    for(int i=0;i<350000;++i) {
        V v=unit(vec(gaussian(rng),gaussian(rng),gaussian(rng)));
        V e=decode(encode(v))-v;
        worst=std::max(worst,sqrtf(dot3(e,e)));
    }
    for(V v:{vec(0,0,-1),vec(0,1,0),vec(1,0,0),vec(-1,0,0),vec(0,-1,0),vec(0,0,1)}) {
        V e=decode(encode(v))-v;
        worst=std::max(worst,sqrtf(dot3(e,e)));
    }
    std::printf("direction max chord %.9g\n",worst);
    assert(worst<6.8e-5f);
}

// A photon splats to four neighbours. Test the *combined* probability
// against enumerating that mixture. Include zero and low mass entries.
void race() {
    using namespace directional;
    constexpr unsigned trials=1u<<20;
    constexpr float basis[]={.03f,.26f,.51f,.20f};
    const float flux[4][6]={{0.f,1.f,3.f,.1f,.03f,0.f},
                            {0.f,.1f,0.f,.1f,.03f,2.f},
                            {0.f,1.f,.6f,.4f,.03f,0.f},
                            {0.f,1.f,1.f,.8f,.03f,1.f}};
    unsigned wins[6]{};
    double sum[6]{},total=0.;
    for(unsigned i=0;i<4;i++) for(unsigned p=0;p<6;p++) {
        sum[p]+=basis[i]*flux[i][p];
        total+=basis[i]*flux[i][p];
    }
    for(unsigned t=0;t<trials;t++) {
        Key found=0;
        for(unsigned i=0;i<4;i++) {
            Key current=0;
            for(unsigned p=0;p<6;p++) {
                float w=flux[i][p]*draw(hash32(t*6+p),0x1254a1u+i);
                current=best(current,pack(w,p));
            }
            found=best(found,rescale(current,basis[i]));
        }
        assert(found && unsigned(found)<6);
        ++wins[unsigned(found)];
    }
    for(int i=0;i<6;i++) {
        double f=wins[i]/double(trials),p=sum[i]/total;
        std::printf("photon %d expected %.7f chosen %.7f\n",i,p,f);
        assert(std::abs(f-p)<=5*std::sqrt(p*(1-p)/trials));
    }
}

void snell() {
    std::mt19937 rng(32705);
    std::uniform_real_distribution<float> u(0.f,1.f);
    double worstEnergy=0.,worstAngle=0.,worstArea=0.;
    unsigned counts[6]{};
    const V axes[]={vec(1,0,0),vec(-1,0,0),vec(0,1,0),vec(0,-1,0),vec(0,0,1),vec(0,0,-1)};
    for(unsigned material:{1u,2u,3u,6u}) for(int k=0;k<3;k++) {
        double n=indexOf(material,k);
        for(int i=0;i<64000;i++) {
            const float phi=u(rng)*2.f*PI,h=2*u(rng)-1.f;
            const float r=sqrtf(fmaxf(0.f,1.f-h*h));
            V w=vec(r*cosf(phi),h,r*sinf(phi));
            auto q=material==3?solarExit::water(w,material,k,u(rng),i&1?.5f:.0078125f):
                               solarExit::draw(w,material,k,u(rng));
            int found=0;
            for(int j=0;j<6;j++) if(solarExit::accepts(axes[j],q.inside,w,material)) {
                ++counts[j];
                ++found;
                double a=dot3(axes[j],w);
                double b=std::sqrt(1-(1-a*a)/(n*n));
                double rs=(a-n*b)/(a+n*b),rp=(n*a-b)/(n*a+b);
                double E=(1-.5*(rs*rs+rp*rp))*a/b;
                worstEnergy=std::max(worstEnergy,std::abs(q.mass*q.probability-E));
                double c=dot3(q.inside,axes[j]);
                worstAngle=std::max(worstAngle,std::abs(c-b));
                V tangent=w-axes[j]*float(a);
                V residual=(q.inside-axes[j]*float(c))*float(n)-tangent;
                assert(a>=0 && dot3(residual,residual)<1.e-11f);
                // Central difference of cos(theta_t) w.r.t. cos(theta_i).
                constexpr double delta=1.e-5;
                auto snellCos=[&](double v){return std::sqrt(1-(1-v*v)/(n*n));};
                double jac=(snellCos(a+delta)-snellCos(a-delta))/(2*delta);
                worstArea=std::max(worstArea,std::abs(q.jacobian-jac));
            }
            assert(found==1 && q.probability>0.f);
            if(material!=3) assert(!solarExit::accepts(unit(vec(1,1,0)),q.inside,w,material));
        }
    }
    // Tilted walls have no directional proposal. Only an upper sheet,
    // an axis-aligned side or an aligned contact can claim a solar hit.
    assert(!solarExit::waterFace(unit(vec(1,0,1))));
    assert(solarExit::waterFace(unit(vec(.5f,1,.5f))));
    const Boundary lid{3u,1u,{1u,0u}};
    assert(solarExit::cover(1,lid,axes[0]) && solarExit::cover(1,lid,axes[3]));
    assert(!solarExit::cover(0,lid,axes[3]) && !solarExit::cover(1,lid,unit(vec(.5f,1,0))));
    for(V w:axes) for(float share:{0.f,.01f,.5f}) {
        auto q=solarExit::water(w,3,1,0.f,share);
        assert(q.probability>0.f && std::isfinite(q.mass));
        if(share==0.f && w.y==0.f) assert(q.mass==0.f);
        else assert(solarExit::accepts(w,q.inside,w,3));
    }
    for(unsigned c:counts) assert(c>92000);
    std::printf("Snell 768000 samples, max cosine %.8g energy %.8g Jacobian %.8g\n",
                worstAngle,worstEnergy,worstArea);
    assert(worstEnergy<8.e-7 && worstAngle<6.e-7 && worstArea<5.e-7);
}
}

// Integrate a cosine receiver and a solar scattering event. A stratified
// inverse-CDF integral supplies a reference independent of the walk PDF.
static void pool() {
    const V normal=vec(0,1,0);
    unsigned seed=84531;
    constexpr int n=1<<20;
    double ref=0,mean=0,sq=0,weight=0,peak=0;
    for(int i=0;i<n;++i) {
        const float t=aquatic::particleQuantile((i+.5f)/n);
        ref+=fmaxf(0.f,1.f-2.f*t)/(PI*double(n));
        const V d=random01(seed)<forwardWater::share?
                forwardWater::sample(normal,seed):cosineDirection(normal,seed);
        const float base=fmaxf(0.f,d.y)/PI;
        const float pdf=forwardWater::density(normal,d,base);
        assert(pdf>0.f && forwardWater::density(gray(0.f),d,base)==base);
        const float value=base*aquatic::lobes(normal,d).particle/pdf;
        weight+=base/pdf;
        mean+=value; sq+=value*value; peak=std::max(peak,double(value));
    }
    mean/=n; weight/=n;
    const double se=std::sqrt((sq/n-mean*mean)/n);
    std::printf("Forward scattering %.7g +/- %.4g reference %.7g weight %.7g peak %.6g\n",
                mean,se,ref,weight,peak);
    assert(std::abs(mean-ref)<5.*se && std::abs(weight-1)<.002);
    assert(peak<=1.00001/(PI*forwardWater::share));
}

// Integrate the changed exponential measure on a finite segment,
// including both collision and escape for strongly coloured water.
// Sampling uses independent channel quantiles, not spatial ray tracing.
static void forwardFlight() {
    constexpr double n=262144;
    const V ray=vec(0,1,0);
    double worst=0, bound=0;
    for(V s:{vec(.002f,.03f,.051f),vec(0.f,.07f,.003f),vec(.4f,.05f,.22f)})
    for(V pick:{vec(.58f,.31f,.11f),vec(.01f,.19f,.80f)})
    for(float L:{.0001f,.05f,.3f,1.1f,8.f,28.f}) {
        const V rates=forwardWater::rates(s,ray,ray,L);
        assert(forwardWater::rates(s,gray(0.f),ray,L).x==s.x);
        assert(forwardWater::rates(s,ray,vec(1,0,0),L).y==s.y);
        const V sigma=s+vec(.095f,.023f,.013f);
        auto trans=[](V a,float t){return vec(expf(-a.x*t),expf(-a.y*t),expf(-a.z*t));};
        const double keep=dot3(pick,trans(rates,L));
        const double ratio=dot3(pick,trans(s,L))/keep;
        bound=std::max(bound,ratio);
        assert(ratio>=.999999 && ratio<=exp(.48)*1.00001);
        double path[3]={},escape[3]={};
        for(int c=0;c<3;c++) {
            const float rate=component(rates,c);
            const double mass=rate>0?-std::expm1(-rate*double(L)):0;
            const double weight=component(pick,c);
            for(int a=0;a<3;a++)
                escape[a]+=weight*(1.-mass)*std::exp(-component(sigma,a)*double(L))/keep;
            if(!mass) continue;
            for(int i=0;i<n;++i) {
                const float t=-std::log1p(-(i+.5)/n*mass)/rate;
                const double factor=weight*mass/n/dot3(pick,rates*trans(rates,t));
                const V value=s*trans(sigma,t);
                for(int a=0;a<3;a++) path[a]+=factor*component(value,a);
            }
        }
        for(int a=0;a<3;a++) {
            const float rate=component(sigma,a);
            const double straight=std::exp(-rate*double(L));
            const double scatter=component(s,a)/double(rate)*(1.-straight);
            worst=std::max({worst,std::abs(path[a]-scatter),std::abs(escape[a]-straight)});
        }
    }
    std::printf("Water flight abs mass error %.6g, maximum escape ratio %.6g\n",worst,bound);
    assert(worst<1.e-5);
}
int main() {
    forwardFlight();
    directions();
    race();
    snell();
    pool();
    std::puts("PASS weighted photon directions and dielectric exit sampling");
}
