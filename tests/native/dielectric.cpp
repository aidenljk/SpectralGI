// Independent deterministic visible-normal quadrature for the boundary energy table.
#include "../../native/bsdf.cuh"
#include "../../native/fresnel_lut.h"
#include <chrono>
#include <cstdio>

static float reference(float c,float a,float eta) {
    const V wo=vec(sqrtf(sat(1.f-c*c)),0.f,c);
    double sum=0;
    constexpr int N=16384;
    for(int i=0;i<N;i++) {
        const V h=sampleVisibleNormal(wo,a,(i+.5f)/N,float((i*20251)&(N-1))/N);
        const float nl=2.f*dot3(h,wo)*h.z-c;
        if(nl<=0.f) continue;
        const double ch=dot3(wo,h),e=double(eta),q=1.-(1.-ch*ch)/(e*e);
        const double s=e*sqrt(std::max(0.,q)),rs=(ch-s)/(ch+s),rp=(e*e*ch-s)/(e*e*ch+s);
        const double F=q<=0.?1.:.5*(rs*rs+rp*rp);
        sum+=F*(smithVis(nl,c,a*a)*4.f*nl*c/smithG1(c,a*a));
    }
    return float(sum/N);
}
static float testIndex(int k,unsigned& seed) {
    if(k>=3000) {
        // Close to index matching on both sides of the interface.
        const float delta=exp2f(-22.f+19.f*random01(seed));
        return (k&1)?1.f+delta:1.f-delta;
    }
    switch(k%6) {
        case 0: return 1.5f/1.3335f;
        case 1: return .25f+.75f*random01(seed);
        case 2: return .97f+.06f*random01(seed);
        case 3: return 1.f+2.f*random01(seed);
        case 4: return 1.f/1.3335f;
        default: return exp2f(6.f*random01(seed));
    }
}
int main() {
    using namespace boundaryLut;
    const auto start=std::chrono::steady_clock::now();
    const auto& lut=table();
    std::printf("bake %.2f ms %zu bytes\n",std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-start).count(),lut.size()*sizeof(lut.front()));
    double total=0,square=0;
    float worst=0,over=0,err=0;
    int count=0;
    unsigned seed=129919u;
    for(int k=0;k<6000;k++) {
        const float n=testIndex(k,seed);
        const float r=.045f+(k>=3000?.1f:.955f)*random01(seed),a=r*r;
        const float ct=sqrtf(sat(1.f-n*n));
        const float c=clampf((k%7==0)?random01(seed):ct+a*(random01(seed)*4.f-2.f),.0001f,1.f);
        const float E=reference(c,a,n);
        const float z=zIndex(n),y=yIndex(a);
        const float tv=lookup(xIndex(c,a,n),y,z);
        float avg=0.f;
        for(int i=0;i<512;i++) {
            const float u=(i+.5f)/512;
            avg+=u*lookup(xIndex(u,a,n),y,z)*(2.f/512.f);
        }
        const float value=E+tv*avg,delta=fabsf(value-1.f);
        const float energy=E+ALBEDO_CAP*tv*avg;
        total+=delta; square+=delta*delta; count++;
        if(delta>worst || energy>over || !std::isfinite(value)) {
            if(delta>.018f || energy>1.002f || !std::isfinite(value))
                std::printf("eta %.7f alpha %.6f c %.7f E %.7f white %.7f capped %.7f\n",n,a,c,E,value,energy);
            worst=std::max(worst,delta); over=std::max(over,energy);
        }
        if(!std::isfinite(value)) return 2;
        err=std::max(err,fabsf(avg-lookup(Cosines,y,z)));
    }
    std::printf("furnaces %d avg %.7f rms %.7f max %.7f maxEnergy %.7f maxMeanErr %.7f\n",
                count,total/count,sqrt(square/count),worst,over,err);
    if(over>1.002f || worst>.012f || err>.002f || total/count>.001f) return 1;
    std::puts("PASS dielectric energy, critical angles and directional lookup");
    return 0;
}
