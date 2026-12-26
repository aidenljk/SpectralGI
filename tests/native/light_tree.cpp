// Exercise the actual host builder, cell cut, forward choice and reverse
// density. No CUDA driver or game required.
#include "../../native/optics.cuh"
#include "../../native/light_tree.h"
static Params params{};
#include "../../native/light_distribution.cuh"
#include "../../native/transport/light_choice.cuh"
#include <cassert>
#include <cstdio>
#include <numeric>

static void check(int count,bool coincident) {
    unsigned seed=unsigned(count+1);
    std::vector<Emitter> lights(count);
    for(int i=0;i<count;i++) {
        auto& e=lights[i];
        if(!coincident) e.corner={200.f*random01(seed)-100.f,8.f*random01(seed),35.f*random01(seed),1.f};
        e.ident.x=1;
        e.ident.y=float(i);
        e.info.w=i%11?random01(seed):1.e-7f;
    }
    sgi::LightTree tree(lights,true);
    assert(tree.nodes.size()==size_t(count*2-1));
    const auto cdf=sgi::emitterDistribution(lights);
    tree.setMass(cdf);
    assert(tree.nodes.front().power==1.f);
    LightSlot cut[LIGHT_SLOTS];
    params.groupedLights=1;
    params.emitterCdf=cdf.data();
    params.emitterCount=count;
    params.lightCells=cut;
    double error=0,variance=0;
    for(int cell=0;cell<64;cell++) {
        V p=vec(random01(seed)*100.f,random01(seed)*4.f,random01(seed)*16.f);
        LightCut::build(tree.nodes.data(),p,cell&1?4.f:64.f,cut);
        assert(cut[0].index==0 && cut[LIGHT_SLOTS-1].cdf==1.f);
        for(int i=0;i<LIGHT_SLOTS;i++) {
            assert(slotProbability(cut,i)>0.f && cut[i].index<unsigned(count));
            assert(cut[i].cdf*16777216.f==std::floor(cut[i].cdf*16777216.f));
            assert(i==0 || cut[i].index>cut[i-1].index);
        }
        double mass=0;
        for(int i=0;i<count;i++) {
            float q=localEmitterProbability(0,i);
            assert(q>0.f && q<=1.f);
            mass+=q;
        }
        error=std::max(error,std::abs(mass-1.));
        constexpr int trials=16384;
        double estimate=0,truth=0,var=0;
        for(int i=0;i<count;i++) {
            double q=localEmitterProbability(0,i);
            double value=q*std::sin(1.21*i);
            truth+=value;
            var+=value*value/q;
        }
        for(int i=0;i<trials;i++) {
            float q;
            float u=random01(seed);
            const int index=sampleLocalLight(cut,u,seed,q);
            assert(index>=0 && index<count);
            assert(q==localEmitterProbability(0,index));
            estimate+=std::sin(1.21*index);
        }
        const double diff=estimate/trials-truth;
        variance+=diff*diff*trials/(var-truth*truth);
    }
    std::printf("%5d emitters collapsed=%d, mass error %.8g, normalized MSE %.5f\n",
                count,int(coincident),error,variance/64.);
    assert(error<2.e-7 && variance/64.<1.8);
}
// Two bright emitters with a very long tail of small or black faces.
// Every positive interval should contain at least one reachable word.
// Comparing both endpoints checks the binary search without hoping a
// single Monte Carlo run visits every small interval.
static void support(int count) {
    std::vector<Emitter> lights(count);
    lights.front().info.w=1;
    if(count>1) lights.back().info.w=4;
    const auto cdf=sgi::emitterDistribution(lights);
    params.emitterCdf=cdf.data();
    params.emitterCount=count;
    assert(cdf.back()==~0u);
    int empty=0;
    double total=0,ideal=0;
    float previous=0;
    unsigned long long ticks=0;
    for(int i=0;i<count;i++) {
        unsigned first=i?cdf[i-1]+1u:0;
        assert(first<=cdf[i]);
        assert(globalEmitter(first)==i && globalEmitter(cdf[i])==i);
        const auto mass=cdf[i]+1ull-first;
        ticks+=mass;
        const float probability=globalEmitterProbability(i);
        assert(probability>0.f && probability==float(mass/4294967296.));
        total+=probability;
        if(count>1) {
            ideal+=.95*lights[i].info.w/5+.05/count;
            // Draws on the old 24-bit grid are left-closed, right-open.
            float end=float(ideal);
            if(i && i<count-1) {
                assert(end>previous);
                empty+=std::ceil(end*16777216.f)==std::ceil(previous*16777216.f);
            }
            previous=end;
        }
    }
    assert(ticks==1ull<<32 && std::abs(total-1)<1.e-7);
    if(count>1000000) assert(empty>150000);
    std::printf("%d emitters: %d empty on 24-bit grid, 0 on stored grid, mass %.10f\n",count,empty,total);
}

