// Terrain response, shader gating and floating-origin checks without a GPU.
#include "../../native/optics.cuh"
#include "../../native/spectrum.cuh"
#include "../../native/graphics_eval.cuh"
#include "../../native/surface_grid.h"
#include "../../native/rain_storage.cuh"
static Params params{};
#include "../../native/scene.cuh"
#include <cassert>
#include <cstdio>

namespace {
using namespace weather;
constexpr int n=9;
constexpr int center=4*n+4;
SurfaceColumn land(float y) { return {y,empty,0.f,y}; }
SurfaceColumn lake(float y) { return {y,y,1.f,y-3}; }

void mass() {
    std::vector<SurfaceColumn> cells(n*n,land(5.f));
    std::vector<unsigned char> q;
    runoff::settle(cells,n,q);
    for(int x:q) assert(x==64);
    // An isolated one-block rise has four downhill outlets. Integrate
    // the unquantized response and check the full grid for mass balance.
    std::vector<float> h((n+2)*(n+2),runoff::unknown);
    std::vector<unsigned short> a(h.size(),0),b(h.size(),0);
    cells[center]=land(6.f);
    for(int z=0;z<n;z++) for(int x=0;x<n;x++) {
        const int i=(z+1)*(n+2)+x+1;
        h[i]=cells[n*z+x].roof;
        a[i]=1;
    }
    for(int step=1;step<=3;step++) {
        int sum=0;
        for(int z=0;z<n;z++) for(int x=0;x<n;x++) {
            const int i=(z+1)*(n+2)+x+1;
            b[i]=runoff::advance(h.data(),a.data(),i,n+2);
            assert(b[i]>0);
            sum+=b[i];
        }
        assert(sum==n*n*(1<<(4*step)));
        a.swap(b);
    }
    runoff::settle(cells,n,q);
    assert(q[center]==1 && q[center+1]>64);
    for(int z=0;z<n;z++) for(int x=0;x<n;x++) {
        assert(q[n*z+x]==q[n*x+z] && q[n*z+x]==q[n*z+n-x-1]);
        assert(q[n*z+x]==runoff::pack(a[(z+1)*(n+2)+x+1]));
    }

    cells[center]=land(4.f);
    runoff::settle(cells,n,q);
    assert(q[center]>150 && q[center+1]<64);
    cells[center]=land(2.f);
    runoff::settle(cells,n,q);
    assert(q[center]==64 && q[center+1]<64);
    cells[center]=lake(5.f);
    runoff::settle(cells,n,q);
    assert(q[center]==0 && q[center+1]<64);
    cells[center]=lake(6.f);
    runoff::settle(cells,n,q);
    assert(q[center]==0 && q[center+1]==64);
    cells[center]={empty,empty,0.f,empty};
    runoff::settle(cells,n,q);
    assert(q[center]==0 && q[center+1]==64);
}

void shading() {
    SurfaceAtlas atlas;
    atlas.begin(-128,80,n);
    std::fill(atlas.data.begin(),atlas.data.end(),land(5.f));
    atlas.data[center]=land(4.f);
    std::vector<unsigned char> q;
    runoff::settle(atlas.data,n,q);
    auto& grid=params.waves.surface;
    grid=atlas.view(-128,80,atlas.data.data());
    const V p=vec(4.5f,4.f,4.5f);
    assert(wet::storage(grid,p)==1.f);
    grid.retained=q.data();
    const float expected=q[center]*(1.f/64.f);
    assert(wet::storage(grid,p)==expected);
    // An adjacent terrace at a different elevation must not pull
    // down the interpolated depth next to the wall.
    assert(fabsf(wet::storage(grid,p+vec(.49f,0.f,.42f))-expected)<1.e-5f);
    assert(wet::storage(grid,p+vec(0.f,1.f,0.f))==1.f);
    assert(wet::storage(grid,p+vec(100.f,0.f,0.f))==1.f);
    const V edge=vec(6.f,5.f,4.5f);
    const float mid=wet::storage(grid,edge);
    assert(mid==(q[center+1]+q[center+2])*(1.f/128.f));
    assert(fabsf(wet::storage(grid,edge+vec(.0001f,0.f,0.f))-mid)<.001f);
    grid=atlas.view(0,0,atlas.data.data());
    grid.retained=q.data();
    assert(wet::storage(grid,p+vec(-128,0,80))==expected);
    grid=atlas.view(-128,80,atlas.data.data());
    grid.retained=q.data();

    params.camera[C_WET]=.65f;
    auto material=[&](V point,bool leaf=false,bool metal=false){
        Surface s{};
        s.point=point;
        s.albedo=gray(.6f);
        s.ns=s.ng=vec(0,1,0);
        s.leaf=leaf; s.metal=metal;
        wet::apply(s,32u<<16,.4f,.7f);
        return s;
    };
    const auto basin=material(p);
    grid.retained=nullptr;
    const auto flat=material(p);
    grid.retained=q.data();
    assert(basin.coat>flat.coat && basin.albedo.x<=flat.albedo.x);
    assert(!material(p-vec(0,1,0)).coat && !material(p,false,true).coat);
    auto leaf=material(p,true);
    assert(leaf.coat>0 && leaf.albedo.x==.6f && leaf.ns.y==1.f);
    assert(!material(p-vec(0,1,0),true).coat);
    grid.retained=nullptr;
    assert(material(p,true).coat==leaf.coat);
    grid.retained=q.data();
    auto blade=[&](float water,float angle){
        params.camera[C_WET]=water;
        Surface s{};
        s.leaf=true;
        s.point=p;
        s.ns=vec(sinf(angle),cosf(angle),0.f);
        s.ng=vec(0,1,0);
        s.layer.share=.43f;
        wet::apply(s,0,.4f,.7f);
        assert(s.layer.share==.43f && s.ns.x==sinf(angle));
        return int(s.coat);
    };
    int last=-1;
    for(int i=0;i<=100;i++) {
        const int a=blade(.01f*i,0),b=blade(.01f*i,1.43f);
        assert(a>=last && a>=b);
        last=a;
    }
    params.camera[C_WET]=.65f;
    climate::Field field{};
    params.waves.climate=&field;
    field.invSpacing=1.f;
    for(auto mode:{climate::Snow,climate::Dry,climate::Rain}) {
        field.phases=mode;
        std::fill_n(field.types,climate::Count,static_cast<unsigned char>(mode));
        const auto m=material(p);
        assert(material(p,true).coat==(mode==climate::Rain?leaf.coat:0));
        assert(mode==climate::Rain?m.coat==basin.coat:(!m.coat && m.albedo.x==.6f));
    }
    params.camera[C_WET]=0.f;
    assert(!material(p).coat);
    params.waves.climate=nullptr;
    std::printf("Basin %.3f, coat %d vs flat %d\n",expected,int(basin.coat),int(flat.coat));
}
}
int main() {
    mass();
    shading();
    std::puts("PASS runoff conservation, drainage, terraces, rebasing, cover and climate");
}
