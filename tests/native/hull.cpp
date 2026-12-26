// Driven gravity-capillary waves. Uses the same displacement lookup as
// optical paths, without a graphics device or a game installation.
#include "../../native/optics.cuh"
#include "../../native/impact_spray.h"
#include "../../native/sea/breakers.cuh"
#include <algorithm>
#include <array>
#include <cassert>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>

using namespace weather;
using namespace weather::ripples;
using Camera=std::array<float,CAMERA_FLOATS>;
constexpr int rate=HULL_RATE;

static SurfaceAtlas lake(float depth,int dam=99,int offset=0) {
    SurfaceAtlas a;
    a.begin(-24+offset,-24+offset,48);
    for(int z=-24;z<24;z++) for(int x=-24;x<24;x++) {
        auto& c=a.data[(z+24)*48+x+24];
        if(z==dam) { c.roof=1; c.solid=1; }
        else { c.roof=c.water=0; c.solid=-depth; }
    }
    a.finish();
    return a;
}

static Camera straight(float speed,float duration,float z=0) {
    Camera c{};
    c[C_TIME]=1.f; c[C_FEATURES]=WATER_WAVES|WATER_IMPULSES;
    c[C_HULL]=HULL_POINTS; c[C_HULL_GAIN]=1; c[C_HULL_STEP]=duration/(HULL_POINTS-1);
    for(int i=0;i<HULL_POINTS;i++) {
        c[C_HULL_PATH+2*i]=speed*(i-3.5f)*c[C_HULL_STEP];
        c[C_HULL_PATH+2*i+1]=z;
    }
    return c;
}

static bool solve(Field& s,const SurfaceAtlas& a,const Camera& c,WaveField& f,double x=0,double z=0) {
    f=waterField(x,z,c.data(),{});
    f.hullStamp=s.reconstruct(a,f,c.data());
    f.impulses=s.tiles.empty()?nullptr:s.tiles.data();
    if(f.hullStamp && s.hull->air.active) f.aeration=s.hull->air.moments.data();
    assert(s.tiles.size()==size_t(f.wakes)+(f.hullStamp!=0));
    return f.hullStamp!=0;
}

static float height(const ImpulseTile& t,float x,float z) {
    Slopes s{};
    return rippleSlopes<true,true>(s,vec(x,0,z),&t,1);
}

static float difference(const ImpulseTile& a,const ImpulseTile& b) {
    assert(a.left==b.left && a.top==b.top);
    float worst=0;
    for(int i=0;i<A;i++) worst=std::max(worst,std::abs(a.height[i]-b.height[i]));
    return worst;
}

// Independent modal solution for a straight, constant-speed, untruncated
// elliptical Gaussian. Project the production surface onto exact discrete
// Neumann eigenmodes. Integrate Duhamel's formula in double with Simpson's
// rule. This does not use the production kernel, integrator, graph,
// deposit, spatial transform, time table or trajectory interpolator.
static double modalError(const ImpulseTile& t,double speed,double duration,double depth) {
    constexpr double pi=3.14159265358979323846;
    constexpr int samples=256;
    const double head=.19*speed*speed/(speed*speed+3.);
    double k2[N],cross[N]{};
    std::vector<double> mode(A),half(A),along((samples+1)*N);
    for(int p=0;p<N;p++) {
        k2[p]=std::pow(2*rate*std::sin(pi*p/(2*N)),2);
        for(int x=0;x<N;x++) {
            const double d=std::sqrt((p?2.:1.)/N)*std::cos(pi*(x+.5)*p/N);
            mode[p*N+x]=d;
            const double z0=t.top+(x+.5)/rate;
            cross[p]+=d*std::exp(-.5*std::pow(z0/.26,2));
            for(int j=0;j<=samples;j++) {
                const double u=t.left+(x+.5)/rate-speed*duration*(.5-double(j)/samples);
                along[j*N+p]+=d*std::exp(-.5*std::pow(u/.48,2));
            }
            for(int z=0;z<N;z++) half[p*N+z]+=t.height[z*N+x]*d;
        }
    }
    double mse=0,energy=0;
    for(int p=0;p<N;p++) for(int q=0;q<N;q++) {
        double value=0;
        for(int z=0;z<N;z++) value+=half[p*N+z]*mode[q*N+z];
        const double k=std::sqrt(k2[p]+k2[q]),g=9.80665;
        const double omega=std::sqrt((g*k+.0000725*k*k*k)*std::tanh(k*depth));
        double sum=0;
        if(k>0) for(int j=0;j<=samples;j++) {
            const double u=duration*j/samples;
            const double w=(j==0||j==samples)?1:j%2?4:2;
            sum+=w*along[j*N+p]*std::sin(omega*u)/omega*std::exp(-(.34+.003*k*k)*u);
        }
        const double expected=-sum*cross[q]*head*g*k*std::tanh(k*depth)*duration/(3*samples);
        mse+=(value-expected)*(value-expected);
        energy+=expected*expected;
    }
    return std::sqrt(mse/energy);
}

