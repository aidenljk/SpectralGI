#include "../../native/rainfall.h"
#include <cstdio>
#include <cassert>
using namespace sgi::rainfall;
int main() {
    double maxError=0;
    for(double R:{0.,.1,.5,1.,2.,5.,10.,15.,25.,50.,75.}) {
        Distribution drops(R);
        double total=0,prev=0;
        for(int i=0;i<4;++i) {
            auto band=drops.band(i);
            assert(band.speed>prev && band.speed<9.65f && band.probability>=0 && band.probability<=1);
            prev=band.speed;
            const double area=pi*band.radius*band.radius*band.probability;
            total+=area;
            double numeric=0;
            if (R>0) {
                const double step=(edges[i+1]-edges[i])/10000.;
                for(int j=0;j<10000;++j) {
                    double d=edges[i]+(j+.5)*step;
                    numeric+=step*8000.*std::exp(-4.1*std::pow(R,-.21)*d)*pi*.25e-6*d*d;
                }
            }
            maxError=std::max(maxError,std::abs(area-numeric)/std::max(1.e-25,numeric));
        }
        std::printf("%.2f mm/h: resolved %.8f m^-1\n",R,total);
    }
    std::printf("Maximum relative area error %.9f\n",maxError);
    assert(maxError < 1.e-6);
    std::puts("PASS drop distribution");
}
