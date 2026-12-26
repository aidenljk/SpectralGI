// Use the production solver and the exact optical lookup. No graphics driver needed.
#include "../../native/optics.cuh"
#include "../../native/ripples.h"
#include <cassert>
#include <chrono>
#include <cstdio>
#include <cstring>

using namespace weather;
using namespace weather::ripples;

static SurfaceAtlas pool(float depth,int dam=-100,int offset=0) {
    SurfaceAtlas a;
    a.begin(-16+offset,-16+offset,32);
    for(int z=-16;z<16;z++) for(int x=-16;x<16;x++) {
        auto& c=a.data[(z+16)*32+x+16];
        if(x==dam) { c.roof=1; c.solid=1; }
        else { c.roof=c.water=0; c.solid=-depth; }
    }
    a.finish();
    return a;
}
static WaveField field(Wake e,double x=0,double z=0) {
    float c[CAMERA_FLOATS]{};
    c[C_TIME]=60.f; c[C_FEATURES]=WATER_WAVES|WATER_IMPULSES;
    auto f=waterField(x,z,c,{});
    f.wake[0]=e; f.wakes=1;
    return f;
}
static const ImpulseTile& solve(Field& cache,WaveField& f,const SurfaceAtlas& a,float seconds) {
    f.wake[0].age=seconds;
    cache.reconstruct(a,f);
    f.impulses=cache.tiles.data();
    return cache.tiles.front();
}
static double radius(const ImpulseTile& t,const Wake& e) {
    double a=0,b=0;
    for(int i=0;i<A;i++) {
        double x=t.left+(i%N+.5)/R-e.x,z=t.top+(i/N+.5)/R-e.z;
        double w=t.height[i]*t.height[i];
        a+=w*(x*x+z*z); b+=w;
    }
    assert(b>0);
    return std::sqrt(a/b);
}
static float err(V x,V y) { V v=x-y; return sqrtf(dot3(v,v)); }
static float amplitude(const ImpulseTile& t) {
    float hi=0.f;
    for(float h:t.height) {
        assert(std::isfinite(h));
        hi=fmaxf(hi,fabsf(h));
    }
    return hi;
}

// An independent DCT-II diagonalization of the full reflecting square.
// Transform the simulated height field and compare every signed spectral
// mode, including phase, against the gravity-capillary impulse response.
static double referenceError(const ImpulseTile& t,const Wake& e,float depth) {
    constexpr double pi=3.14159265358979323846;
    std::vector<double> dct(A),half(A);
    double a[N]{},b[N]{},k2[N];
    for(int p=0;p<N;p++) {
        k2[p]=std::pow(2*R*std::sin(pi*p/(2*N)),2);
        for(int x=0;x<N;x++) dct[p*N+x]=std::sqrt((p?2.:1.)/N)*std::cos(pi*(x+.5)*p/N);
        // The test impact is centred on a grid corner.
        const int u=int((e.x-t.left)*R),v=int((e.z-t.top)*R);
        for(int i=-2;i<2;i++) {
            double w=(i==-2 || i==1?1.:23.)/48.;
            a[p]+=w*dct[p*N+u+i];
            b[p]+=w*dct[p*N+v+i];
        }
        for(int z=0;z<N;z++) for(int x=0;x<N;x++)
            half[p*N+z]+=t.height[z*N+x]*dct[p*N+x];
    }
    double mse=0,energy=0;
    for(int p=0;p<N;p++) for(int q=0;q<N;q++) {
        double value=0;
        for(int z=0;z<N;z++) value+=half[p*N+z]*dct[q*N+z];
        const double k=std::sqrt(k2[p]+k2[q]);
        const double omega=std::sqrt(9.80665*k*std::tanh(k*depth)*(1.+.0000725*k*k/9.80665));
        const double time=e.age;
        const double expected=k==0?0:-.048*e.strength*a[p]*b[q]*k*k
                *std::exp(-(.42+.001*k*k)*time-.5*.135*.135*k*k)*std::sin(omega*time)/omega;
        mse+=(value-expected)*(value-expected);
        energy+=expected*expected;
    }
    return std::sqrt(mse/energy);
}

