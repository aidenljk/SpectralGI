// CPU white-furnace and reciprocity checks on the same CUDA headers used by OptiX.
// g++ -std=c++17 -O2 -static tests/native/materials.cpp -o materials.exe
#include "../../native/bsdf.cuh"
#include <complex>
#include <cstdio>
#include <cstdlib>

static void check(bool ok,const char* name) {
    if (!ok) { std::fprintf(stderr,"FAIL %s\n",name); std::exit(1); }
}
static double reference(double c,double n,double k) {
    using C=std::complex<double>;
    const C eta(n,k), root=std::sqrt(eta*eta-(1.-c*c));
    return .5*(std::norm((c-root)/(c+root))+std::norm((eta*eta*c-root)/(eta*eta*c+root)));
}
static V direction(float z,float phi) {
    const float r=sqrtf(sat(1.f-z*z));
    return vec(r*cosf(phi),r*sinf(phi),z);
}

int main() {
    double worst=0, worstReciprocity=0;
    for (int m=230;m<238;++m) {
        for (int l=360;l<=830;l+=3) for (int a=0;a<=90;++a) {
            const V nk=opticalConstants(m,l);
            const float c=cosf(a*(PI/180.f));
            for(float n:{1.f,1.310f,1.3335f,1.51852f,2.f,4.f}) {
                const double f=conductorFresnel(sat(c),nk.x/n,nk.y/n);
                worst=std::max(worst,std::abs(f-reference(sat(c),nk.x/n,nk.y/n)));
                check(f>=0 && f<=1 && nk.z>0 && nk.z<1,"passive Fresnel");
            }
        }
    }
    std::printf("Worst Fresnel error against complex arithmetic %.9g\n",worst);
    check(worst<.00015,"complex Fresnel");
    check(opticalConstants(231,450).x>opticalConstants(231,650).x,"gold dispersion");
    check(labMetal(234).x>labMetal(234).z+.28f,"copper colour");
    check(labMetal(237).z>.9f,"silver reflectance");
    unsigned seed=76423u;
    double worstFurnace=0;
    for (float alpha : {.002025f,.015f,.08f,.22f,.43f,.7f,1.f}) {
        for (float cosine : {.04f,.18f,.52f,.95f,1.f}) {
            Bsdf m{};
            m.ng=m.ns=vec(0,0,1);
            m.f0=gray(1); m.response=255; m.alpha=alpha;
            const V wo=direction(cosine,0);
            m.pSpec=specularProbability(m,cosine);
            double total=0;
            constexpr int N=140000;
            for (int k=0;k<N;++k) {
                V wi;
                if(!sampleBsdf(m,wo,seed,wi)) continue;
                const BsdfEval e=evalBsdf(m,wo,wi);
                check(std::isfinite(e.pdf) && e.pdf>=0 && std::isfinite(e.value.x),"finite BSDF");
                if(e.value.x==0) continue;
                check(e.pdf>0 && e.diffuse.x==0,"proposal support");
                total+=e.value.x/e.pdf;
                if(k%23==0 && wi.z>.001f) {
                    const double f=e.value.x/wi.z, r=evalBsdf(m,wi,wo).value.x/cosine;
                    worstReciprocity=std::max(worstReciprocity,std::abs(f-r)/std::max(1.e-7,f+r));
                }
            }
            const double energy=total/N;
            std::printf("alpha %.5f nv %.2f energy %.6f\n",alpha,cosine,energy);
            worstFurnace=std::max(worstFurnace,std::abs(energy-1));
        }
    }
    std::printf("Worst energy error %.6g, relative reciprocity error %.6g\n",worstFurnace,worstReciprocity);
    check(worstFurnace<.012,"unit-reflectance white furnace");
    check(worstReciprocity<.00001,"reciprocity");
    std::puts("PASS conductor optics");
}
