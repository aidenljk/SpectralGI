// Receiver-space image-source selection and density/sampling consistency.
#include "../../native/optics.cuh"
#include "../../native/spectrum.cuh"
#include "../../native/graphics_eval.cuh"
#include <ctime>
static Params params{};
#include "../../native/scene.cuh"
#include "../../native/offline.cuh"
#include <cassert>
#include <cstdio>

static Quad pane(int axis,float x,float z,unsigned material) {
    if(axis==1) return {{{x,0,z-1},{x,3,z-1},{x,3,z+1},{x,0,z+1}},material};
    return {{{x-1,0,z},{x+1,0,z},{x+1,3,z},{x-1,3,z}},material};
}
static V uniformDirection(unsigned& seed) {
    const float z=2.f*random01(seed)-1.f,phi=2.f*PI*random01(seed);
    const float r=sqrtf(fmaxf(0.f,1.f-z*z));
    return vec(r*cosf(phi),z,r*sinf(phi));
}

static void interior() {
    constexpr int N=1<<19;
    constexpr float omega=.000011f;
    unsigned seed=384198;
    // Conditional on an exit orientation, Snell maps projected solid
    // angle by the factor 1 / n^2. Integrate each projected disc by
    // importance even when several exit proposals nearly coincide.
    for(float n:{1.00001f,1.31f,1.50f,2.4f,4.f}) {
        for(V sun:{unit(vec(.46f,.81f,.35f)),unit(vec(-.024f,.07f,.97f))}) {
            double energy[3]{},full=0;
            int missed=0;
            for(int i=0;i<N;++i) {
                const V w=windowSun::sampleInside(sun,omega,n,seed);
                const float p=windowSun::insidePdf(sun,omega,n,w);
                if(!(p>0.f && std::isfinite(p))) { missed++; continue; }
                for(int k=0;k<3;k++) {
                    const V axis=k==0?vec(1,0,0):k==1?vec(0,1,0):vec(0,0,1);
                    const V ext=solveInterface(w,dot3(w,axis)>0.f?-axis:axis,n,1.f).refracted;
                    const V d=ext-sun;
                    if(dot3(d,d)<=2.f*omega) energy[k]+=fabsf(dot3(w,axis))/p;
                }
                constexpr float u=1.f/(4.f*PI), g=.32f;
                const float density=random01(seed)<g?p:windowSun::insidePdf(sun,omega,n,uniformDirection(seed));
                full+=u/((1-g)*u+g*density);
            }
            double worst=0;
            for(int k=0;k<3;++k) {
                const float c=fabsf(k==0?sun.x:k==1?sun.y:sun.z);
                double ref=c*PI*omega*(2-omega)/(n*n);
                worst=std::max(worst,std::abs(energy[k]/N/ref-1));
            }
            std::printf("solid n %.5f sun %.3f lost %d worst %.6f sphere %.7f\n",n,sun.x,missed,worst,full/N);
            std::fflush(stdout);assert(worst<.04 && missed==0 && std::abs(full/N-1)<.006);
        }
    }
}
// Directions just off a critical circle exercise the inverse Snell
// map at its most ill-conditioned. Check the original float vector and
// its normalised copy, plus the mass of the full defensive proposal.
static void grazing() {
    unsigned seed=93824;
    constexpr int N=1<<19;
    constexpr float om=.000011f;
    for(float n:{1.00001f,1.31f,1.5f,2.4f,4.f}) {
        int lost=0,large=0;
        double energy=0,mean=0;
        for(float c:{0.f,.001f,.004f,.01f,.025f,.1f,.25f,.55f}) {
            const V sun=unit(vec(c,1.f,c*.53f));
            for(int i=0;i<N;++i) {
                const V w=windowSun::sampleInside(sun,om,n,seed);
                const float a=windowSun::insidePdf(sun,om,n,w);
                const float b=windowSun::insidePdf(sun,om,n,unit(w));
                if(!(a>0.f && b>0.f && std::isfinite(a+b))) ++lost;
                const float err=fabsf(a-b)/(.10f+.5f*(a+b));
                if(err>.02f) ++large;
                mean+=err/(8*N);
                const V wl=random01(seed)>.32f?uniformDirection(seed):w;
                const float d=windowSun::insidePdf(sun,om,n,wl);
                energy+=.25/(PI*.32*d+.25*.68)/(8*N);
            }
        }
        std::printf("grazing n %.5f lost %d changes>2%% %d mean %.6g uniform %.7f\n",n,lost,large,mean,energy);
        assert(lost==0 && large<100 && mean<1.e-5 && std::abs(energy-1)<.004);
    }
}
// Evaluate a folded density independently as the sum over images,
// before clipping it to the side of a one-sided receiver. Probe both
// overlapping signs on the meridian and a sun off all symmetry planes.
static void internalImages() {
    constexpr int N=1<<13;
    constexpr float u=.25f/PI;
    unsigned seed=99411;
    double maxError=0.,maxMass=0.,maxMoment=0.;
    for(float n:{1.00001f,1.31f,1.518f,3.5f}) {
        for(V axis:{unit(vec(-.258819f,.965926f,0.f)),unit(vec(.42f,.8f,-.29f))}) {
            for(int half:{0,1,2,4,9,10,12}) for(int walls=0;walls<8;++walls) {
                const int mask=walls&~half,side=half|(mask<<4);
                SolarGuide g{};
                g.images=windowSun::Inside; g.mirrors=static_cast<unsigned char>(side);
                g.fraction=.32f; g.flat=axis; g.broad=.000011f; g.narrow=n;
                const int k=side&7;
                double mass=0.,mx=0.,my=0.,mz=0.;
                for(int i=0;i<N;++i) {
                    unsigned copy=seed;
                    const V a=windowSun::sampleInside(axis,g.broad,n,copy);
                    const V w=sampleSolar(g,seed);
                    assert(!windowSun::fold(side,w));
                    const float p=windowSun::density(g,w);
                    assert(p>0.f && std::isfinite(p));
                    if(k) assert(windowSun::density(g,windowSun::flip(w,k))==0.f);
                    double brute=0.;
                    for(int j=0;j<8;++j) {
                        V x=windowSun::flip(w,j);
                        double b=windowSun::insidePdf(axis,g.broad,n,x);
                        // Count equally likely outcomes of the four-bit draw.
                        int matches=0;
                        for(int m=0;m<16;m++) {
                            const int parity=m<8?0:(m&mask);
                            matches+=(j==parity || (j^k)==parity);
                        }
                        brute+=double(matches)*b/16.;
                    }
                    maxError=std::max(maxError,std::abs(p/brute-1.));
                    const V r=random01(seed)<g.fraction?w:uniformDirection(seed);
                    mass+=u/solarMix(g,u,r);
                    auto expected=[&](int bit,float v) {
                        if(bit==k) return side&8?-fabsf(v):fabsf(v);
                        return mask&bit?.5f*v:v;
                    };
                    mx+=w.x-expected(1,a.x);
                    my+=w.y-expected(2,a.y);
                    mz+=w.z-expected(4,a.z);
                }
                maxMass=std::max(maxMass,std::abs(mass/N-1.));
                maxMoment=std::max(maxMoment,std::max({std::abs(mx),std::abs(my),std::abs(mz)})/N);
            }
        }
    }
    std::printf("internal images max density %.6g mass %.6g first moment %.6g\n",maxError,maxMass,maxMoment);
    std::fflush(stdout);
    assert(maxError<2.e-6 && maxMass<.035 && maxMoment<.04);
}
static void crossingWaves() {
    assert(solarCoreShare(0.f,0.f,7)==.76f);
    assert(solarCoreShare(.1f,100.f,2)==.38f);
    for (int i=0;i<=32;++i) {
        const float dx=float(i)/512.f;
        float previous=1.f;
        for (int j=0;j<=64;++j) {
            const float folds=float(j)/16.f;
            const float b=solarCoreShare(dx,folds,7);
            assert(b>=.1139f && b<=previous);
            if(folds<=1.5f) assert(b==solarCoreShare(dx,folds,2));
            previous=b;
        }
    }
    unsigned seed=7252;
    SolarGuide g{};
    g.flat=unit(vec(.3f,1.f,.05f));
    g.core.center=unit(vec(.35f,1.f,.02f));
    g.broad=.05f; g.narrow=.007f; g.fraction=.8f;
    constexpr float u=1.f/(4.f*PI);
    constexpr int trials=200000;
    for(float folds:{.25f,2.f,6.f}) {
        g.blend=solarCoreShare(.003f,folds,7);
        double norm=0,core=0;
        for(int k=0;k<trials;++k) {
            const V wi=random01(seed)<g.fraction?sampleSolar(g,seed):uniformDirection(seed);
            const double q=solarMix(g,u,wi);
            assert(q>0. && std::isfinite(q));
            norm+=u/q;
            core+=solarLobe(g.core.center,wi,g.narrow)/q;
        }
        assert(std::abs(norm/trials-1.)<.022 && std::abs(core/trials-1.)<.022);
    }
}

