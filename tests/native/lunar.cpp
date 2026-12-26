#include "../../native/atmosphere/lunar_surface.h"
#include "../../native/dome.cuh"
#include <cassert>
#include <cstdio>
#include <filesystem>
#include <fstream>
#include <iterator>

int main() {
    auto file=std::filesystem::path(__FILE__).parent_path()/"../../src/main/resources/assets/spectralgi/lunar.bin";
    std::ifstream f(file,std::ios::binary);
    assert(f);
    std::vector<char> bytes(std::istreambuf_iterator<char>(f),{});
    lunar::Surface surface;
    surface.data=lunar::parse(bytes.data(),bytes.size());
    for(int error=0;error<3;++error) {
        auto bad=bytes;
        if(!error) bad[0]=0;
        if(error==1) bad.pop_back();
        if(error==2) bad[8]++;
        bool caught=false;
        try { lunar::parse(bad.data(),bad.size()); }
        catch(const std::invalid_argument&) { caught=true; }
        assert(caught);
    }
    constexpr int side=1577;
    for(int phase=0;phase<8;++phase) {
        const float* data=surface.profile(phase);
        assert(data==surface.profile(phase));
        const float maxWeight=*std::max_element(data,data+lunar::SIZE);
        const V axis=unit(vec(.71f,.67f,.21f));
        const auto disc=lunar::orient(axis,phase,data);
        const V east=color3(disc.east),north=color3(disc.north);
        assert(fabsf(dot3(axis,east))+fabsf(dot3(axis,north))+fabsf(dot3(east,north))<.000001f);
        assert(lunar::occulted(disc,axis) && !lunar::occulted(disc,east));
        double energy=0,moment=0,lit=0;
        int n=0;
        // Direction samples uniform in solid angle, independent of the
        // coverage rule used when constructing the surface.
        for(int i=0;i<side;++i) for(int j=0;j<side;++j) {
            const float x=(2.f*i+1)/side-1.f,y=(2.f*j+1)/side-1.f,r2=x*x+y*y;
            if(r2>1.f) continue;
            const float a=MOON_1MC*r2;
            const V d=axis*(1.f-a)+(east*x+north*y)*sqrtf((2.f-a)*MOON_1MC);
            const float l=lunar::profile(disc,d);
            assert(l>=0.f && l<=maxWeight*1.000001f && std::isfinite(l));
            // Far past the quarter-moon terminator a front-facing
            // slope is still in shadow from the terrain in front of it.
            if((phase==2 && x>.10f) || (phase==6 && x<-.10f)) assert(l==0.f);
            energy+=l;
            moment+=l*x;
            lit+=l>.01f;
            ++n;
        }
        const double fraction=lit/n;
        std::printf("%d integral %.7f centroid %+.5f lit %.5f\n",phase,energy/n,moment/energy,fraction);
        assert(std::abs(energy/n-1.)<.001);
        if(phase!=4) {
            double weight=0.,shift=0.;
            for(int i=0;i<MOON_CAPS;++i) {
                const float* p=data+lunar::SIZE+4*i;
                assert(p[0]*p[0]+p[1]*p[1]<=1.f && p[2]>0.f && p[3]>0.f);
                weight+=p[3];
                shift+=p[3]*p[0];
            }
            assert(std::abs(weight-1.)<1.e-5 && std::abs(shift-moment/energy)<.005);
        }
        if(phase>0 && phase<4) assert(moment<-.09*energy);
        if(phase>4) assert(moment>.09*energy);
        if(phase!=4) assert(std::abs(fraction-.5*(1+std::cos(phase*PI/4)))<.06);
    }
    std::puts("PASS lunar coverage, phase and integrated flux");
}
