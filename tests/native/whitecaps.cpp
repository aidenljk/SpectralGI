#include "../../native/optics.cuh"
#include "../../native/sea/breakers.cuh"
#include <cassert>
#include <cstdio>
#include <vector>

// Isolate foam formation from the sea state. Synthetic constant fields
// make the sheltered, union and time-order cases analytically testable.
int main() {
    using namespace sea;
    const V up=vec(0.f,1.f,0.f);
    Wind wind{14.f,1.f,0.f,1.f,8};
    std::vector<F4> data(BANDS*CELLS);
    WaveField w{};
    auto& crest=w.ocean.crests;
    crest=breakers(data.data(),wind,1.f,27.,-19.);
    assert(std::abs(crest.offsetX-27.*DRIFT)<1.e-6 && std::abs(crest.offsetZ+19.*DRIFT)<1.e-6);
    assert(crest.history && crest.threshold>.09f && crest.threshold<.12f);
    assert(!breakers(data.data(),wind,0,0,0).history);
    assert(!breakers(data.data(),Wind{3.8f,0,1,1,0},1,0,0).history);
    assert(!breakers(data.data(),Wind{12,1,0,0,8},1,0,0).history);
    assert(!breakers(nullptr,wind,1.f,0,0).history);
    const float t=crest.threshold;
    assert(aged({t,t,t,t},t).area==0.f);
    const float x=t+.06f;
    assert(aged({x,0,0,0},t).area==1.f);
    assert(fabsf(aged({0,x,0,0},t).area-.78f)<1.e-6f);
    assert(fabsf(aged({0,0,x,x},t).area-(1-.56f*.82f))<1.e-6f);
    const auto a0=aged({x,0,0,0},t),a1=aged({0,x,0,0},t);
    const auto a2=aged({0,0,x,0},t),a3=aged({0,0,0,x},t);
    assert(a0.base==.36f && a1.base<a0.base && a2.base<a1.base && a3.base<a2.base);
    assert(aged({x,x,x,x},t).base==a0.base);
    const auto both=combine(.6f,a2);
    assert(fabsf((1.f-both.area)-.4f*(1.f-a2.area))<1.e-6f);
    assert(fabsf(both.area*both.base-(.6f*.55f+.4f*a2.area*a2.base))<1.e-6f);
    assert(combine(0,{}).base==0.f);
    // Translating the pattern by its period or changing coordinate origin
    // cannot move a bubble. A drained raft should open holes progressively.
    double meanFresh=0.,meanOld=0.;
    float seam=0;
    for(int i=0;i<65536;i++) {
        const float u=(i%256)/32.f,v=(i/256)/32.f;
        float fresh=raft(u,v,0,.42f),old=raft(u,v,1,.42f);
        assert(fresh>=0.f && fresh<=1.f && old>=0.f && old<=fresh+1.e-6f);
        meanFresh+=fresh/65536.;
        meanOld+=old/65536.;
        seam=fmaxf(seam,fabsf(fresh-raft(u-64,v+64,0,.42f)));
    }
    std::printf("Raft coverage %.6f -> %.6f, period error %.7f\n",meanFresh,meanOld,seam);
    assert(meanFresh>.54 && meanFresh<.85 && meanOld>.2 && meanOld<meanFresh*.88);
    assert(seam<.01f);
    // No individual band crosses the onset. Their superposition does.
    for(auto& a:data) a={.058f,.055f,.04f,.025f};
    const V p=vec(.8f,1.f,.7f);
    const F4 s=signal(p,w,1.f);
    assert(fabsf(s.x-.174f)<1.e-6f && fabsf(s.w-.075f)<1.e-6f);
    const float q=whiteWater(p,up,w).area;
    assert(q>0 && q<=1 && q==whiteWater(p,-up,w).area);
    assert(!whiteWater(p,vec(1,0,0),w).area);
    SurfaceColumn columns[4]{};
    w.surface={columns,2,2,0,0};
    assert(!whiteWater(p,up,w).area);
    for(auto& c:columns) c={1,1,1,0};
    assert(whiteWater(p,up,w).area==q);
    assert(!whiteWater(p-up*2.f,up,w).area);
    for(auto& c:columns) c.fetch=.1f;
    assert(!whiteWater(p,up,w).area);
    w.surface={};
    for(unsigned i=0;i<data.size();i++)
        data[i].x=.04f+.027f*float(hash32(i)>>8)*(1.f/16777216);
    // An origin shift, including at the edge of the world, cannot
    // change which cells make up the patch or the ageing pattern.
    w.cellX=29000001; w.cellZ=-28000007;
    w.driftX=.25f; w.driftZ=.5f;
    auto shifted=w;
    shifted.cellX-=16; shifted.cellZ+=32;
    float worst=0.f;
    for(int i=0;i<3000;i++) {
        V point=vec(.125f*(i%96)-6,1,.125f*(i/96)-2);
        float a=whiteWater(point,up,w).area;
        float b=whiteWater(point+vec(16,0,-32),up,shifted).area;
        assert(a>=0.f && a<=1.f);
        worst=fmaxf(worst,fabsf(a-b));
    }
    std::printf("Footprint change at shifted origin %.8f\n",worst);
    assert(worst<.001f);
    std::puts("PASS crest superposition, ageing, water connectivity and floating origin");
}