static double whiteArea(const WaveField& f,float lo=-5,float hi=5) {
    double area=0;
    for(float z=lo;z<hi;z+=.0625f) for(float x=-11;x<11;x+=.0625f) {
        const V p=vec(x-f.driftX,0,z-f.driftZ);
        auto w=sea::whiteWater(p,vec(0,1,0),f);
        assert(w.area>=0 && w.area<=1 && w.base>=0 && w.base<.50f);
        area+=w.area/256;
    }
    return area;
}

// Passing a grid boundary moves the local domain one whole block.
// A distant channel now enters its right edge. Measure the same world
// samples on each side of a 0.1 mm step, including the source itself.
static void movingWindow() {
    Field s; WaveField f{};
    for(float h:{.02f,.135f,.40f,.875f,1.4f,2.f}) {
        auto water=lake(h);
        water.data[24*48+24+13].solid=-2.f;
        for(float speed:{4.2f,8.f}) {
            auto c=straight(speed,2.0999f);
            for(int i=0;i<HULL_POINTS;i++) c[C_HULL_PATH+2*i]+=.49995f;
            assert(solve(s,water,c,f));
            const auto a=s.tiles.back();
            for(int i=0;i<HULL_POINTS;i++) c[C_HULL_PATH+2*i]+=.0001f;
            assert(solve(s,water,c,f));
            const auto& b=s.tiles.back();
            assert(b.left==a.left+1.f);
            float worst=0;
            for(float x=-10;x<10;x+=.125f) for(float z=-7;z<7;z+=.125f) {
                const float delta=height(b,x,z)-height(a,x,z);
                assert(std::isfinite(delta));
                worst=std::max(worst,std::abs(delta));
            }
            std::printf("window h %.3f speed %.1f m/s, peak delta %.7f m\n",h,speed,worst);
            assert(worst<.00015f);
        }
    }
}

