// Source replay and floating-origin tests independent of the ray walk.
#include "../../native/entrainment.h"
#include "../../native/mist.cuh"
#include <cassert>
#include <cstdio>
#include <cstring>

namespace {
using namespace weather;
using Nodes=std::vector<MistNode>;
MistField view(const Nodes& n) { return {n.data(),unsigned(n.size())}; }
double mass(const Nodes& n) {
    double sum=0.;
    for(const auto& k:n) if(k.peak>0.f) sum+=k.peak/(double(k.u)*k.v*k.w);
    return (32.*acos(-1.)/105.)*sum;
}
}

int main() {
    SurfaceAtlas atlas;
    atlas.begin(29999872,29999872,32);
    atlas.falls.sheets={{16,7,21,11,4,-1}};
    WaveField waves{};
    waves.surface=atlas.view(atlas.x,atlas.z,atlas.data.data());
    unsigned offsets[]={0};
    waves.falls.offset=offsets;
    waves.clock=1.3125f;
    Nodes nodes;
    BubbleField b;
    auto build=[&] { entrainment::build(nodes,b,waves,atlas,nullptr,nullptr); };
    build();
    assert(nodes.empty());
    b.falls=1.f;
    build();
    const auto stable=nodes;
    const V eye=vec(10,3.71f,10),axis=vec(1,0,0);
    const float tau=mist::depth(view(nodes),eye,axis,8.f);
    assert(tau>.35f && nodes.size()>=55);
    for(const auto& k:nodes) if(k.peak>0.f) assert(k.y<4.f && k.x<16.f);
    // Look through the central ten metres of the sheet. A source
    // injected once at each block centre leaves a telltale spatial
    // harmonic at one cycle/m. Average its projection over a cycle.
    const double power=cascade::strength(atlas.falls.sheets.front());
    const double target=(32*acos(-1.)/105)*14*power*power*
            (3.25*.76*.77*(.31+.92*power)*(.31+.22*power)+.36);
    constexpr int frames=32*12;
    double sum=0.,co=0.,si=0.,co2=0.,si2=0.,spatial=0.;
    for(int i=0;i<frames;i++) {
        waves.clock=float(i)/12;
        build();
        assert(fabs(mass(nodes)/target-1.)<2.e-6);
        for(int j=0;j<320;j++) {
            const float z=9.f+(j+.5f)/32.f;
            const double value=mist::depth(view(nodes),vec(10,3.71f,z),axis,8.f);
            const double phase=2*acos(-1.)*z;
            sum+=value;
            co+=value*cos(phase);
            si+=value*sin(phase);
            co2+=value*cos(2*phase);
            si2+=value*sin(2*phase);
            spatial+=value*value;
        }
    }
    const double grid1=2*hypot(co,si)/sum, grid2=2*hypot(co2,si2)/sum;
    const double contrast=sqrt(spatial*(320*frames)/(sum*sum)-1.);
    std::printf("mean %.6f grid %.6f %.6f contrast %.5f\n",sum/(320*frames),grid1,grid2,contrast);
    assert(grid1<.025 && grid2<.025 && contrast>.05 && contrast<.25);
    waves.clock=1.3125f+WEATHER_CYCLE;
    build();
    assert(nodes.size()==stable.size() && !std::memcmp(nodes.data(),stable.data(),nodes.size()*sizeof(MistNode)));
    waves.surface.x-=16.f;
    b.falls=2.f;
    build();
    const float rebase=mist::depth(view(nodes),eye-axis*16,axis,8.f);
    assert(fabsf(rebase-2*tau)<1.e-4f);
    b.falls=0.f;
    b.volumes={{{1,2,3,1,1,1,.75f}},{{1,2,3,1,1,1,1.5f}}};
    build();
    assert(nodes.size()==3 && fabsf(mist::depth(view(nodes),vec(0,2,3),axis,2.f)-2.4f)<2.e-6f);
    b.volumes.clear();
    b.wake=1.f;
    ripples::HullPath path;
    ImpulseTile tile{};
    tile.level=63.f;
    path.age=0.f;
    path.gain=1.f;
    path.step=.2f;
    path.size=4;
    auto trail=[&](float speed) {
        for(int i=0;i<path.size;i++) path.positions[i]={6.f+speed*i*path.step,10.f};
        entrainment::build(nodes,b,waves,atlas,&path,&tile);
        return mass(nodes);
    };
    assert(trail(5.f)==0.);
    for(auto& row:tile.wet) row=~0u;
    assert(trail(.8f)==0.);
    const double fresh=trail(5.f);
    assert(fresh>0 && nodes.size()>30);
    for(const auto& k:nodes) if(k.peak>0.f) assert(k.y<tile.level);
    const float side=mist::depth(view(nodes),vec(8,62.8f,6),vec(0,0,1),8.f);
    assert(side>.05f);
    path.age=.9f;
    const double older=trail(5.f);
    assert(older<.3*fresh && older>0.);
    path.age=ripples::HullPath::lifetime;
    assert(trail(5.f)==0.);
    path.age=0.f;
    path.step=.1f;
    path.size=7;
    static_assert(HULL_POINTS>=7);
    const double finer=trail(5.f);
    std::printf("jet %.5f wake %.5f fresh %.5f old %.5f finer %.5f\n",tau,side,fresh,older,finer);
    assert(fabs(finer/fresh-1.)<.001);
    std::puts("PASS entrainment replay, origin shift, density, wake taper and sampling interval");
}
