// Independent solid-angle integration and sampled estimates for wood.
#include "../../native/bsdf.cuh"
#include <cassert>
#include <cmath>
#include <cstdio>
#include <cstdlib>

static V direction(float c,float phi) {
    float r=std::sqrt(sat(1-c*c));
    return vec(r*std::cos(phi),r*std::sin(phi),c);
}
static Bsdf woodSample(V wo,float a,float rho,unsigned strength,V t) {
    Bsdf m{};
    m.ng=m.ns=vec(0,0,1);
    m.f0=gray(.04f);
    m.diffuse=gray(rho);
    m.alpha=a;
    m.granular=true;
    m.layer=wood::pack(t,strength);
    m.pSpec=specularProbability(m,wo.z,wo);
    return m;
}
static void directions() {
    const V u=vec(1,0,0),v=vec(0,1,0),n=vec(0,0,1);
    for(unsigned k:{1u,2u,31u,127u,191u,255u}) {
        auto layer=wood::pack(u,k);
        assert(layer.grain() && layer.sheen()==0 && layer.transmission()==0);
        assert(fabsf(wood::share(layer)-k/255.f)<1.e-6f);
        assert(dot3(wood::axis(layer,n),u)>.999999f);
    }
    assert(!wood::pack(u,0).grain() && !wood::pack(gray(0),255).grain());
    const V both=unit(u-v);
    for(float sign:{-1.f,1.f}) {
        auto a=wood::map(vec(1,1,-1),u*sign,v*3,sign*.25f,0,0,.5f);
        assert(fabsf(dot3(wood::axis(a,n),both))>.999999f);
        for(V d:{unit(vec(sign,0,-1)),unit(vec(sign,1,-1)),unit(vec(1,sign,1))}) {
            auto read=octDecode<8>(octEncode<8>(d));
            assert(dot3(read,d)>.999999f);
        }
    }
    assert(!wood::map(vec(1,1,0),u,v,.5f,.5f,.5f,.5f).grain());
    unsigned seed=1257;
    for(int i=0;i<50000;i++) {
        const V d=direction(2.f*random01(seed)-1.f,random01(seed)*2*PI);
        assert(dot3(d,octDecode<8>(octEncode<8>(d)))>.9998f);
        assert(dot3(d,octDecode<16>(octEncode<16>(d)))>.999999f);
    }
}
static void distribution() {
    // Check the inverse sampler against the folded density, including
    // both singular endpoints. A uniform chord has variance r*r/3.
    const V n=vec(0,0,1);
    for(float x:{-1.f,-.98f,-.9f,-.3f,0.f,.1f,.88f,.999f,1.f}) {
        const V wo=vec(x,0,wood::chord(x));
        const Bsdf m=woodSample(wo,.55f,.5f,255,vec(1,0,0));
        const float w=wood::width(m.alpha);
        double total=0,first=0,cross=0,sample=0,other=0;
        constexpr int N=65536;
        for(int i=0;i<N;i++) {
            float u=(i+.5f)/N,y=2.f*u-1.f;
            const double p=2.*wood::density(x,y,w)/N;
            total+=p;
            first+=p*y;
            cross+=p*(1.-double(y)*y)/3.;
            const V d=wood::sample(m,wo,u,(((i*7537u)&(N-1))+.5f)/N);
            assert(std::abs(dot3(d,d)-1)<2.e-6f && d.z>=0);
            sample+=d.x/N;
            other+=d.y*d.y/N;
        }
        assert(std::abs(total-1)<1.e-6 && std::abs(first-sample)<1.e-6);
        assert(std::abs(other-cross)<.00003);
    }
    auto fallback=wood::axis(wood::pack(n,180),n);
    assert(dot3(fallback,n)==0 && dot3(fallback,fallback)>.999999f);
}
int main() {
    static_assert(sizeof(Bsdf)==64 && sizeof(BsdfParts)==40);
    directions();
    distribution();
    double peak=0,reciprocity=0,sampleError=0,massError=0;
    unsigned seed=8713;
    constexpr int Y=288,X=544,N=90000;
    for(float c:{.01f,.11f,.31f,.63f,1.f}) for(float phi:{0.f,.87f}) {
        const V v=direction(c,phi);
        for(unsigned k:{51u,255u}) for(float a:{.31f,.83f}) {
            const auto m=woodSample(v,a,1,k,vec(1,0,0));
            double energy=0,mass=0,estimate=0,accepted=0;
            for(int j=0;j<Y;j++) for(int i=0;i<X;i++) {
                const double t=(j+.5)/Y,cell=4.*PI*t/(X*Y);
                const V l=direction(float(t*t),(i+.5f)*(2*PI/X));
                const auto e=evalBsdf(m,v,l);
                assert(std::isfinite(e.value.x) && e.value.x>=0 && e.pdf>=0);
                energy+=cell*e.value.x;
                mass+=cell*e.pdf;
                if(i%9==0) {
                    const auto b=evalBsdf(m,l,v);
                    const double x=e.value.x*v.z,y=b.value.x*l.z;
                    reciprocity=std::max(reciprocity,std::abs(x-y)/std::max(1.e-5,x+y));
                }
            }
            for(int i=0;i<N;i++) {
                V l;
                if(!sampleBsdf(m,v,seed,l) || l.z<=0.f) continue;
                const auto e=evalBsdf(m,v,l);
                assert(e.pdf>0 && std::isfinite(e.value.x));
                estimate+=e.value.x/(N*e.pdf);
                accepted+=1./N;
            }
            peak=std::max(peak,energy);
            sampleError=std::max(sampleError,std::abs(estimate-energy));
            massError=std::max(massError,std::abs(accepted-mass));
        }
    }
    const V wo=unit(vec(.6f,.4f,.7f)),wi=vec(-wo.x,wo.y,wo.z);
    const auto u=woodSample(wo,.52f,.4f,51,vec(1,0,0));
    const auto v=woodSample(wo,.52f,.4f,51,vec(0,1,0));
    const float ratio=evalBsdf(u,wo,wi).diffuse.x/evalBsdf(v,wo,wi).diffuse.x;
    std::printf("Peak white %.8f reciprocity %.8g sample %.7f mass %.7f contrast %.3f\n",
                peak,reciprocity,sampleError,massError,ratio);
    std::fflush(stdout);
    assert(peak>.8 && peak<1.005 && reciprocity<.00015 && sampleError<.013 && massError<.008 && ratio>2);
    std::puts("PASS wood cone, reciprocity, furnace, sampling and UV frame");
}