// Bound each new basis by a growing row interval, then compare every
// cell to the unbounded recurrence. Include both fractional extremes of
// the launch block and nonuniform water on the far side of a shoal.
static void support(const SurfaceAtlas& water,float v) {
    const auto f=field({.8125f,0,v,.93f,1.f});
    Patch patch;
    patch.initialize(survey(water,f.wake[0],f));
    std::vector<float> a(patch.modes),b(A),scratch(A);
    assert(a.size()==A);
    patch.extend(Dispersion::degree);
    for(int p=1;p<=Dispersion::degree;p++) {
        if(p==1) patch.graph.apply<true>(scratch.data(),a.data(),nullptr);
        else patch.graph.apply<false>(scratch.data(),a.data(),b.data());
        b.swap(a); a.swap(scratch);
        assert(std::equal(a.begin(),a.end(),patch.modes.begin()+p*A));
    }
    // Exercise all tails of the eight-mode dot product, near the source
    // as well as after its support has reached the reflecting walls.
    Dispersion::Series weights{};
    for(int p=0;p<=Dispersion::degree;p++) weights[p]=float(p-60)/79.f;
    for(int last:{0,1,2,3,4,5,6,7,8,15,16,27,45,46,47,59,120}) {
        Patch::project(a.data(),patch.modes.data(),weights.data(),last,1.f);
        for(int i=0;i<A;i++) {
            auto term=[&](int p) { return patch.modes[p*A+i]*weights[p]; };
            float sum=0;
            int p=0;
            for(;p+7<=last;p+=8) {
                const float x=term(p)+term(p+1)+term(p+2)+term(p+3);
                const float y=term(p+4)+term(p+5)+term(p+6)+term(p+7);
                sum+=x+y;
            }
            for(;p<=last;p++) sum+=term(p);
            assert(a[i]==sum);
        }
    }
}

static void playback(const SurfaceAtlas& sea,const SurfaceAtlas& wall) {
    Field cache;
    auto f=field({.1875f,0,.5f,.875f,1.f});
    f.wake[1]={-.25f,0,-.875f,1.1f,2.f};
    f.wakes=2;
    auto frame=[&](const SurfaceAtlas& atlas) {
        Field fresh;
        fresh.reconstruct(atlas,f);
        cache.reconstruct(atlas,f);
        assert(fresh.tiles.size()==cache.tiles.size());
        for(int i=0;i<f.wakes;i++) {
            const auto& a=fresh.tiles[i];
            const auto& b=cache.tiles[i];
            assert(a.left==b.left && a.top==b.top && a.level==b.level && a.rate==b.rate);
            assert(!std::memcmp(a.wet,b.wet,B*sizeof(unsigned)));
            assert(!std::memcmp(a.height,b.height,sizeof(a.height)));
        }
    };
    frame(sea); frame(sea);
    std::swap(f.wake[0],f.wake[1]);
    frame(sea);
    f.wake[1].strength*=.5f;
    frame(sea);
    f.wakes=1;
    frame(wall);
    f.wakes=2;
    frame(wall);
    // Plane coordinates are relative to the camera, heights are not.
    f.cellX-=1024; f.cellZ+=32;
    for(int i=0;i<f.wakes;i++) { f.wake[i].x+=1024; f.wake[i].z-=32; }
    frame(wall);
    f.wake[0].age=0;
    frame(sea);
    f.wake[0].age=1.1f;
    frame(sea);
}

