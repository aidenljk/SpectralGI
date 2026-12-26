// CPU quadrature, white furnace, sampler distribution and reciprocity.
#include "../../native/optics.cuh"
#include "../../native/graphics_eval.cuh"
static Params params{};
#define SG_GRAPHICS
#include "../../native/bsdf.cuh"
#include <chrono>
#include <cstdio>
#include <cstdlib>

static void require(bool ok,const char* name) {
    if(!ok) { std::fprintf(stderr,"FAIL %s\n",name); std::exit(1); }
}
static void set(V v) {
    static F4 code[2]={{float(graphics::Anisotropy),1,0,0},{}};
    code[1]={float(graphics::Constant),v.x,v.y,v.z};
    params.shaders.words=code;
    params.shaders.mask=1u<<graphics::Anisotropy;
}
static V direction(float z,float phi) {
    const float r=sqrtf(sat(1.f-z*z));
    return vec(r*cosf(phi),r*sinf(phi),z);
}
static Bsdf white(float alpha,V wo) {
    Bsdf m{};
    m.ng=m.ns=vec(0,0,1);
    m.response=255;
    m.f0=gray(1.f);
    m.alpha=alpha;
    m.pSpec=specularProbability(m,wo.z,wo);
    return m;
}

// A regular grid in solid angle, independent of the sampler and precomputation.
static double distributionCheck(V grain) {
    set(grain);
    const V wo=direction(.43f,1.04f);
    const Bsdf m=white(.36f,wo);
    double analytical[9]{},sampled[9]{};
    auto bucket=[](V wi) {
        return wi.z<=0?8:int(wi.x<0)+2*int(wi.y<0)+4*int(wi.z>.5f);
    };
    constexpr int Z=768,Phi=2048,Draws=524288;
    double energy=0;
    for(int i=0;i<Z;i++) for(int j=0;j<Phi;j++) {
        const V wi=direction((i+.5f)/Z,2*PI*(j+.5f)/Phi);
        auto e=evalBsdf(m,wo,wi);
        analytical[bucket(wi)]+=e.pdf*(2.*PI/(Z*Phi));
        energy+=e.value.x*(2.*PI/(Z*Phi));
    }
    require(std::abs(energy-1)<.006,"independent hemisphere integration");
    analytical[8]=1;
    for(int i=0;i<8;i++) analytical[8]-=analytical[i];
    unsigned seed=933917u;
    for(int i=0;i<Draws;i++) {
        V wi;
        const bool sampledRay=sampleBsdf(m,wo,seed,wi);
        sampled[sampledRay?bucket(wi):8]+=1./Draws;
    }
    double worst=0;
    for(int i=0;i<9;i++) worst=std::max(worst,std::abs(analytical[i]-sampled[i]));
    return worst;
}

int main() {
    const auto start=std::chrono::steady_clock::now();
    const auto& lut=brushedLut::table();
    std::printf("volume %zu bytes, generated %.3f s\n",lut.size()*sizeof(float),
        std::chrono::duration<double>(std::chrono::steady_clock::now()-start).count());
    double worst=0,reciprocity=0;
    int cases=0;
    for(float strength:{.15f,.53f,1.f}) for(float alpha:{.002025f,.018f,.065f,.22f,.43f,.68f,1.f})
        for(float mu:{.035f,.125f,.36f,.74f,1.f}) for(float phi:{0.f,.53f,1.57f}) {
            const V wo=direction(mu,phi);
            set(vec(strength,0,0));
            const Bsdf m=white(alpha,wo);
            const auto axes=brushed::axes(m);
            constexpr int N=32768;
            double energy=0;
            for(int i=0;i<N;i++) {
                // Stratify both proposal lobes instead of relying on the tiny
                // chance of drawing a diffuse sample on a polished conductor.
                const float u=(i+.5f)/N,r=float((i*20251)&(N-1))/N;
                const V h=sampleVisibleNormal(wo,axes.x,axes.y,u,r);
                V rays[]={h*(2*dot3(h,wo))-wo,direction(sqrtf(u),2*PI*r)};
                for(int l=0;l<2;l++) {
                    const V wi=rays[l];
                    if(wi.z<=0) continue;
                    const auto e=evalBsdf(m,wo,wi);
                    require(e.pdf>0 && std::isfinite(e.pdf) && std::isfinite(e.value.x),"pdf support");
                    energy+=double(e.value.x)/e.pdf*(l?1-m.pSpec:m.pSpec);
                    if(i%317==0) {
                        const double a=e.value.x/wi.z,b=evalBsdf(m,wi,wo).value.x/wo.z;
                        reciprocity=std::max(reciprocity,std::abs(a-b)/std::max(1.e-7,a+b));
                    }
                }
            }
            const double error=std::abs(energy/N-1);
            if(error>worst) {
                worst=error;
                std::printf("grain %.2f alpha %.5f angle %.2f cosine %.3f integral %.7f\n",
                    strength,alpha,phi,mu,energy/N);
            }
            cases++;
        }
    double pdf=0;
    for(V g:{vec(.3f,.1f,0),vec(.62f,-.8f,0),vec(0,1,0),vec(0,0,1)})
        pdf=std::max(pdf,distributionCheck(g));
    std::printf("%d furnaces, worst %.7f, reciprocity %.8g, sampling %.6f\n",cases,worst,reciprocity,pdf);
    require(worst<.006,"GGX energy");
    require(reciprocity<2.e-5,"reciprocity");
    require(pdf<.0035,"direction histogram");
    set(vec(1,0,0));
    const V z=vec(0,0,1);
    const Bsdf m=white(.22f,z);
    const auto a=evalBsdf(m,z,direction(.94f,0));
    const auto b=evalBsdf(m,z,direction(.94f,PI*.5f));
    require(b.value.x>10*a.value.x,"elongated cross-grain highlight");
    set(vec(-1,0,0));
    require(std::abs(evalBsdf(m,z,direction(.94f,0)).value.x-a.value.x)<1.e-5,"unoriented axis");
    std::puts("PASS brushed GGX");
}