// Test the last word of each short slot and its successor. A partially
// occupied cell uses a sentinel above one for its unused intervals.
static void smallCells() {
    unsigned seed=6137;
    LightSlot slots[LIGHT_SLOTS];
    params.groupedLights=0;
    params.lightCells=slots;
    constexpr float unit=1.f/16777216.f;
    for(int size=1;size<=LIGHT_SLOTS;size++) {
        for(int i=0;i<LIGHT_SLOTS;i++) {
            if(i>=size) slots[i]={~0u,2.f};
            else {
                float edge=slotEnd(i<size/2?0.f:1.f,i?slots[i-1].cdf:0.f,size-i-1);
                slots[i]={unsigned(7*i+3),edge};
            }
        }
        for(int i=0;i<size;i++) {
            for(float u:{i?slots[i-1].cdf:0.f,slots[i].cdf-unit}) {
                float p;
                const int face=sampleLocalLight(slots,u,seed,p);
                assert(face==7*i+3 && p>0.f && p==localEmitterProbability(0,face));
            }
        }
    }
}

static void ranges() {
    assert(wrapSample(-1.e-9f)==0.f && wrapSample(1.f)==0.f);
    assert(wrapSample(-.125f)==.875f && wrapSample(2.5f)==.5f);
    unsigned seed=19431;
    for(unsigned limit:{1u,2u,3u,1021u,65535u,0x80000001u,0xffffffffu}) {
        constexpr int trials=1<<18;
        double mean=0;
        for(int i=0;i<trials;i++) {
            const auto value=boundedWord(seed,limit);
            assert(value<limit);
            mean+=(double(value)+.5)/limit;
        }
        assert(std::abs(mean/trials-.5)<.003);
    }
    // Tiny weights before and after a dominant face.
    float previous=0;
    for(int i=0;i<LIGHT_SLOTS;i++) {
        const float end=slotEnd(i<5?0.f:1.f,previous,LIGHT_SLOTS-1-i);
        assert(end>previous && end<=1.f && end*16777216.f==std::floor(end*16777216.f));
        previous=end;
    }
    assert(previous==1.f);
}