// Ballistic spray uses the same birth point and velocity on a replay.
// All tests are in physical metres and velocities are in metres/second.
static void airborne() {
    using namespace weather::spray;
    auto water=lake(2.f);
    auto c=straight(4.2f,2.1f);
    c[C_TIME]=303.5f;
    Field s;
    WaveField f{};
    assert(solve(s,water,c,f));
    auto& hull=*s.hull;
    HullPath::Point p{},v{};
    assert(!hull.path.atAge(-.01f,p,v));
    assert(!hull.path.atAge(2.1f,p,v));
    float error=0;
    for(int i=0;i<40;i++) {
        const float age=i*.05f;
        assert(hull.path.atAge(age,p,v));
        error=std::max(error,std::abs(p[0]+s.tiles.back().left-4.2f*(1.05f-age)));
        error=std::max(error,std::abs(v[0]-4.2f));
    }
    assert(error<.00002f);
    auto capture=[&](float t,bool movie,V eye=vec(0,0,0)) {
        std::vector<Quad> q;
        local(q,s,f,{eye,vec(.05f,0,0),t,.01f,movie});
        for(const auto& face:q) {
            assert(face.material==LIQUID_DROP || face.material==SPRAY_MATERIAL);
            for(auto& r:face.v) assert(r.y>=-.02f && r.y<1.f);
        }
        return q;
    };
    auto same=[](const auto& a,const auto& b) {
        return a.size()==b.size() && !std::memcmp(a.data(),b.data(),a.size()*sizeof(Quad));
    };
    auto first=capture(f.clock,true);
    assert(!first.empty() && first.size()%64==0 && first.size()<64*160);
    assert(same(first,capture(f.clock+WEATHER_CYCLE,true)));
    assert(!same(first,capture(f.clock+.25f,true)));
    assert(capture(f.clock,false,vec(40,0,40)).empty());
    assert(same(first,capture(f.clock,true,vec(40,0,40))));
    // A constant speed translation and the same time shift preserve the
    // world launch point of every surviving parcel.
    const float dt=1.f/64.f;
    auto before=c;
    for(int i=0;i<8;i++) before[C_HULL_PATH+2*i]-=dt*4.2f;
    assert(solve(s,water,before,f));
    auto prev=capture(f.clock-dt,true);
    int matched=0;
    float worst=0;
    auto center=[](const Quad& q){return vec(q.v[2].v,q.v[3].u,q.v[3].v);};
    for(size_t i=0;i<first.size();i+=64) {
        const auto& a=first[i];
        if(a.v[1].v<.06f) continue;
        const auto expected=center(a)+cascade::sprayMotion(a,dt);
        float best=1000;
        for(size_t j=0;j<prev.size();j+=64) {
            const V d=expected-center(prev[j]);
            best=std::min(best,sqrtf(dot3(d,d)));
        }
        worst=std::max(worst,best);
        ++matched;
    }
    assert(matched>=12 && worst<.00002f);
    auto slow=straight(1.f,1.7f);
    assert(solve(s,water,slow,f) && capture(1,true).empty());
    auto point=c;
    point[C_HULL]=0;
    point[C_WAKE_COUNT]=1;
    point[C_WAKES+3]=.14f;
    point[C_WAKES+4]=1.25f;
    assert(!solve(s,water,point,f));
    auto splash=capture(1,true);
    assert(!splash.empty() && same(splash,capture(2,true)));
    // Emitter age is a separate input from the wind-wave clock.
    point[C_WAKES+3]=.98f;
    assert(!solve(s,water,point,f) && capture(1,true).empty());
    point[C_WAKES+3]=.14f;
    assert(!solve(s,lake(2.f,0),point,f) && capture(1,true).empty());
    assert(solve(s,water,c,f) && same(first,capture(f.clock,true)));
    std::printf("bow %d drops, splash %d drops, %d tracked, derivative %.8f motion %.8f m\n",
                int(first.size()/64),int(splash.size()/64),matched,error,worst);
}

// Dense Clenshaw independent of the support window. Compare every
// reconstructed cell, including the reflected samples behind a shore.
static void fullGrid(const Hull& hull) {
    std::vector<float> work(3*A,0.f);
    float* a=work.data(),*b=a+A,*dst=b+A;
    for(int k=hull.degree;k>0;--k) {
        hull.graph.apply<false>(b,a,b);
        hull.add(b,k);
        std::swap(a,b);
    }
    hull.graph.apply<true>(dst,a,nullptr);
    for(int i=0;i<A;i++) dst[i]-=b[i];
    hull.add(dst,0);
    hull.graph.reflect(dst);
    for(int i=0;i<A;i++) assert(dst[i]==hull.cached.height[i]);
}