int main() {
    std::setvbuf(stdout,nullptr,_IONBF,0);
    auto sea=pool(8.f), shallows=pool(.1f), wall=pool(8.f,1);
    auto shoal=pool(8.f,1);
    for(int i=0;i<int(shoal.data.size());i++)
        if(i/32>16) shoal.data[i].solid=-.35f;
    support(sea,0.f);
    support(shoal,.99999f);
    playback(sea,wall);
    Field cache, other;
    Wake e{.25f,0.f,.5f,0.f,2.f};
    auto f=field(e);
    assert(amplitude(solve(cache,f,sea,0))==0.f);
    double volume=0, peak=0;
    for(int i=1;i<=75;i++) {
        const auto& t=solve(cache,f,sea,i/25.f);
        double sum=0;
        for(float h:t.height) sum+=h;
        volume=std::max(volume,std::abs(sum)/(R*R));
        peak=std::max(peak,double(amplitude(t)));
    }
    std::printf("peak %.6f blocks, maximum volume drift %.10g blocks^3\n",peak,volume);
    assert(peak>.008 && peak<.12 && volume<1.e-6);
    assert(amplitude(cache.tiles.front())==0);
    double deep=radius(solve(cache,f,sea,1.7f),e);
    double shallow=radius(solve(cache,f,shallows,1.7f),e);
    std::printf("energy radius deep %.4f shallow %.4f\n",deep,shallow);
    double worstMode=0;
    for(float h:{.08f,.5f,2.f}) {
        auto uniform=pool(h);
        for(float age:{.073f,.573f,1.227f,2.3f}) {
            const auto& t=solve(cache,f,uniform,age);
            worstMode=std::max(worstMode,referenceError(t,f.wake[0],h));
        }
    }
    std::printf("full modal relative L2 error %.8f\n",worstMode);
    assert(worstMode<.01);

    const auto& blocked=solve(cache,f,wall,2.23f);
    const auto& open=solve(other,f,sea,2.23f);
    double echo=0, reference=0, leak=0;
    for(int i=0;i<A;i++) {
        float x=blocked.left+float(i%N)/R;
        if(x<1) echo+=std::abs(open.height[i]-blocked.height[i]);
        if(x>=2) {
            reference+=std::abs(open.height[i]);
            leak+=std::abs(blocked.height[i]);
        }
    }
    std::printf("wall reflection %.6f, unobstructed %.6f, across wall %.7g\n",echo,reference,leak);
    assert(echo>.02 && reference>.02 && leak==0);

    // A varying bed should slow the wave near the sandbar, without
    // introducing an asymmetric link or a discontinuity at the step.
    auto bar=pool(2.f);
    for(int i=0;i<int(bar.data.size());i++) if(i%32>16)
        bar.data[i].solid=-.02f-.01f*(i/32);
    auto marginal=field({.875f,0.f,.5f,.3f,2.f});
    const auto& depthStep=solve(cache,marginal,bar,.79f);
    const auto& noStep=solve(other,marginal,sea,.79f);
    double drift=0,difference=0;
    for(int i=0;i<A;i++) {
        drift+=depthStep.height[i]/(R*R);
        difference+=std::abs(noStep.height[i]-depthStep.height[i]);
    }
    std::printf("sandbar volume %.8g response change %.5g\n",drift,difference);
    assert(std::abs(drift)<1.e-6 && difference>.01);
    auto corner=pool(2.f,1);
    for(auto& c:corner.data) if(c.water!=empty) c.water=empty;
    // The small component and a second pool diagonally adjacent must not
    // share the impulse even when the spline straddles the corner.
    for(int i:{16+16*32,17+17*32}) corner.data[i].water=0;
    marginal=field({.993f,0.f,.993f,.3f,2.f});
    const auto& confined=solve(cache,marginal,corner,.33f);
    double volumeWet=0;
    for(int z=0;z<N;z++) for(int x=0;x<N;x++) {
        const float h=confined.height[z*N+x];
        if(x/R==RIPPLE_HALF && z/R==RIPPLE_HALF) volumeWet+=h/(R*R);
        if(x/R>RIPPLE_HALF && z/R>RIPPLE_HALF) assert(h==0.f);
    }
    assert(std::abs(volumeWet)<1.e-6 && amplitude(confined)>.001f);
    double maxLeak=0;
    for(int z=0;z<64;z++) for(int x=0;x<64;x++) {
        Slopes slopes{};
        const V p=vec(1.0001f+x/400.f,0,1.0001f+z/400.f);
        const float d=rippleSlopes<true,true>(slopes,p,&confined,1);
        maxLeak=std::max(maxLeak,double(std::abs(d)+std::abs(slopes.x)+std::abs(slopes.z)+
                      std::abs(slopes.xx)+std::abs(slopes.xz)+std::abs(slopes.zz)));
    }
    std::printf("diagonal pool spline leakage %.7g\n",maxLeak);
    assert(maxLeak==0);

    solve(cache,f,wall,.2f);
    solve(cache,f,wall,.43f);
    solve(cache,f,wall,.69f);
    const auto& played=solve(cache,f,wall,.73f);
    const auto& still=solve(other,f,wall,.73f);
    assert(!std::memcmp(played.height,still.height,A*sizeof(float)));
    const auto& far=pool(8.f,1,29999232);
    auto shifted=field({1024.25f,0,1024.5f,.73f,2.f},29998208,29998208);
    Field remote;
    const auto& moved=solve(remote,shifted,far,.73f);
    assert(!std::memcmp(moved.height,still.height,A*sizeof(float)));

    const V up=vec(0,1,0);
    float worst=0, flip=0, motion=0, maxSlope=0;
    for(unsigned i=0;i<18000;i++) {
        float x=float(hash32(2*i)&65535u)/16384-2;
        float z=float(hash32(2*i+1)&65535u)/16384-1.5f;
        V p=vec(x,0,z),sx,sz;
        auto n=waterNormalD(up,p,1,f,sx,sz);
        flip=fmaxf(flip,err(n,-waterNormal(-up,p,1,f)));
        motion=fmaxf(motion,err(n,waterNormal(up,p+vec(1024,0,1024),1,shifted)));
        maxSlope=fmaxf(maxSlope,err(n,up));
        // A binary step stays representable after translating to tile
        // space. Near a C2 knot the central difference is first order.
        constexpr float delta=1.f/4096;
        // The component mask is discontinuous at a wet/dry boundary,
        // where there is no optical surface on the other side.
        if(std::abs(x-1.f)<=delta) continue;
        auto numerical=[&](V d) {
            V a=p+d,b=p-d;
            return (waterNormal(up,a,1,f)-waterNormal(up,b,1,f))*(1.f/((a.x-b.x)+(a.z-b.z)));
        };
        const float diff=fmaxf(err(sx,numerical(vec(delta,0,0))),err(sz,numerical(vec(0,0,delta))));
        worst=fmaxf(worst,diff);
    }
    std::printf("Jacobian max %.7f reciprocal %.8f rebase %.7f slope %.5f\n",worst,flip,motion,maxSlope);
    assert(flip<1.e-6f && motion<.0002f && worst<.001f && maxSlope>.01f);

    // Cache identity must include the geometry, including during a timeline seek.
    solve(cache,f,sea,.73f);
    assert(std::memcmp(cache.tiles.front().height,still.height,A*sizeof(float)));
    solve(cache,f,wall,2.7f);
    assert(!std::memcmp(solve(cache,f,wall,.73f).height,still.height,A*sizeof(float)));
    f.wakes=MAX_WAKES;
    for(int i=0;i<f.wakes;i++) f.wake[i]={-i*.375f,0,.5f,i*.17f,1.f};
    auto begin=std::chrono::steady_clock::now();
    double cold=0,hi=0;
    for(int i=0;i<96;i++) {
        auto start=std::chrono::steady_clock::now();
        cache.reconstruct(sea,f);
        double elapsed=std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-start).count();
        if(i==0) cold=elapsed;
        else hi=std::max(hi,elapsed);
        for(auto& w:f.wake) w.age+=1.f/60;
    }
    double ms=std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-begin).count()/96;
    std::printf("8 simultaneous splashes, host %.3f ms/frame\n",ms);
    std::printf("cold %.3f ms, peak after cold %.3f ms\n",cold,hi);
    std::puts("PASS wet cells, depth, damping, reflection, replay, derivatives and rebase");
}
