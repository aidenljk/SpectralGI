// Exercise the real Newton solve, balance weights and deferred visibility on
// the CPU definitions shared with the OptiX tile program. No scene or GPU.
#include "../../native/offline.cpp"
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <vector>

using namespace offline;

namespace {
constexpr float surfaceY=240.f;
constexpr unsigned liquid=3u;
const V eye={0.f,320.f,0.f};
const V hit={400.f,surfaceY,0.f};
const V up={0.f,1.f,0.f};
struct Plane {
    float y;
    bool collision;
    // Water and a flat submerged emitter with fixed facets.
    Hit closest(V o,V d,float tmax,bool) const {
        const bool first=o.y>surfaceY;
        const float t=((first?surfaceY:y)-o.y)/d.y;
        if((collision && !first) || t<0.f || t>tmax) return {-1.f};
        return {t,first?0u:2u,0u,0u};
    }
    float filmDensity(float,float) const { return 1.f; }
};
void check(bool ok,const char* what) {
    if(!ok) {
        std::fprintf(stderr,"FAIL %s\n",what);
        std::exit(1);
    }
}

ReconMem sample(Wavelengths w,bool collision) {
    ReconMem m{};
    m.rs.s0=hit;
    m.rs.face=up;
    m.rs.material=liquid;
    m.rs.clearArea=1.f;
    m.rs.b={0u,liquid,{liquid,0u}};
    m.rs.entrance={0u,0u};
    m.endpoint={0u,2u};
    InterfaceSide side;
    const auto f=interfaceSpectralN(unit(hit-eye),up,hit,liquid,m.rs.b,w.l[0],-1.f,side);
    check(side.tOk,"transmission");
    const V x=hit+f.refracted*2.5f;
    const Plane tracer{x.y,collision};
    SP beta;
    check(reconResolve(tracer,tracer,m,eye,x,collision,up,liquid,w,beta,false),"root family");
    m.acc=beta;
    reconValidate(tracer,m,eye);
    return m;
}
}

int main() {
    params={}; cpuOffline={}; params.offline=&cpuOffline;
    cpuOffline.strict=1;
    cpuOffline.volumes=1;
    cpuOffline.waterTurbidity=.03f;
    cpuOffline.waterDispersion=1;
    cpuOffline.reconnect=1;
    params.width=512; params.height=288;
    auto* c=params.camera;
    c[1]=eye.y;
    const auto d=unit(hit-eye);
    c[3]=d.x; c[4]=d.y; c[8]=1.f; c[9]=-d.y; c[10]=d.x;
    c[12]=.4f; c[13]=16.f/9.f;
    c[C_SUN+1]=1.f; c[C_TIME]=-1.f;
    c[C_CLOUD_BASE]=278.f; c[C_THICKNESS]=18.f;
    c[C_TURBIDITY]=3.f;
    std::vector<F4> sky(atmosphere::storage(true));
    params.sky.map=params.sky.columns=sky.data();
    for(int i=0;i<atmosphere::ONE_NM;++i)
        sky[atmosphere::EXTINCTION+i]={.045f*std::pow(360.f/(360.f+i),4.f),.025f,0.f,0.f};
    // Constant procedural noise and weather cells, with visible haze.
    std::vector<unsigned> volume(CLOUD_DIM*CLOUD_DIM*CLOUD_DIM,0x99999999u);
    std::vector<unsigned> chart(CLOUD_CHART*CLOUD_CHART,0x0020ffffu);
    params.sky.noise=volume.data(); params.sky.field=chart.data();
    params.sky.scale=.001f;
    unsigned count=0;
    float worst=0.f;
    for(int detailed=0;detailed<=1;++detailed)
    for(int volumeHit=0;volumeHit<=1;++volumeHit)
    for(int hero=0;hero<NW;++hero) {
        params.sky.detailed=detailed;
        Wavelengths w{};
        for(int i=0;i<NW;++i) {
            w.l[i]=410.f+90.f*((i+hero)%NW);
            w.pdf[i]=1.f;
        }
        c[C_FEATURES]=0.f;
        params.sky.cloud=0;
        const auto baseline=sample(w,volumeHit!=0);
        for(int test=0;test<6;++test) {
            const bool cloud=test==3 || test==4;
            const bool air=test==0 || test==3 || test==5;
            const bool horizon=test==1 || test==2 || test==5;
            c[C_FEATURES]=float((air?AERIAL_PERSPECTIVE:0u)|(horizon?LANDSCAPE_EXTENT:0u));
            c[C_HORIZON]=test==2?390.f:440.f;
            params.sky.cloud=cloud?1:0;
            const auto next=sample(w,volumeHit!=0);
            for(int k=0;k<NW;++k) {
                const auto sk=next.sk[k];
                const float L=std::sqrt(dot3(sk,sk));
                const float front=atmosphere::foreground(sk*(1.f/L),L,w,false).through.v[k];
                check(front>=0.f && front<.9999f,"nontrivial foreground");
                check(baseline.acc.v[k]>0.f,"visible branch");
                check(next.dens[k]==baseline.dens[k],"foreground must not change the sampling density");
                const float ratio=next.acc.v[k]/baseline.acc.v[k];
                const float err=std::fabs(ratio-front);
                if(!detailed && !volumeHit && !hero && !k)
                    std::printf("test=%d transfer=%.8g observed=%.8g\n",test,front,ratio);
                check(std::isfinite(err),"finite transfer");
                worst=std::max(worst,err);
                ++count;
            }
        }
    }
    std::printf("%u lane transfers, max absolute residual %.8g\n",count,worst);
    check(worst<2.e-6f,"reconnected and ordinary camera attenuation disagree");
}