static void footprint() {
    // Hit every table junction, the adjacent representable values and
    // interior samples. Check rounding with a separate double libm call.
    auto check=[](float q) { assert(hullGaussian(q)==float(std::exp(-double(q)))); };
    for(int i=0;i<=(1<<20);i++) check(i*(8.f/(1<<20)));
    for(int i=0;i<=512;i++) {
        check(std::nextafter(i/64.f,0.f));
        check(std::nextafter(i/64.f,9.f));
    }
    auto shaped=lake(2.f,3);
    for(int z=-10;z<3;++z) for(int x=-12;x<12;++x)
        shaped.data[(z+24)*48+x+24].solid=-.25f*(1+((x+16)%8));
    shaped.finish();
    Field s;
    WaveField f{};
    for(float h:{0.f,.37f,1.35f,1.82f}) for(float speed:{1.f,4.5f,7.f}) {
        auto c=straight(speed,2.1f);
        c[C_HULL_AGE]=h;
        c[C_WHITECAPS]=1;
        for(int k=0;k<8;++k) c[C_HULL_PATH+2*k+1]=1.5f*std::sin(k*.4f);
        assert(solve(s,shaped,c,f));
        fullGrid(*s.hull);
    }
}

int main() {
    std::setvbuf(stdout,nullptr,_IONBF,0);
    Field s;
    WaveField f{};
    footprint();
    movingWindow();
    airborne();
    const auto water=lake(2.f),dam=lake(2.f,1);
    const auto x=straight(5.f,1.05f);
    for(float h:{.135f,2.f}) {
        assert(solve(s,lake(h),x,f));
        const double error=modalError(s.tiles.back(),5.,1.05,h);
        std::printf("h %.3f m, all-mode relative L2 %.8g, degree %d\n",h,error,s.hull->degree);
        assert(error<.004);
    }
    const auto track=straight(5.f,2.1f);
    assert(solve(s,water,track,f));
    fullGrid(*s.hull);
    const auto open=s.tiles.back();
    auto stamp=f.hullStamp;
    assert(solve(s,water,track,f) && stamp==f.hullStamp);
    assert(difference(open,s.tiles.back())==0);
    double drift=0,symmetry=0,ahead=0,behind=0;
    float peak=0;
    for(int z=0;z<N;z++) for(int i=0;i<N;i++) {
        const float v=open.height[z*N+i];
        assert(std::isfinite(v));
        drift+=v/(rate*rate);
        symmetry=std::max(symmetry,double(std::abs(v-open.height[(N-1-z)*N+i])));
        peak=std::max(peak,std::abs(v));
        if(open.left+(i+.5)/rate<4) behind+=v*v;
        if(open.left+(i+.5)/rate>6.5) ahead+=v*v;
    }
    std::printf("straight: volume %.8g, symmetry %.7g, peak %.6f, energy aft %.6f fore %.6f\n",
                drift,symmetry,peak,behind,ahead);
    assert(std::abs(drift)<2.e-5 && symmetry<1.e-5 && peak>.008f && peak<.25f && behind>10*ahead);
    assert(solve(s,dam,track,f));
    assert(f.hullStamp!=stamp);
    fullGrid(*s.hull);
    double reflection=0,leak=0;
    for(float u=-8;u<7;u+=.125f) for(float z=-6;z<6;z+=.125f) {
        const auto& t=s.tiles.back();
        if(z>=2.f) leak+=std::abs(height(t,u,z));
        else if(z<1.f) reflection+=std::abs(height(t,u,z)-height(open,u,z));
    }
    std::printf("bank response %.7g, leak across dam %.7g\n",reflection,leak);
    assert(leak==0 && reflection>.5);
    auto curve=track;
    for(int i=4;i<8;i++) curve[C_HULL_PATH+2*i+1]=.24f*(i-3)*(i-3);
    assert(solve(s,water,curve,f));
    const auto turn=s.tiles.back();
    assert(std::abs(height(open,3,3)-height(turn,3,3))>.001f);
    // Reconstruct a previously-seen trajectory, then rebase by a
    // fractional offset at world limits. No elapsed CPU time enters.
    assert(solve(s,water,track,f) && difference(open,s.tiles.back())==0);
    auto distant=track;
    for(int i=0;i<8;i++) { distant[C_HULL_PATH+2*i]-=.25f; distant[C_HULL_PATH+2*i+1]-=.75f; }
    assert(solve(s,lake(2.f,99,29999900),distant,f,29999900.25,29999900.75));
    auto rebased=s.tiles.back();
    rebased.left+=.25f; rebased.top+=.75f;
    assert(difference(open,rebased)<1.e-6);
    auto film=track;
    film[C_WHITECAPS]=1;
    assert(solve(s,water,film,f) && sea::aerated(f));
    assert(difference(open,s.tiles.back())==0);
    double white=whiteArea(f);
    assert(white>.05 && white<6);
    assert(sea::whiteWater(vec(4,0,.7f),vec(1,0,0),f).area==0);
    assert(sea::whiteWater(vec(4,2,.7f),vec(0,1,0),f).area==0);
    film[C_HULL_AGE]=.84f;
    assert(solve(s,water,film,f));
    double bubbles=whiteArea(f);
    std::printf("air coverage %.5f m2, after 0.84 s %.5f m2\n",white,bubbles);
    assert(bubbles>0 && bubbles<white*.4);
    film[C_HULL_AGE]=0;
    assert(solve(s,dam,film,f) && whiteArea(f,2,5)==0);
    assert(solve(s,water,film,f) && white==whiteArea(f));
    distant[C_WHITECAPS]=1;
    assert(solve(s,water,distant,f,.25,.75));
    assert(std::abs(whiteArea(f)-white)<.0001);
    film[C_WHITECAPS]=0;
    assert(solve(s,water,film,f) && !f.aeration && whiteArea(f)==0);
    auto slow=straight(1.f,1.6f);
    slow[C_WHITECAPS]=3;
    assert(solve(s,water,slow,f) && !f.aeration);
    auto stop=track;
    stop[C_HULL_AGE]=.55f;
    assert(solve(s,water,stop,f));
    assert(std::abs(height(open,4,0)-height(s.tiles.back(),4,0))>.001f);
    stop[C_HULL_AGE]=2.1f;
    assert(!solve(s,water,stop,f));
    assert(!solve(s,water,straight(0.f,1.4f),f));
    auto jump=track;
    jump[C_HULL_PATH+14]+=20;
    assert(!solve(s,water,jump,f));
    auto both=track;
    both[C_WAKE_COUNT]=MAX_WAKES;
    for(int i=0;i<MAX_WAKES;i++) {
        both[C_WAKES+WAKE_STRIDE*i+3]=.25f;
        both[C_WAKES+WAKE_STRIDE*i+4]=1.f;
    }
    assert(solve(s,water,both,f));
    assert(s.tiles.size()==9 && difference(open,s.tiles.back())==0);
    const V p=vec(2,0,.5f);
    Slopes a{},b{};
    const float d=rippleSlopes<true,true>(a,p,f.impulses,9);
    const float e=rippleSlopes<true,true>(b,p,f.impulses,8);
    assert(std::abs(d-e-height(open,p.x,p.z))<1.e-6);
    for(const SurfaceAtlas* basin:{&water,&dam}) {
        constexpr int frames=75;
        auto moving=track;
        assert(solve(s,*basin,moving,f));
        auto start=std::chrono::steady_clock::now();
        for(int i=0;i<frames;i++) {
            for(int k=0;k<8;k++) moving[C_HULL_PATH+2*k]+=.013f;
            assert(solve(s,*basin,moving,f));
        }
        double ms=std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-start).count()/frames;
        std::printf("host %s %.4f ms/frame, active modes %d\n",basin==&water?"pool":"dam",ms,s.hull->degree);
    }
    std::puts("PASS moving hull, modal reference, turn, rebase, stop, shore, replay and eight impacts");
}
