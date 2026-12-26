#include "../../tools/spectrum/mie.h"
#include <cassert>
#include <cstdio>

// Independent values from scipy.special spherical_jn, spherical_yn,
// their derivatives and Legendre polynomials. Angle from the antisolar
// point, not from the forward direction.
int main() {
    using namespace mie;
    const double mu=-std::cos(41.75*pi/180);
    assert(std::abs(mie::index(546.1)-1.3348294028741934)<1.e-12);
    struct Expected { double x,m,total,phase; };
    for(auto e:{Expected{.2,1.33,.00017703636589325603,1.6222017242826573e-5},
                {4.3,1.5,4.359258902499379,.07356547579278103},
                {130.5,1.33,2.14660589493902,.06343886447381895},
                {7500.,1.33,2.0058326538768654,.09524765683223638}}) {
        const Sphere s(e.x,e.m);
        std::printf("size %.3f, Qsca %.11f, 41.75 deg %.11f\n",e.x,s.scatter,s.phase(mu));
        assert(std::abs(s.scatter/e.total-1)<1e-9);
        assert(std::abs(s.scatter-s.extinction)<1e-10);
        assert(std::abs(s.phase(mu)/e.phase-1)<1e-8);
        if(e.x>200) continue;
        constexpr int count=65536;
        double sum=0.;
        for(int i=0;i<count;i+=8) {
            double cosines[8],results[8];
            for(int j=0;j<8;++j) cosines[j]=std::cos((i+j+.5)*(pi/count));
            s.evaluate<8>(cosines,results);
            for(int j=0;j<8;++j) sum+=results[j]*std::sin((i+j+.5)*(pi/count));
        }
        double ratio=sum*(2*pi*pi/count)/e.total;
        std::printf("integral/Qsca %.9f\n",ratio);
        assert(std::abs(ratio-1)<2.e-6);
    }
    std::puts("PASS Mie");
}