// Four lanterns (fourteen emitting quads each) on a wooden deck. Buried
// surfaces still belong to the light table and to every reverse density.
static void deck() {
    unsigned seed=0x8f4c22u;
    std::vector<Emitter> faces;
    auto face=[&](float x,float y,float z,float power) {
        Emitter e{};
        e.corner={x,y,z,1.f};
        e.info.w=power;
        e.ident.y=float(faces.size());
        faces.push_back(e);
    };
    for(int i=0;i<4;i++) for(int k=0;k<14;k++)
        face((i<2?3.f:10.f)+.4f*random01(seed),i<2?66.f:65.f,(i&1?1.5f:-1.5f)+.4f*random01(seed),
             k<6?.333f:0.f);
    const unsigned lamps=unsigned(faces.size());
    for(int i=0;i<20;i++) {
        const float x=225.f*(random01(seed)-.5f), z=225.f*(random01(seed)-.5f);
        const float y=-56.f+65.f*random01(seed);
        for(int j=0;j<16*14;j++) face(x+j%16,y,z+j/16,.54f);
    }
    sgi::LightTree tree(faces,true);
    const auto cdf=sgi::emitterDistribution(faces);
    tree.setMass(cdf);
    params.groupedLights=1;
    params.emitterCount=int(faces.size());
    params.emitterCdf=cdf.data();
    LightSlot slots[LIGHT_SLOTS];
    params.lightCells=slots;
    double onDeck=0, minShare=1;
    for(int x=2;x<=14;x+=4) for(int z:{-2,2}) {
        LightCut::build(tree.nodes.data(),vec(float(x),66.f,float(z)),4.f,slots);
        double local=0, total=0;
        for(int i=0;i<params.emitterCount;i++) {
            const float q=localEmitterProbability(0,i);
            assert(q>0.f);
            total+=q;
            if(faces[i].ident.y<lamps) local+=q;
        }
        assert(std::abs(total-1)<2.e-7);
        onDeck+=local;
        minShare=std::min(local,minShare);
    }
    std::printf("Deck min %.4f, mean %.4f over 8 cells\n",minShare,onDeck/8);
    assert(minShare>.65 && onDeck/8>.8);

    float power=0;
    const auto live=sgi::emitterDistribution(faces,&power);
    assert(cdf==live && power>2400.f);
    tree.setMass(live,power);
    const float near=LightCut::build(tree.nodes.data(),vec(4.f,66.f,1.f),4.f,slots);
    const float far=LightCut::build(tree.nodes.data(),vec(120.f,66.f,120.f),4.f,slots);
    assert(near>far && far>0.f);

    // A pack can make all the faces black in the RGB power estimate.
    for(auto& e:faces) e.info.w=0;
    const auto dark=sgi::emitterDistribution(faces,&power);
    tree.setMass(dark,power);
    params.emitterCdf=dark.data();
    assert(power==0.f);
    assert(LightCut::build(tree.nodes.data(),vec(4.f,66.f,1.f),4.f,slots)==0.f);
    for(int i=0;i<LIGHT_SLOTS;i++) assert(slotProbability(slots,i)==1.f/LIGHT_SLOTS);
    double total=0;
    for(int i=0;i<params.emitterCount;i++) total+=localEmitterProbability(0,i);
    assert(std::abs(total-1)<2.e-7);
}

static void lightFamilies() {
    using localLight::interactive;
    const LightPick base{1,1,1,.40f,.40f,.20f};
    float previous=base.pEmitters;
    for(float h:{0.f,1.e-4f,.1f,1.f,10.f,1.e24f}) {
        const auto night=interactive(base,h,.005f);
        const auto day=interactive(base,h,12.f);
        assert(night.pEmitters>=previous && night.pEmitters<=.911f);
        assert(day.pEmitters<=night.pEmitters && day.pEmitters>=base.pEmitters-1.e-6f);
        assert(night.pEnv>0.f && night.pSun==2.f*night.pEnv);
        assert(std::abs(night.pEnv+night.pSun+night.pEmitters-1.f)<2.e-7f);
        previous=night.pEmitters;
    }
    assert(previous>.90f);
    auto closed=interactive({0,1,0,0.f,1.f,0.f},1.f,.005f);
    assert(closed.pEnv==0.f && closed.pSun==0.f && closed.pEmitters==1.f);
    auto clouds=interactive({0,1,1,0.f,.5f,.5f},1.f,.005f);
    assert(clouds.pEnv>0.f && clouds.pSun==0.f && clouds.pEmitters>.5f);
    auto empty=interactive({1,0,1,.5f,0.f,.5f},1.f,.005f);
    assert(empty.pEmitters==0.f && empty.pEnv==.5f && empty.pSun==.5f);
}

int main() {
    lightFamilies();
    deck();
    for(int n:{1,2,521,65536,1000002}) support(n);
    ranges();
    smallCells();
    for(int n:{17,32,257,1200,8192,32769}) check(n,false);
    check(1600,true);
    std::puts("PASS complete ranges, normalization, sampled and reverse densities, coincident faces");
}
