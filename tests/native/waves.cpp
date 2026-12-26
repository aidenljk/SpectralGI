// Independent finite differences on the exact code used by the PT and the Newton solve.
#include "../../native/optics.cuh"
#include "../../native/surface_grid.h"
#include <cstdio>
#include <cassert>

static float error(V a,V b) { V d=a-b; return sqrtf(dot3(d,d)); }
static Quad sheet(float x0,float x1,float y,float z0,float z1,unsigned material) {
    return {{{x0,y,z0},{x0,y,z1},{x1,y,z1},{x1,y,z0}},material};
}
int main() {
    weather::SurfaceTile pool,cover;
    pool.add(sheet(-11,11,1,-11,11,3));
    cover.add(sheet(0,4,4,0,3,0));
    weather::SurfaceAtlas map;
    map.begin(-16,-16,32);
    map.merge(0,0,0,pool);
    map.merge(0,0,0,cover);
    map.finish();
    auto grid=map.view(0,0,map.data.data());
    assert(grid.levels==SurfaceGrid::Flat && grid.pool==1.f);
    assert(pool.hasWater && !cover.hasWater);
    {
        weather::SurfaceAtlas a;
        a.begin(-16,-16,32);
        a.merge(0,0,0,cover);
        a.finish();
        assert(a.view(0,0,a.data.data()).levels==SurfaceGrid::Dry);
        weather::SurfaceTile shallows;
        shallows.add(sheet(7,9,3,2,9,3));
        a.begin(-16,-16,32);
        a.merge(0,0,0,pool);
        a.merge(0,0,0,shallows);
        a.finish();
        const auto raised=a.view(7,-32,a.data.data());
        assert(raised.levels==SurfaceGrid::Mixed && raised.pool==1.f);
        assert(raised.columns[columnAt(raised,vec(1,3,35))].water==3.f);
    }
    assert(!openToRain(grid,vec(2,1,1)) && openToRain(grid,vec(2,4,1)));
    assert(openToRain(grid,vec(-3,1,0)));
    assert(waveExposure(grid,vec(-6,1,-4)).x>waveExposure(grid,vec(-10,1,-4)).x);
    assert(waveExposure(grid,vec(2,1,1)).x==0.f);

    float cam[CAMERA_FLOATS]{};
    cam[C_FEATURES]=WATER_WAVES; cam[C_TIME]=30123.75f; cam[C_PRECIP]=.86f;
    cam[C_WIND]=.76f; cam[C_SPEED]=6.f; cam[C_SWELL]=1.2f;
    cam[C_WAKE_COUNT]=1;
    cam[C_WAKES]=-2.4f; cam[C_WAKES+1]=1; cam[C_WAKES+2]=.62f; cam[C_WAKES+3]=.46f; cam[C_WAKES+4]=2.f;
    auto wet=waterField(0,0,cam,grid);
    cam[C_TIME]+=WEATHER_DAY;
    auto nextDay=waterField(0,0,cam,grid);
    assert(wet.clock==nextDay.clock);
    for(int k=0;k<7;k++) assert(wet.legacy[k]==nextDay.legacy[k]);
    for(int k=0;k<WAVE_TRAINS;k++) assert(wet.train[k].w==nextDay.train[k].w);
    cam[C_TIME]-=WEATHER_DAY;
    cam[C_PRECIP]=0.f;
    auto dry=waterField(0,0,cam,grid);
    float worst=0,variance=0,bias=0,bank=0;
    int count=0;
    for(int i=0;i<24000;++i) {
        const float x=float(hash32(2*i)&65535u)/65536.f*9.f-4.5f, z=float(hash32(2*i+1)&65535u)/65536.f*9.f-4.5f;
        const V p=vec(x,1.f,z);
        const V n=i%2?unit(vec(-.25f,1.f,.08f)):vec(0,1,0);
        V nx,nz;
        V a=waterNormalD(n,p,1,wet,nx,nz), b=waterNormal(-n,p,1,wet);
        assert(error(a,-b)<1.e-6f && std::abs(dot3(a,a)-1.f)<3.e-6f);
        const V c=waterNormal(n,p,1,dry);
        if (!openToRain(grid,p)) assert(error(a,c)<1.e-6f);
        else variance+=error(a,c);
        // Omit cells at shadow boundaries where rainfall is deliberately discontinuous.
        if (std::abs(x-std::round(x))<.002f || std::abs(z-std::round(z))<.002f) continue;
        // At 224 rad/m a two-point stencil visibly attenuates the
        // measured curvature. Use the fourth-order symmetric stencil
        // and an exact binary step in these camera-relative coordinates.
        constexpr float h=1.f/2048.f;
        auto fd=[&](V d) {
            auto difference=[&](V v){return waterNormal(n,p+v,1,wet)-waterNormal(n,p-v,1,wet);};
            return (difference(d)*8.f-difference(d*2.f))/(12.f*h);
        };
        float diff=std::max(error(fd(vec(h,0,0)),nx),error(fd(vec(0,0,h)),nz));
        assert(std::isfinite(diff));
        worst=std::max(worst,diff);
        bias+=diff; ++count;
        if (n.x!=0) bank+=dot3(a,n);
    }
    std::printf("wave Jacobian %d points mean %.6f max %.6f; rain %.6f slope alignment %.5f\n",
        count,bias/count,worst,variance/24000,2*bank/count);
    assert(bias/count<.002f && worst<.04f && variance/24000>.004f && 2*bank/count>.95);
    // Far world: equivalent points at two local origins, a sloped surface and active rain.
    cam[C_WAKE_COUNT]=0; cam[C_PRECIP]=1;
    const auto a=waterField(29e6,-28e6,cam,{}), b=waterField(29e6+1024,-28e6-1024,cam,{});
    float maxRebase=0;
    for (int i=0;i<100;++i) {
        const V n=unit(vec(.33f,1,.5f)), p=vec(.0625f*i,2.f,-.15625f*i);
        maxRebase=std::max(maxRebase,error(waterNormal(n,p,1,a),waterNormal(n,p-vec(1024,0,-1024),1,b)));
    }
    std::printf("max change under 1024-block origin shift %.7f\n",maxRebase);
    assert(maxRebase<.001f);
    // Unresolved wave energy lives in the width of the distant lobe.
    // Walk each phase through a different Fourier frequency. Their cross
    // terms then integrate to zero, independent of the eye's elevation.
    cam[C_PRECIP]=0;
    auto open=waterField(0,0,cam,{});
    double total=0;
    for (auto w:open.train) total+=.5*(w.x*w.x+w.y*w.y)*w.z*w.z;
    double maxEnergy=0;
    for(float span:{0.f,.0004f,.003f,.03f,.1f}) for(float h:{.1f,32.f,200.f}) {
        double resolved=0;
        const V p=vec(0,0,0),eye=vec(213,h,-127);
        for(int i=0;i<128;i++) {
            for(int j=0;j<WAVE_TRAINS;++j) open.train[j].w=(i*(j+1))*(2.f*PI/128);
            float alpha=.046f;
            const V n=distantWaves(p,eye,span,open,alpha);
            assert(alpha>=.046f && n.y>0.f);
            if(span==0.f) assert(error(n,waterNormal(vec(0,1,0),p,1,open))<2.e-6);
            const double slopes=(n.x*n.x+n.z*n.z)/(n.y*n.y);
            resolved+=slopes+(alpha*alpha-.046f*.046f)/std::log(2.);
        }
        maxEnergy=std::max(maxEnergy,std::abs(resolved/(128*total)-1.));
    }
    std::printf("maximum relative slope energy residual %.8f\n",maxEnergy);
    assert(maxEnergy<.00001);
    std::puts("PASS slopes, wave Jacobians, shelter, floating origin and footprint");
}
