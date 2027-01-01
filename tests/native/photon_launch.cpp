#include "../../native/live/photon_launch.cuh"
#include <cassert>
#include <cstdio>
#include <initializer_list>

static double verify(int n,float focus,float amount) {
    constexpr float span=36.f;
    float end=-span*.5f;
    double covered=0,first=0,second=0;
    for(int i=0;i<n;i++) {
        using photonLaunch::sample;
        const auto begin=sample(i,n,0.f,focus,span,amount);
        const auto mid=sample(i,n,.5f,focus,span,amount);
        const auto last=sample(i,n,1.f,focus,span,amount);
        assert(begin.pitch>0 && begin.pitch==mid.pitch && mid.pitch==last.pitch);
        assert(begin.offset<mid.offset && mid.offset<last.offset);
        assert(fabsf(end-begin.offset)<8e-6f);
        assert(fabsf((last.offset-begin.offset)-mid.pitch)<8e-6f);
        if(n<128 || amount<=0) {
            assert(mid.offset==((i+.5f)/n-.5f)*span);
            assert(mid.pitch==span/n);
        } else if(amount==1.f && fabsf(focus)<=7.f) {
            const bool core=fabsf(mid.offset-focus)<5.f;
            assert(core ? mid.pitch<.55f*span/n : mid.pitch>1.4f*span/n);
            assert(mid.pitch<1.7f*span/n);
        }
        end=last.offset;
        const double w=mid.pitch,u=mid.offset;
        covered+=w;
        first+=w*u;
        second+=w*(u*u+w*w/12);
    }
    assert(fabs(end-span*.5)<8e-6);
    assert(fabs(covered-span)<6e-6);
    assert(fabs(first)<.00012);
    assert(fabs(second-span*span*span/12.)<.002);
    return covered;
}

int main() {
    using photonLaunch::waterFocus;
    SurfaceColumn wet[2]{};
    wet[0].water=85.f;
    wet[1].water=60.f;
    SurfaceGrid grid{};
    const V left=vec(-42.4f,69.f,53.f),right=left+vec(1,0,0);
    assert(waterFocus(grid,60.f,right)==0);
    grid.columns=wet; grid.width=2; grid.height=1;
    grid.x=-43.f; grid.z=53.f; grid.pool=85.f;
    grid.levels=SurfaceGrid::Dry;
    assert(waterFocus(grid,85.f,left)==0);
    grid.levels=SurfaceGrid::Flat;
    assert(waterFocus(grid,87.f,right)==1);
    assert(waterFocus(grid,89.f,left)==1);
    assert(waterFocus(grid,76.f,left)==0);
    assert(waterFocus(grid,94.f,left)==0);
    grid.levels=SurfaceGrid::Mixed;
    assert(waterFocus(grid,62.f,left)==0);
    assert(waterFocus(grid,62.f,right)==1);
    assert(waterFocus(grid,62.f,right+vec(2,0,0))==0);
    int trials=0;
    float prior=0;
    for(int i=0;i<=4096;++i) {
        const float h=i/4096.f;
        const float a=photonLaunch::strength(h);
        assert(a>=prior && a<=1.f);
        if(h<=.37f) assert(a==0.f);
        if(h>=.71f) assert(a==1.f);
        assert(photonLaunch::proximity(7.5f+h)==0.f);
        assert(photonLaunch::proximity(5.f*h)==1.f);
        const float dist=5.f+2.5f*h;
        const float near=photonLaunch::proximity(dist);
        assert(near>=0 && near<=1.f && near>=photonLaunch::proximity(dist+.001f));
        prior=a;
    }
    for(int n:{1,16,64,127,128,129,191,255,256,288,319,320,321,512,768,1024,2048})
        for(int p=-80;p<=80;++p) {
            for(float h:{.15f,.32f,.38f,.42f,.5f,.63f,.71f,1.f}) {
                const float amount=photonLaunch::strength(h);
                const double x=verify(n,p*.25f,amount);
                const double z=verify(n,-p*.16f,amount);
                assert(fabs(x*z-36.*36.)<4e-4);
                ++trials;
            }
        }
    std::printf("Photon launch: %d area, moment and seam checks passed\n",trials);
}
