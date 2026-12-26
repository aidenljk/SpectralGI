// Water film. Integrate f*cos and the *sampled* hemisphere probability independently of VNDF sampling.
#include "../../native/bsdf.cuh"
#include <algorithm>
#include <cstdio>
#include <cstdlib>
static V dir(float u,float p) {
    float r=sqrtf(sat(1.f-u*u));
    return vec(r*cosf(p),r*sinf(p),u);
}
int main() {
    unsigned seed=169;
    double worst=0, worstPdf=0, asymmetry=0, maximumEnergy=0;
    int count=0;
    for (float v:{.14f,.48f,.96f}) for (int level:{0,70,178,255}) {
        const V wo=dir(v,.0f);
        Bsdf b{};
        b.ns=b.ng=vec(0,0,1); b.diffuse=gray(.88f); b.f0=gray(.04f);
        b.alpha=.64f; b.coat=level;
        b.pSpec=specularProbability(b,v);
        double target=0,prob=0,estimate=0,sampled=0;
        // Use a non-uniform polar grid centred at the mirror direction; narrow grazing
        // peaks must not fall between quadrature points. Integrate over the full hemisphere.
        const Frame near=frameOf(vec(-wo.x,-wo.y,wo.z));
        const int A=750,B=704,N=500000;
        for(int i=0;i<A;i++) {
            const double a=(i+.5)/A,theta=double(PI)*a*a;
            const float r=sin(theta),z=cos(theta);
            const double jac=2.0*PI*2.0*PI*a*r/(A*B);
            for(int j=0;j<B;j++) {
                const float phi=(j+.5f)*(2.f*PI/B);
                const V wi=unit(toWorld(near,vec(r*cosf(phi),r*sinf(phi),z)));
                if(wi.z<=0.f) continue;
                const auto e=evalBsdf(b,wo,wi);
                const auto q=evalBsdf(b,wi,wo);
                const double m=e.value.x*v,n=q.value.x*wi.z;
                if (!std::isfinite(m+n+e.pdf) || std::min({m,n,double(e.pdf)})<0) return 1;
                asymmetry=std::max(asymmetry,std::abs(m-n)/(1e-5+std::max(m,n)));
                target+=jac*e.value.x; prob+=jac*e.pdf;
            }
        }
        for(int i=0;i<N;i++) {
            V wi;
            if(!sampleBsdf(b,wo,seed,wi) || wi.z<=0.f) continue;
            const auto e=evalBsdf(b,wo,wi);
            if (!(e.pdf>0)) return 2;
            estimate+=e.value.x/e.pdf;
            ++sampled;
        }
        maximumEnergy=std::max(maximumEnergy,target);
        worst=std::max(worst,std::abs(target-estimate/N));
        worstPdf=std::max(worstPdf,std::abs(prob-sampled/N));
        ++count;
    }
    std::printf("%d cases: maximum hemispherical energy %.6f, MC error %.6f, probability error %.6f, reciprocity %.8f\n",
                count,maximumEnergy,worst,worstPdf,asymmetry);
    if(maximumEnergy>1.0001 || worst>.006 || worstPdf>.005 || asymmetry>.0001) return 3;
    std::puts("PASS water coating");
}
