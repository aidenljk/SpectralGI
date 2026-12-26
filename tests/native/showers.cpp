// Independent droplet flux quadrature, laboratory scale, radial curvature,
// finite support, covered trough, time wrap and world-coordinate continuity.
#include "../../native/optics.cuh"
#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdio>

static Slopes disturbance(V p,const WaveField& f) {
    Slopes s{};
    rainRipples<true>(s,p,f);
    return s;
}
static float diff(Slopes a,Slopes b) { return hypotf(a.x-b.x,a.z-b.z); }

int main() {
    setvbuf(stdout,nullptr,_IONBF,0);
    double worst=0.;
    for(double rain:{.05,.1,.5,1.,2.,5.,10.,25.,50.,75.}) {
        constexpr int steps=60000;
        double flux=0.;
        for(int j=0;j<steps;++j) {
            const double d=(j+.5)*(6./steps);
            auto velocity=[](double d){return std::max(0.,9.65-10.3*std::exp(-.6*d));};
            const double I=std::pow(d/2.8,3.)*velocity(d)/velocity(2.8);
            flux+=std::exp(-4.1*std::pow(rain,-.21)*d)*velocity(d)*I*I;
        }
        flux*=8000.*6./steps;
        const double got=sgi::rainfall::Distribution(rain).impactPower();
        worst=std::max(worst,std::abs(got/flux-1.));
    }
    std::printf("peak variance error %.7g\n",worst);
    assert(worst<.0001);

    // Integrate the actual derivative of the height packet, from outside.
    for(float k:{176.f,192.f,200.f,208.f,224.f}) {
        double maxHeight=0.,distance=0.,value=0.;
        for(int i=26000;i>=0;i--) {
            const float x=.00001f*i;
            Slopes s{};
            shower::ring<true>(s,x,0.f,.8f,k,.0001f);
            value-=.00001*s.x;
            if(fabs(value)>maxHeight) { maxHeight=fabs(value); distance=x; }
            assert(std::isfinite(s.xx) && std::isfinite(s.zz) && s.z==0.f && s.xz==0.f && s.zx==0.f);
        }
        printf("k %.0f peak %.4f mm at %.2f cm\n",k,maxHeight*1000,distance*100);
        assert(distance>.115 && distance<.15 && maxHeight>.000087 && maxHeight<.000104);
        for(int t=0;t<=1024;t++) {
            Slopes s{};
            shower::ring<true>(s,.25f,0.f,t/1024.f,k,1.f);
            assert(s.x==0.f && s.xx==0.f);
        }
    }

    SurfaceColumn column{1,1,1,0};
    const SurfaceGrid grid{&column,1,1,0,0};
    for(float y:{.891f,1.f,1.109f}) assert(shower::receives(grid,vec(.5f,y,.5f)));
    column.roof=1.25f;
    for(float y:{.891f,1.f,1.109f}) assert(!shower::receives(grid,vec(.5f,y,.5f)));

    float c[CAMERA_FLOATS]{};
    c[C_FEATURES]=WATER_WAVES|PRECIPITATION; c[C_TIME]=33.5f;
    c[C_PRECIP]=1.f; c[C_THUNDER]=1.f; c[C_RAIN_SCALE]=0.f;
    assert(waterField(0,0,c,{}).rain==0);
    c[C_RAIN_SCALE]=1.f; c[C_PRECIP]=-1.f;
    assert(waterField(0,0,c,{}).rain==0);
    c[C_PRECIP]=1.f;

    // Rain on exposed puddles can stay on when the wind field is off.
    c[C_FEATURES]=PRECIPITATION|WET_SURFACES;
    assert(waterField(0,0,c,{}).rain>0);
    c[C_FEATURES]=WATER_WAVES|PRECIPITATION;
    auto a=waterField(29e6+.125,-28e6+.25,c,{});
    auto b=waterField(29e6+.125+1024,-28e6+.25-1024,c,{});
    assert(a.rain>4 && a.rain<4.5f);
    float rebase=0,timeStep=0,spatial=0;
    double rms=0.;
    const int count=8192;
    for(int i=0;i<count;++i) {
        const V p=vec(.125f*(i%128),1.f,.0625f*(i/128));
        a.clock=b.clock=std::nextafter(float(WEATHER_CYCLE),0.f);
        const auto left=disturbance(p,a);
        rebase=std::max(rebase,diff(left,disturbance(p-vec(1024,0,-1024),b)));
        a.clock=0;
        const auto centre=disturbance(p,a);
        timeStep=std::max(timeStep,diff(left,centre));
        rms+=centre.x*centre.x+centre.z*centre.z;
        // Cross the boundary between two neighbouring 25 cm cells.
        const V offset=vec(1.f/65536.f,0.f,0.f);
        spatial=std::max(spatial,diff(disturbance(p-offset,a),disturbance(p+offset,a)));
    }
    rms=sqrt(rms/count);
    printf("RMS %.5f rebase %.6g time wrap %.6g cell step %.6g\n",rms,rebase,timeStep,spatial);
    assert(rms>.025 && rms<.15 && rebase<1.e-6f && timeStep<.025f && spatial<.012f);
    puts("PASS rain flux, gravity-capillary field and exposed water");
}
