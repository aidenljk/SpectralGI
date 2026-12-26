// Independent detector samples of a reflected disk own only the
// sky-boundary contribution. The eye segment still filters that term.
#include "../../native/optics.cuh"
#include "../../native/spectrum.cuh"
#include "../../native/graphics_eval.cuh"
#include <vector>
#include <ctime>
static Params params{};
#include "../../native/scene.cuh"
#include "../../native/offline.cuh"
#include "../../native/transport/key_images.cuh"
#include <cassert>
#include <cstdio>

namespace {
struct Pool {
    Hit closest(V o,V d,float,bool,bool) const {
        return {d.y<0.f?-o.y/d.y:-1.f,0u,0u,0u};
    }
};
constexpr int mid=8192;
constexpr int width=2*mid+1;
constexpr unsigned pixel=mid*width+mid;

V reflected(int count) {
    return keyImages::integrate<true>(Pool{},mid,mid,pixel,13u,count);
}
}

int main() {
    OfflineParams off{};
    params.offline=&off;
    off.seed=137;
    off.strict=1;
    off.waterGuide=11;
    off.waterDispersion=1;
    off.filterRadius=.5f;
    params.width=params.height=width;
    Quad tile{};
    tile.material=3u;
    tile.v[1].z=1.f; tile.v[2].x=1.f; tile.v[2].z=1.f; tile.v[3].x=1.f;
    const Quad* sections[]={&tile};
    params.sections=sections;
    const SurfaceColumn column{};
    params.waves.surface.columns=&column;
    params.waves.surface.width=params.waves.surface.height=1;
    params.waves.surface.levels=SurfaceGrid::Flat;
    auto* c=params.camera;
    c[1]=64.f; c[3]=sqrtf(15.f/16.f); c[4]=-.25f;
    c[8]=1.f; c[9]=-c[4]; c[10]=c[3];
    c[12]=.5f; c[13]=1.f;
    c[C_SUN]=c[3]; c[C_SUN+1]=-c[4]; c[C_TIME]=-1.f;
    c[C_TURBIDITY]=3.f;
    std::vector<F4> sky(atmosphere::storage(true),F4{1,1,1,1});
    params.sky.map=params.sky.columns=sky.data();
    params.sky.width=params.sky.height=1;
    for(int i=0;i<atmosphere::ONE_NM;++i)
        sky[atmosphere::EXTINCTION+i]={.12f*std::pow(360.f/(360.f+i),4.f),.09f,0.f,0.f};
    const auto samples=keyImages::samples(mid,mid);
    assert(samples.water>0 && !samples.direct);
    constexpr int count=32;
    const V baseline=reflected(count);
    assert(luminance(baseline)>0.f);
    c[C_FEATURES]=LANDSCAPE_EXTENT;
    c[C_HORIZON]=400.f;
    const V clear=reflected(count);
    c[C_HORIZON]=sqrtf(15.f)*64.f/.91f; // half opacity at the central ray
    const V half=reflected(count);
    c[C_HORIZON]=120.f;
    const V dark=reflected(count);
    c[C_FEATURES]=AERIAL_PERSPECTIVE;
    const V air=reflected(count);
    c[C_FEATURES]=0.f;
    c[C_CLOUD_BASE]=278.f; c[C_THICKNESS]=18.f; c[1]=320.f;
    std::vector<unsigned> volume(CLOUD_DIM*CLOUD_DIM*CLOUD_DIM,0x99999999u);
    std::vector<unsigned> chart(CLOUD_CHART*CLOUD_CHART,0x0020ffffu);
    params.sky.noise=volume.data(); params.sky.field=chart.data();
    params.sky.scale=.001f;
    params.sky.cloud=1;
    const V cloudy=reflected(count);
    const V d=vec(c[3],c[4],0.f);
    const float expected=atmosphere::foreground(d,-c[1]/d.y,balancedPacket(.5f),false).through.v[0];
    const float inv=1.f/luminance(baseline);
    std::printf("water image ratios: clear %.6f half %.6f cutoff %.6f air %.6f cloud %.6f / %.6f\n",
                inv*luminance(clear),inv*luminance(half),inv*luminance(dark),inv*luminance(air),
                inv*luminance(cloudy),expected);
    std::fflush(stdout);
    assert(expected>0.f && expected<.95f);
    assert(fabsf(inv*luminance(cloudy)-expected)<.001f);
    assert(luminance(clear)==luminance(baseline));
    assert(fabsf(inv*luminance(half)-.5f)<.003f);
    assert(maximum(dark)==0.f && maximum(-dark)==0.f);
    assert(luminance(air)>0.f && luminance(air)<.999f*luminance(baseline));
}
