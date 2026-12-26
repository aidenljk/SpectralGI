// Numerical checks of the joint exit-face / displacement distribution.
// Integrate in distance, independently of the GPU inverse CDF sampler.
#include "../../native/spectrum.cuh"
#include "../../native/slab.cuh"
#include "../../native/slab_grid.h"
#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdio>
using namespace diffusion;

struct Moments { double mass{},rank{},radius{}; };
static double maximumMassError,maximumCdfError;
static Moments check(unsigned id,float depth,float nm) {
    const double d=wavelengthScale(model(id).scale,nm);
    const double c=4.-std::exp(-1./d)-3.*std::exp(-1./(3.*d));
    const double target=partition(id,depth,nm);
    const float row=id==Ice || id==Packed ? ice_grid::row(id==Packed,depth) : 0.f;
    const Slab a{depth,id,false,row},b{depth,id,true,row};
    const auto fit=row?radiusFit(row,nm):RadiusFit{};
    constexpr int N=16384;
    double near=0.,total=0.;
    Moments farSide;
    for(int i=0;i<N;++i) {
        const double x=(i+.5)/N;
        double cdf=(4.-std::exp(-x/d)-3.*std::exp(-x/(3.*d)))/c;
        if(row) {
            const double y=std::expm1(-x/fit.scale)/std::expm1(-1./fit.scale);
            cdf=y*(fit.single+(1.-fit.single)*y);
        }
        const auto p=row?iceDistribution(float(x),fit):distribution(float(x),float(d));
        maximumCdfError=std::max(maximumCdfError,std::abs(p.cdf-cdf));
        const double u=response(a,nm,float(x),float(d)),v=response(b,nm,float(x),float(d));
        assert(u>=0. && v>=0. && std::abs(u+v-p.pdf)<3.e-6*p.pdf);
        near+=x*u;
        total+=u+v;
        farSide.mass+=v;
        farSide.radius+=v*x;
        farSide.rank+=v*cdf;
    }
    near/=total-farSide.mass;
    farSide.rank/=farSide.mass;
    farSide.radius/=farSide.mass;
    farSide.mass/=N;
    assert(std::abs(total/N-1.)<2.e-5 && std::isfinite(farSide.rank));
    // The signed order of the ranks also orders all monotone radial
    // moments for this profile. Thin ice can transmit more centrally.
    if(farSide.rank>.5001) assert(farSide.radius+1.e-5>=near);
    if(farSide.rank<.4999) assert(farSide.radius<=near+1.e-5);
    maximumMassError=std::max(maximumMassError,std::abs(farSide.mass/target-1.));
    return farSide;
}

int main() {
    for(int thick=16;thick<=256;thick++) for(bool packed:{false,true}) {
        const float row=ice_grid::row(packed,thick/256.f);
        for(float nm:{355.f,450.f,537.5f,540.f,589.f,610.f,680.f,690.f,820.f}) {
            const auto fit=radiusFit(row,nm);
            assert(fit.single>0 && fit.single<=1 && fit.scale>0 && fit.scale<.4f);
            for(int i=0;i<=255;i++) {
                const float u=i/255.f;
                const float r=iceRadius(u,fit);
                const auto p=iceDistribution(r,fit);
                assert(r>=0 && r<=1 && p.pdf>0 && std::isfinite(p.pdf));
                assert(std::abs(p.cdf-u)<1.e-6);
            }
        }
    }
    // Independent one-block-supported profiles of normally incident
    // photons at 400 nm. Check absolute width, not only the branch rank.
    const auto thinFit=radiusFit(ice_grid::row(false,.0625f),400.f);
    assert(std::abs(iceDistribution(.0578f,thinFit).cdf-.5f)<.045f);
    assert(std::abs(iceDistribution(.186f,thinFit).cdf-.9f)<.045f);
    const auto deepFit=radiusFit(ice_grid::row(false,1.f),400.f);
    assert(std::abs(iceDistribution(.1729f,deepFit).cdf-.5f)<.045f);
    assert(std::abs(iceDistribution(.6036f,deepFit).cdf-.9f)<.045f);
    for(auto id:{Snow,Powder,Packed,Ice})
        for(int j=1;j<=16;++j)
            for(float nm:{360.f,451.f,470.f,510.f,545.5f,610.f,650.f,700.f,830.f})
                check(id,j/16.f,nm);
    const auto thin=check(Ice,.0625f,550.f);
    const auto blue=check(Ice,1.f,550.f);
    const auto white=check(Snow,.25f,550.f);
    std::printf("max relative transmission error %.7g, max CDF error %.7g, "
                "mean far ranks %.6f %.6f %.6f\n",maximumMassError,maximumCdfError,
                thin.rank,blue.rank,white.rank);
    assert(maximumMassError<.0005 && maximumCdfError<1.e-6);
    assert(thin.rank>.45 && thin.rank<.48 && blue.rank>.8 && white.rank>.9);
    std::puts("PASS slab mass, furnace, rank and first radial moments");
}
