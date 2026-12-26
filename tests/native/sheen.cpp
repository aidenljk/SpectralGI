// Independent integration in solid angle. The analytic azimuth
// average in tools/materials/sheen.py is deliberately not used here.
#include "../../native/bsdf.cuh"
#include <cassert>
#include <cmath>
#include <cstdio>

static V direction(float z,float phi) {
    const float r=sqrtf(sat(1.f-z*z));
    return vec(r*cosf(phi),r*sinf(phi),z);
}
static Bsdf sample(float alpha,float coverage,float pigment,float f0,float mu,unsigned coat=0) {
    Bsdf m{};
    m.ns=m.ng=vec(0,0,1);
    m.alpha=alpha;
    m.f0=gray(f0);
    m.diffuse=gray(pigment);
    m.granular=true;
    m.layer.share=-coverage;
    m.coat=coat;
    m.pSpec=specularProbability(m,mu);
    return m;
}

struct Result { double energy,glint,mass; };
static Result integrate(const Bsdf& m,V wo,int ny,int nx) {
    Result out{};
    for(int j=0;j<ny;j++) {
        const double t=(j+.5)/ny,cell=2*t*2*PI/(ny*nx);
        for(int i=0;i<nx;i++) {
            const V wi=direction(float(t*t),(i+.5f)*(PI/nx));
            const auto e=evalBsdf(m,wo,wi);
            assert(e.value.x>=0 && e.diffuse.x>=0 && e.value.x>=e.diffuse.x && e.pdf>0);
            out.energy+=cell*e.value.x;
            out.glint+=cell*(e.value.x-e.diffuse.x);
            out.mass+=cell*e.pdf;
        }
    }
    return out;
}
int main() {
    static_assert(sizeof(Bsdf)==64,"cached size");
    unsigned seed=712635;
    double maxError=0,reciprocity=0,peak=0,white=0,maxSample=0,maxMass=0;
    for(float width:{.08f,.29f,.47f,.73f,.91f,1.f}) {
        for(float c:{.003f,.015f,.05f,.11f,.23f,.39f,.67f,1.f}) {
            V v=direction(c,0);
            auto m=sample(width*width,1,1,.04f,c);
            const auto q=integrate(m,v,160,256);
            const float fit=sheen::directional(sheen::width(m.alpha),c);
            maxError=std::max(maxError,std::abs(fit-q.glint));
            white=std::max(white,std::abs(q.energy-1));
        }
    }
    std::printf("White furnace %.8f directional fit %.8f\n",white,maxError);
    std::fflush(stdout);
    assert(white<.0003 && maxError<.0003);
    // Mixtures with a regular substrate and a partial water layer.
    for(float coverage:{.36f,.88f,1.f}) for(int coat:{0,119}) {
        for(float c:{.019f,.08f,.33f,.69f,1.f}) {
            V v=direction(c,0);
            auto m=sample(.79f,coverage,.7f,.04f,c,coat);
            const auto q=integrate(m,v,192,288);
            constexpr int samples=1<<16;
            int accepted=0;
            double sum=0;
            for(int i=0;i<samples;i++) {
                V l;
                if(!sampleBsdf(m,v,seed,l)) continue;
                const auto e=evalBsdf(m,v,l);
                if(l.z<=0.f) {assert(e.value.x==0.f);continue;}
                ++accepted;
                assert(e.pdf>0 && e.value.x>=0 && std::isfinite(e.value.x));
                const float reverse=evalBsdf(m,l,v).value.x;
                const double x=double(e.value.x)*v.z,y=double(reverse)*l.z;
                reciprocity=std::max(reciprocity,std::abs(x-y)/std::max(1.e-6,x+y));
                sum+=e.value.x/e.pdf;
            }
            maxSample=std::max(maxSample,std::abs(sum/samples-q.energy));
            maxMass=std::max(maxMass,std::abs(double(accepted)/samples-q.mass));
            peak=std::max(peak,q.energy);
        }
    }
    std::printf("Mixtures: energy %.7f PDF %.7f reciprocity %.7g peak %.7f\n",maxSample,maxMass,reciprocity,peak);
    std::fflush(stdout);
    assert(maxSample<.015 && maxMass<.012 && reciprocity<.0004 && peak<=1);
    std::puts("PASS microflake pile");
}