int main() {
    crossingWaves();
    internalImages();
    interior();
    grazing();
    OfflineParams cfg{};
    cfg.waterGuide=4;
    params.offline=&cfg;
    params.camera[C_TIME]=37.5f;
    const V light=unit(vec(.46f,.81f,.35f));
    const float d[]={light.x,light.y,light.z};
    const V origin=vec(1000.f,64.f,-250.f);
    const double offset[]={origin.x,origin.y,origin.z};
    SurfaceColumn c{64.f,64.f,1.f,61.f};
    params.waves.surface={&c,1,1,origin.x-.5f,origin.z-.5f};
    const float n=1.3335f;
    const V p=origin-vec(0.f,1.f,0.f);
    const V flat=-solveInterface(-light,vec(0.f,1.f,0.f),1.f,n).refracted;
    const V impact=flat/flat.y+light*(1.5f/light.y);
    const Quad wallX=pane(1,-impact.x,impact.z,1),wallZ=pane(2,impact.x,-impact.z,6);
    KeyLight k{light,gray(1.f),{},.99999f,.00007f,true,.000011f};
    unsigned seed=1017;
    constexpr int N=1<<20;
    constexpr float u=1.f/(4.f*PI);
    for(int mode=0;mode<4;mode++) {
        windowSun::Builder b(d);
        b.add(pane(1,-impact.x,impact.z,0),offset); // solid wall
        if(mode&1)b.add(wallX,offset);
        if(mode&2)b.add(wallZ,offset);
        b.finish(cfg.windows);
        const auto g=waterSolarGuide(p,n,k,false);
        assert(g.mirrors==mode);
        assert(!waterSolarGuide(p+vec(30.f,0.f,0.f),n,k,false).mirrors);
        assert(!waterSolarGuide(p+vec(0.f,5.f,0.f),n,k,false).mirrors);
        double sum=0,sx=0,sz=0;
        for(int i=0;i<N;i++) {
            const V wi=random01(seed)<g.fraction?sampleSolar(g,seed):uniformDirection(seed);
            const float pdf=solarMix(g,u,wi);
            assert(pdf>0.f && std::isfinite(pdf));
            sum+=u/pdf;
            if(mode&1) sx+=solarLobe(mirrorAxis(flat,1),wi,mirrorRadius(g))/pdf;
            if(mode&2) sz+=solarLobe(mirrorAxis(flat,2),wi,mirrorRadius(g))/pdf;
        }
        std::printf("window %d unit integral %.7f x %.7f z %.7f\n",mode,sum/N,sx/N,sz/N);
        assert(std::abs(sum/N-1)<.004);
        if(mode&1)assert(std::abs(sx/N-1)<.02);
        if(mode&2)assert(std::abs(sz/N-1)<.02);
    }
    // An upper and a lower horizontal sheet exercise both signs of
    // receiver height. Clear plates and colour filters share only the
    // reflected proposal. All 15 nonempty masks include the BSDF.
    auto horizontal=[](float y,unsigned material) {
        return Quad{{{-8,y,-8},{-8,y,8},{8,y,8},{8,y,-8}},material};
    };
    for(unsigned kind:{0u,1u,2u,6u,7u}) {
        windowSun::Builder b(d,true);
        b.add(horizontal(4,kind),offset);
        b.add(horizontal(-5,kind),offset);
        b.finish(cfg.windows);
        Scatter v{};
        v.bsdf.ng=vec(0,1,0);
        const auto g=windowSun::inAir(p,k,v);
        const bool slab=kind==1 || kind==2 || kind==6;
        assert(g.images==(slab?1u<<windowSun::Through:0u));
        assert((g.fraction>0.f)==slab);
        v.bsdf.ng=vec(0,-1,0);
        assert(windowSun::inAir(p,k,v).images==(kind?1u<<windowSun::MirrorY:0u));
        v.medium=true;
        const auto both=windowSun::inAir(p,k,v);
        assert(both.images==(g.images|(kind?1u<<windowSun::MirrorY:0u)));
        assert(!windowSun::inAir(p+vec(50.f,0,0),k,v).images);
    }
    for(unsigned mask=1;mask<16;mask++) {
        SolarGuide g{};
        g.flat=light; g.fraction=.38f; g.broad=k.oneMinusCos*1.05f; g.images=mask;
        double full=0,integral[4]{};
        for(int i=0;i<N/2;i++) {
            const V wi=random01(seed)<g.fraction?sampleSolar(g,seed):uniformDirection(seed);
            const float pdf=solarMix(g,u,wi);
            assert(pdf>0.f && std::isfinite(pdf));
            full+=u/pdf;
            for(int a=0;a<4;a++) if(mask&(1u<<a)) {
                V dist=wi-windowSun::axis(light,a);
                if(dot3(dist,dist)<2.f*k.oneMinusCos) integral[a]+=1./(pdf*2.*PI*k.oneMinusCos);
            }
        }
        assert(std::abs(full/(N/2)-1)<.007);
        for(int i=0;i<4;i++) if(mask&(1u<<i)) assert(std::abs(integral[i]/(N/2)-1)<.034);
    }
    // A ceiling above a pool also sees the sky through reflected
    // directions. Add all overlapping proposals, including a smooth
    // horizontal interface and a rough water surface in the same scene.
    const float water=64.f;
    SurfaceColumn pool[64]{};
    for(auto& column:pool) column={water,water,1.f,water-3};
    params.waves.surface={pool,8,8,origin.x-4,origin.z-4};
    Scatter down{};
    down.bsdf.ng=vec(0,-1,0);
    const V high=origin+vec(0,.75f,0);
    for(float time:{-1.f,1.f}) {
        params.camera[C_TIME]=time;
        for(bool glass:{false,true}) {
            windowSun::Builder box(d,true);
            if(glass) box.add(horizontal(-1,1),offset);
            box.finish(cfg.windows);
            const auto g=windowSun::inAir(high,k,down);
            assert(g.images==(windowSun::Pool|(glass?1u<<windowSun::MirrorY:0u)));
            assert(g.narrow>=k.oneMinusCos && g.fraction>0.f);
            double sum=0,reflection=0;
            for(int s=0;s<N;s++) {
                const V wi=random01(seed)<g.fraction?sampleSolar(g,seed):uniformDirection(seed);
                const float q=solarMix(g,u,wi);
                sum+=u/q;
                const V delta=wi-windowSun::axis(g.flat,windowSun::MirrorY);
                if(dot3(delta,delta)<2.f*g.narrow) reflection+=1.f/(2.f*PI*g.narrow*q);
            }
            std::printf("pool time %.1f window %d sphere %.6f reflection %.6f\n",time,int(glass),sum/N,reflection/N);
            assert(std::abs(sum/N-1)<.007 && std::abs(reflection/N-1)<.02);
            assert(!(windowSun::inAir(high+vec(12,0,0),k,down).images&windowSun::Pool));
        }
    }
    SolarGuide overlap{};
    overlap.flat=vec(0,1,0); overlap.images=7; overlap.broad=k.oneMinusCos;
    const float pdf=windowSun::density(overlap,overlap.flat)*windowSun::massOfCap(overlap.broad);
    assert(std::abs(pdf*2.f*PI*k.oneMinusCos-1.f)<1.e-6f);
    std::puts("PASS water reflections, air-side images and dielectric exit proposals");
}
