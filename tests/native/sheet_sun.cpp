// g++ -std=c++17 -O2 tests/native/sheet_sun.cpp
// Independent radial integral, sampler CDF, all four orientations and
// an actual finite disc behind a falling sheet. No OptiX dependency.
#include "../../native/optics.cuh"
#include "../../native/sheet_sun.cuh"
#include <cassert>
#include <cstdio>

using namespace sunlight;
static float cdf(float q) {
    const float a=1.f+.5f*q;
    return 1.f-1.f/(a*a);
}
static float radial(const Disk& d,V w) {
    // Invert the 2x2 Gram matrix, independent of the cross-product PDF.
    const V a=w/dot3(d.center,w)-d.center;
    const float uu=dot3(d.u,d.u),uv=dot3(d.u,d.v),vv=dot3(d.v,d.v);
    const float x=dot3(a,d.u),y=dot3(a,d.v),det=uu*vv-uv*uv;
    const float u=(vv*x-uv*y)/det,v=(uu*y-uv*x)/det;
    return u*u+v*v;
}
int main() {
    unsigned seed=87;
    int bins[16]{};
    double mean=0,maxError=0,worstBin=0;
    int seen=0,hits=0,ordinary=0;
    unsigned offsets[2]={0,1};
    for(int i=0;i<256;++i) {
        const int axis=(i&1?1:2)*(i&2?-1:1);
        const Cascade c{3.f,-4.f,12.f,18.f,2.f,axis};
        const V face=vec(abs(axis)==1?axis:0,0,abs(axis)==2?axis/2:0);
        const V along=vec(fabsf(face.z),0,fabsf(face.x));
        const V p=vec(3,3+13*random01(seed),3)-face*(.03f+1.36f*random01(seed));
        const V l=unit(face*(.12f+random01(seed))+along*(random01(seed)-.5f)+vec(0,.14f+random01(seed),0));
        constexpr float ior=1.335f;
        Disk d{};
        assert(!sheet::predict(d,c,p,{},-l,1.f/ior));
        assert(!sheet::predict(d,c,p+face*2.f,{},l,1.f/ior));
        assert(sheet::predict(d,c,p,{},l,1.f/ior));
        const V flat=-solveInterface(-l,face,1.f,ior).refracted;
        assert(dot3(flat,d.center)>.99999f && sheet::density(d,-flat)==0.f);
        WaveField f{};
        f.count=WAVE_TRAINS; f.clock=24.f*random01(seed);
        f.falls={offsets,&c,1};
        const float gap=-cascade::outward(c,p,{});
        auto visible=[&](V wi) {
            const float sign=dot3(face,wi);
            if(sign<.02f) return false;
            const V q=p+wi*(gap/sign);
            if(!cascade::onSheet(c,q,face,{})) return false;
            const V n=waterNormal(face,q,1.f,f);
            const auto event=solveInterface(wi,-n,ior,1.f);
            V diff=event.refracted-l;
            return event.fresnel<1 && dot3(diff,diff)<.00470f*.00470f;
        };
        // Compare density to solid angle, integrating in r^2=t/(1-t)
        // with midpoint quadrature, an independent map to the tangent plane.
        constexpr int samples=4096;
        double mass=0;
        for(int j=0;j<samples;++j) {
            const float t=(j+.5f)/samples,r=sqrtf(t/(1.f-t));
            const float phi=2.f*PI*random01(seed);
            const V slope=d.center+(d.u*cosf(phi)+d.v*sinf(phi))*r;
            const V w=unit(slope);
            const float jac=PI*fabsf(dot3(d.center,cross3(d.u,d.v)))/
                (powf(dot3(slope,slope),1.5f)*(1-t)*(1-t));
            mass+=jac*sheet::density(d,w)/samples;
            const V guided=sheet::sample(d,seed);
            const float pdf=sheet::density(d,guided);
            assert(pdf>0 && std::isfinite(pdf));
            ++bins[std::min(15,int(16*cdf(radial(d,guided))))];
            hits+=visible(guided);
            const float z=2*random01(seed)-1,sz=sqrtf(1-z*z);
            ordinary+=visible(vec(sz*cosf(phi),z,sz*sinf(phi)));
            ++seen;
        }
        mean+=mass/256;
        maxError=std::max(maxError,std::abs(mass-1.));
    }
    for(int b:bins) worstBin=std::max(worstBin,std::abs(double(b)/seen-1./16));
    std::printf("mass %.9f max error %.8g, CDF %.7g, disc hits %d vs %d / %d\n",
        mean,maxError,worstBin,hits,ordinary,seen);
    std::fflush(stdout);
    assert(maxError<2.e-5 && worstBin<.0012 && hits>100 && hits>10*ordinary);
    std::puts("PASS oriented sheet solar proposal, finite emitter and sampler PDF");
}
