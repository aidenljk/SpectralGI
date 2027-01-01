// Independent integration in water-surface area, checked against
// resampling in solid angle. One block from the water level, on land.
#include "../../native/optics.cuh"
#include "../../native/spectrum.cuh"
#include "../../native/graphics_eval.cuh"
#include "../../native/surface_grid.h"
#include "../../native/sea/spectrum.cuh"
#include <vector>
#include <ctime>
static Params params{};
#include "../../native/scene.cuh"
#include "../../native/offline.cuh"
#include "../../native/live/solar_pool.cuh"
#include <cassert>
#include <cstdio>

static const V p=vec(0,1,0);
static const V up=vec(0,1,0);
static const V sourceDirection=unit(vec(-.98274f,.185f,0));

static double light(V x,V d) {
    const V n=waterNormal(up,x,params.camera[C_TIME],params.waves);
    const V diff=d-n*(2.f*dot3(d,n))-sourceDirection;
    if(dot3(diff,diff)>2.f*SUN_1MC) return 0.;
    // Unpolarized air/water Fresnel. Receiver cosine is -d.x.
    const double c=-dot3(d,n),eta=1.3335,t=std::sqrt(1.-(1.-c*c)/(eta*eta));
    const double s=(c-eta*t)/(c+eta*t),a=(eta*c-t)/(eta*c+t);
    return -.5*d.x*(s*s+a*a);
}

// Fixed planar rectangle, completely unrelated to the sampling lobes.
// With h=1, dOmega = dA / |x-p|^3.
static double quadrature(int nx,int nz) {
    double sum=0.;
    for(int j=0;j<nz;++j) for(int i=0;i<nx;++i) {
        V x=vec(-3.f-11.f*(i+.5f)/nx,0.f,(j+.5f)*(2.f/nz)-1.f);
        const V d=x-p;
        const double r=std::sqrt(dot3(d,d));
        sum+=light(x,d*float(1./r))/(r*r*r);
    }
    return sum*(22./nx/nz)/(2.*PI*SUN_1MC);
}

// Integrate the two conditional densities against both the ordinary
// sampler (also used by bidirectional methods) and the resampled one.
// A missing component or a second RIS correction changes these totals.
static void airMixture(const SolarGuide& g) {
    assert(g.glint && g.glint<235 && g.core.inverse!=0.f);
    constexpr int M=1<<18;
    for(bool ris:{false,true}) {
        unsigned seed=830013;
        double core=0.,wide=0.;
        for(int j=0;j<M;++j) {
            float inv=1.f;
            const V d=ris?windowSun::resample(g,p,seed,inv):windowSun::sample(g,seed);
            const float pdf=windowSun::density(g,d);
            assert(pdf>0.f && std::isfinite(pdf));
            core+=inv*sunlight::density(g.core,-d)/(pdf*M);
            wide+=inv*shore::density(shore::image(g),d)/(pdf*M);
        }
        std::printf("air-side components ris %d disk %.7f broad %.7f\n",ris,core,wide);
        assert(std::abs(core-1.)<.015 && std::abs(wide-1.)<.015);
    }
}

// With both a window and water in view, each image must still integrate
// to one against the joint density, including when they overlap.
static void mixedImages(SolarGuide g) {
    g.glint=0;
    constexpr int M=1<<18;
    g.images=shore::Pool|(1u<<windowSun::MirrorX)|(1u<<windowSun::MirrorY);
    for(bool ris:{false,true}) {
        unsigned seed=68102;
        double unit=0.,water=0.,x=0.,y=0.;
        for(int i=0;i<M;i++) {
            float scale=1.f;
            const V d=ris?windowSun::resample(g,p,seed,scale):windowSun::sample(g,seed);
            const float pdf=windowSun::density(g,d);
            assert(pdf>0.f && std::isfinite(pdf) && scale>0.f && scale<=8.f);
            const double w=scale/(M*pdf);
            unit+=scale/M;
            water+=w*shore::density(shore::image(g),d);
            auto check=[&](int image) {
                const V delta=d-windowSun::axis(g.flat,image);
                return w*windowSun::capWeight(dot3(delta,delta),g.broad)/
                       (2.*PI*g.broad*windowSun::massOfCap(g.broad));
            };
            x+=check(windowSun::MirrorX); y+=check(windowSun::MirrorY);
        }
        std::printf("mixed RIS %d mass %.6f water %.6f mirror %.6f %.6f\n",ris,unit,water,x,y);
        for(double value:{unit,water,x,y}) assert(std::abs(value-1.)<.025);
    }
}

// Each of the four reflected directions has unit Jacobian. Test the
// actual draw and density together against independent uniform directions.
// Use asymmetric images, overlapping images and the coincident limit.
static void liveImages(const SurfaceGrid& grid) {
    using namespace solarPool;
    auto saved=params.waves;
    params.camera[C_TIME]=1.f;
    params.camera[C_SWELL]=1.1f;
    params.camera[C_SPEED]=5.f;
    params.waves.surface=grid;
    constexpr int n=1<<20;
    const float base=.25f/PI;
    for(V axis:{unit(vec(.82f,.198f,-.52f)),sourceDirection,unit(vec(.001f,.27f,-.93f))}) {
        KeyLight sun{axis,gray(1.f),{},SUN_COS,2.f*PI*SUN_1MC,true,SUN_1MC};
        auto g=surface(sun,p,gray(0.f),.15f);
        assert(share(g)>.1f && share(g)<.5f);
        const auto image=lobe(axis);
        double mass[4]={},uniform=0.,sky=0.;
        unsigned hits=0,state=5167883;
        for(int i=0;i<n;++i) {
            V wi{};
            if(draw(g,hash32(unsigned(i)+93173),wi)) hits++;
            else {
                const float y=2.f*random01(state)-1.f;
                const float r=sqrtf(fmaxf(0.f,1.f-y*y)),t=2.f*PI*random01(state);
                wi=vec(r*cosf(t),y,r*sinf(t));
            }
            const float pdf=surfacePdf(g,wi,base);
            assert(pdf>0.f && std::isfinite(pdf));
            const double inv=1./(n*pdf);
            uniform+=base*inv;
            sky+=fmaxf(wi.y,0.f)*inv/PI;
            for(int j=0;j<4;++j) {
                const V reflected=vec(j&1?-wi.x:wi.x,wi.y,j&2?-wi.z:wi.z);
                mass[j]+=shore::density(image,reflected)*inv;
            }
        }
        std::printf("live fraction %.5g uniform %.6f sky %.6f images %.6f %.6f %.6f %.6f\n",
                    double(hits)/n,uniform,sky,mass[0],mass[1],mass[2],mass[3]);
        assert(std::abs(double(hits)/n-share(g))<.002);
        assert(std::abs(uniform-1.)<.004 && std::abs(sky-1.)<.009);
        for(auto value:mass) assert(std::abs(value-1.)<.035);
        sun.sun=false;
        auto moon=surface(sun,p,gray(0.f),1.f);
        V d{};
        assert(share(moon)==0.f && !draw(moon,0,d) && surfacePdf(moon,up,base)==base);
        sun.sun=true;
        assert(share(surface(sun,p,up,1.f))==0.f);
        params.waves.surface={};
        assert(share(surface(sun,p,gray(0.f),1.f))==0.f);
        params.waves.surface=grid;
    }
    params.waves=saved;
}

static void integrate(float wind,float time,const SurfaceGrid& grid) {
    params.camera[C_TIME]=time;
    params.camera[C_FEATURES]=wind>=0?WATER_WAVES:0;
    params.camera[C_SWELL]=1.f;
    params.camera[C_SPEED]=wind;
    params.camera[C_WIND]=.45f;
    params.waves=waterField(0,0,params.camera,grid);
    Scatter v{}; v.bsdf.ng=vec(-1,0,0);
    KeyLight key{sourceDirection,gray(1),{},SUN_COS,2.f*PI*SUN_1MC,true,SUN_1MC};
    const SolarGuide surface=windowSun::inAir(p,key,v);
    assert(surface.images==shore::Pool && surface.glint==0);
    v.medium=true;
    const SolarGuide g=windowSun::inAir(p,key,v);
    assert(g.images==shore::Pool && g.narrow>g.broad && g.blend==1.f);
    if(wind>10.f) { airMixture(g); mixedImages(g); }
    const double coarse=quadrature(3072,512),target=quadrature(6144,1024);
    constexpr int N=1<<18;
    double mean=0.,sq=0.,unitWeight=0.;
    unsigned seed=77981;
    for(int i=0;i<N;++i) {
        float weight=0.f;
        const V d=windowSun::resample(g,p,seed,weight);
        assert(weight>0.f && weight<=8.f);
        unitWeight+=weight/N;
        if(d.y>=0.f) continue;
        const V x=p-d/d.y;
        if(x.x< -14.f || x.x> -3.f || fabsf(x.z)>1.f) continue;
        const float density=windowSun::density(g,d);
        assert(density>0 && std::isfinite(density));
        const double z=weight*light(x,d)/(density*key.solid);
        mean+=z/N;
        sq+=z*z/N;
    }
    const double se=std::sqrt(std::max(0.,sq-mean*mean)/(N-1));
    std::printf("wind %.1f time %.2f unit %.6f coarse %.7f fine %.7f MC %.7f SE %.7f\n",
                wind,time,unitWeight,coarse,target,mean,se);
    std::fflush(stdout);
    v.aquatic=false;
    v.g=.76f;
    v.wo=unit(vec(1,.1f,-.08f));
    double mass=0.,mu=0.,estimate=0.,sqEstimate=0.;
    constexpr int M=1<<18;
    for(int i=0;i<M;++i) {
        V d=samplePhase(v,seed);
        bool chosen=false;
        const float weight=solarPool::sample(key,p,v,d,seed,chosen);
        assert(weight>=0.f && std::isfinite(weight));
        mass+=weight/M;
        mu-=weight*dot3(d,v.wo)/M;
        if(d.y>=0.f) continue;
        const V x=p-d/d.y;
        if(x.x< -14.f || x.x> -3.f || fabsf(x.z)>1.f) continue;
        // Divide out the phase function to recover the same independent
        // water-area integral as the spectral sampler above.
        const double z=weight*light(x,d)/(phasePdf(v,-v.wo,d)*key.solid);
        estimate+=z/M;
        sqEstimate+=z*z/M;
    }
    const double spread=std::sqrt(std::max(0.,sqEstimate-estimate*estimate)/(M-1));
    std::printf("mixture mass %.6f phase %.6f irradiance %.7f target %.7f SE %.7f\n",
                mass,mu,estimate,target,spread);
    std::fflush(stdout);
    assert(std::abs(mass-1)<.003 && std::abs(mu-v.g)<.003);
    assert(std::abs(estimate-target)<5*spread+.012*target);
    assert(std::abs(unitWeight-1.)<.012);
    assert(std::abs(coarse-target)<.04*target);
    assert(target>0 && std::abs(mean-target)<5*se+.008*target && se<.035*target);
}

// Integrate the actual Fourier modes before the geometric limiter.
// The spatial mean of the square of a real travelling sinusoid is A²/2.
// Project the gradient onto wind-aligned axes. Averaging over bearings
// removes most of the finite lattice's directional variation.
static void checkWindRms() {
    constexpr int directions=16;
    double worst=0.;
    for(float speed:{.75f,1.f,1.5f,2.f,2.5f,3.8f,6.f,10.f,18.f,28.f}) {
        double along=0.,across=0.;
        for(int j=0;j<directions;j++) {
            const float phase=2*PI*j/directions;
            const float c=cosf(phase),s=sinf(phase);
            const sea::Wind wind{speed,c,s,1.f,8};
            for(int band=0;band<sea::BANDS;band++) {
                const float k=2*PI/sea::period(band);
                for(int y=0;y<sea::N;y++) for(int x=0;x<sea::N;x++) {
                    const auto a=sea::mode(wind,band,x,y);
                    const double e=.5*double(a.w)*a.w/directions;
                    const double u=(x<sea::N/2?x:x-sea::N)*k;
                    const double v=(y<sea::N/2?y:y-sea::N)*k;
                    along+=e*(u*c+v*s)*(u*c+v*s);
                    across+=e*(v*c-u*s)*(v*c-u*s);
                }
            }
        }
        const double rms=shore::alongWind(speed);
        worst=std::max(worst,std::abs(rms/std::sqrt(along)-1.));
        worst=std::max(worst,std::abs(rms*shore::acrossWind/std::sqrt(across)-1.));
    }
    std::printf("wind slope fit max relative error %.7f\n",worst);
    assert(worst<.04);
}

static void testDensity(V l,float wind) {
    SolarGuide g{};
    g.flat=l; g.images=shore::Pool;
    g.broad=SUN_1MC; g.narrow=g.broad+.5f*wind*wind;
    const auto a=shore::image(g);
    // In normalized slope coordinates the radial CDF is r²/(1+r²).
    // Recover the original random number and compute the Jacobian
    // from the slope-to-direction projection independently.
    unsigned seed=74621;
    double err=0.,mass=0.;
    constexpr int N=1<<17;
    for(int i=0;i<N;++i) {
        const float u=random01(seed),v=random01(seed);
        const V d=shore::sample(a,u,v);
        const double mu=dot3(d,a.d);
        assert(mu>0.);
        const double along=dot3(d,a.t);
        const double x=along/(mu*a.x),y=(dot3(d,a.b)-along*a.shear)/(mu*a.z);
        err=std::max(err,std::abs((x*x+y*y)/(1.+x*x+y*y)-u));
        const double jac=PI*a.x*a.z*mu*mu*mu/((1.-u)*(1.-u));
        mass+=jac*windowSun::density(g,d)/N;
    }
    std::printf("slope %.4f incidence %.4f max CDF error %.7g integral %.7f\n",wind,l.y,err,mass);
    std::fflush(stdout);
    assert(err<.0001 && std::abs(mass-1.)<.0001);
}

// The same path reflects at all three indices. Integrate over the
// provisional index and both outcomes, including mixed TIR at a critical
// angle. The reflected vector must equal each lane's Fresnel power.
static void dispersiveReflection() {
    const V saved=sun();
    unsigned seed=82;
    float error=0.f;
    int mixed=0;
    for(auto b:{Boundary{0,3,{}},Boundary{3,0,{}},Boundary{0,2,{}},Boundary{6,0,{}},Boundary{3,3,{}}})
    for(float slope:{-.25f,0.f,.155f}) for(int j=1;j<=1000;j++) {
        const float v=j*.001f;
        const V in=vec(sqrtf(fmaxf(0.f,1.f-v*v)),-v,0),n=unit(vec(slope,1.f,0.f));
        Interface f[3];
        for(int i=0;i<3;i++) {
            f[i]=waveFrame::solve(in,up,n,indexOf(b.from,i),indexOf(b.to,i));
            assert(maximum(f[i].reflected-f[0].reflected)==0.f && maximum(f[0].reflected-f[i].reflected)==0.f);
        }
        mixed+=(f[0].fresnel<1.f)!=(f[2].fresnel<1.f);
        for(int i=0;i<3;i++) params.camera[C_SUN+i]=component(f[0].reflected,i);
        for(bool pool:{false,true}) {
            float coin[3];
            const bool glint=pool && inKeyCone(keyLight(),f[0].reflected);
            const V response=solarPool::reflectionWeight(in,up,n,b,glint);
            for(int i=0;i<3;i++) coin[i]=shore::reflectionChance(f[i].fresnel,glint);
            const float q=(coin[0]+coin[1]+coin[2])/3.f;
            for(int i=0;i<3;i++) {
                error=fmaxf(error,fabsf(component(response,i)*q-f[i].fresnel));
                unsigned copy=seed;
                const bool chosen=random01(copy)<coin[i];
                int band=i;
                V weight=gray(1.f);
                assert(solarPool::splitBand(f[i],pool,seed,weight,band,in,up,n,b)==chosen);
                assert(seed==copy && band==(chosen?-1:i));
                for(int k=0;k<3;k++) {
                    const float a=component(weight,k);
                    if(chosen) assert(a==component(response,k));
                    else error=fmaxf(error,fabsf(a*(1.f-coin[i])/3.f-(k==i?1.f-f[i].fresnel:0.f)));
                }
            }
        }
    }
    for(int i=0;i<3;i++) params.camera[C_SUN+i]=component(saved,i);
    std::printf("conditional reflection peak error %.7g, mixed TIR %d\n",error,mixed);
    std::fflush(stdout);
    assert(error<1.e-6f && mixed>0);
}

static void glintCoin() {
    params.camera[C_DAYLIGHT]=params.camera[C_SUN+1]=1.f;
    const V sun=keyLight().dir;
    unsigned seed=79571;
    for(float f:{0.f,.02f,.36f,.89f,.95f,1.f}) {
        constexpr int count=1<<18;
        double reflected=0.,transmitted=0.;
        for(int i=0;i<count;++i) {
            V weight=gray(1.f);
            if(solarPool::reflect({sun,-sun,f,1.f},true,seed,weight)) reflected+=weight.x/count;
            else transmitted+=weight.x/count;
        }
        assert(std::abs(reflected-f)<.006 && std::abs(transmitted-(1-f))<.012);
        for(bool active:{true,false}) {
            V weight=gray(1.f);
            unsigned check=seed;
            const bool reference=random01(check)<f;
            assert(solarPool::reflect({active?-sun:sun,sun,f,1.f},active,seed,weight)==reference);
            assert(weight.x==1.f && seed==check);
        }
    }
}

// Integrate a unit solar disk below a planar water surface. Snell's
// projected solid angle relation gives the answer without any guide PDF.
static void refractedDisk() {
    params.camera[C_TIME]=-1.f;
    unsigned seed=7673;
    const V receiver=vec(0,-2,0);
    for(V light:{up,unit(vec(.4f,.65f,.1f)),sourceDirection}) {
        const float n=1.3335f;
        KeyLight k{light,gray(1.f),{},SUN_COS,2.f*PI*SUN_1MC,true,SUN_1MC};
        double mass=0.,disc=0.;
        Scatter v{};
        v.wo=up;
        v.bsdf.diffuse=gray(.5f);
        v.bsdf.ng=v.bsdf.ns=up;
        v.bsdf.lambertOnly=true;
        constexpr int count=1<<18;
        for(int i=0;i<count;++i) {
            V w,T=gray(1.f);
            float pdf=0.f;
            bool guided=false;
            if(!solarPool::below(k,receiver,n,v,w,seed,guided,pdf,T)) continue;
            assert(fabsf(pdf-w.y/PI)<1.e-5f);
            mass+=T.x/count;
            const auto b=solveInterface(w,-up,n,1.f);
            if(b.fresnel<1.f && inKeyCone(k,b.refracted)) disc+=T.x/count;
        }
        const double target=.5*light.y*k.solid*(1.-SUN_1MC*.5)/(PI*n*n);
        std::printf("underwater mean %.7f projected disk %.8g expected %.8g\n",mass,disc,target);
        std::fflush(stdout);
        assert(std::abs(mass-.5)<.004 && std::abs(disc/target-1)<.035);
    }
}

// The local atlas ends at x=-16. Check discovery, the sampling
// density, and the cases where an in-bounds miss must remain a miss.
static void distantMist(SurfaceGrid grid) {
    const auto saved=params.waves;
    const float time=params.camera[C_TIME];
    params.camera[C_TIME]=-1.f;
    params.waves.surface=grid;
    Scatter fog{};
    fog.medium=true;
    const KeyLight key{sourceDirection,gray(1),{},SUN_COS,2.f*PI*SUN_1MC,true,SUN_1MC};
    const V outside=vec(-11.f,2.f,0.f);
    assert(!windowSun::inAir(outside,key,fog).images);
    auto g=windowSun::inAir(outside,key,fog,true);
    assert(g.images==shore::Pool && g.blend==2.f && g.narrow==g.broad);
    assert(g.fraction>0.f && g.fraction<1.f);
    unsigned state=883;
    for(int i=0;i<2048;++i) {
        const V w=windowSun::sample(g,state);
        const float q=windowSun::density(g,w);
        assert(q>0.f && std::isfinite(q));
    }
    // The image of the entire disk lies outside the surveyed square.
    // Its solid angle is known analytically, independent of the phase
    // function or the width of the importance sampling tails.
    fog.wo=vec(0,0,-1); fog.g=.43f;
    double mass=0.;
    constexpr int count=1<<18;
    for(int i=0;i<count;++i) {
        const V d=random01(state)<g.fraction?sampleSolar(g,state):samplePhase(fog,state);
        const float q=solarMix(g,phasePdf(fog,-fog.wo,d),d);
        assert(q>0.f && std::isfinite(q));
        const V r=vec(d.x,-d.y,d.z)-key.dir;
        if(dot3(r,r)<2.f*key.oneMinusCos) {
            assert(d.y<0.f && columnAt(grid,outside-d*(outside.y/d.y))<0);
            mass+=1./(double(count)*key.solid*q);
        }
    }
    std::printf("off-map disk mass %.6f\n",mass);
    assert(std::abs(mass-1.)<.016);
    assert(!windowSun::inAir(p+vec(4,0,0),key,fog,true).images);
    // An off-map receiver looking back onto dry terrain.
    assert(!windowSun::inAir(vec(20,1,0),key,fog,true).images);
    assert(!windowSun::inAir(vec(-20,0,0),key,fog,true).images);
    assert(!windowSun::inAir(vec(-20,160,0),key,fog,true).images);
    fog.medium=false;
    fog.bsdf.ng=vec(-1,0,0);
    assert(!windowSun::inAir(outside,key,fog,true).images);
    fog.medium=true;
    params.camera[C_TIME]=3.f;
    g=windowSun::inAir(outside,key,fog,true);
    assert(g.images==shore::Pool && g.narrow>g.broad);
    params.waves.surface.levels=SurfaceGrid::Dry;
    assert(!windowSun::inAir(outside,key,fog,true).images);
    params.waves=saved;
    params.camera[C_TIME]=time;
}

// A camera sees a vertical cliff across a shallow lake. The reflection
// of a low sun in the mean surface lands eight blocks beyond the shore.
// A modest local slope moves it back onto the water. A tilted but planar
// mirror gives an analytic solid angle for the entire source.
static void bank(OfflineParams& cfg) {
    const auto saved=params.waves;
    const float time=params.camera[C_TIME];
    params.camera[C_TIME]=3045.f;
    params.waves={};
    weather::SurfaceTile pool;
    pool.add({{{32,0,-10},{32,0,10},{64,0,10},{64,0,-10}},3});
    weather::SurfaceAtlas atlas;
    atlas.begin(0,-64,128);
    atlas.merge(0,0,0,pool);
    atlas.finish();
    const auto grid=atlas.view(0,0,atlas.data.data());
    params.waves.surface=grid;
    const V origin=vec(118.f,18.08f,.0273f),normal=vec(-1,0,0);
    const V aim=unit(vec(-.973319f,-.229192f,-.011019f));
    const KeyLight key{unit(vec(-.9821f,.1885f,0)),gray(1.f),{},SUN_COS,2.f*PI*SUN_1MC,true,SUN_1MC};
    Scatter wall{};
    wall.bsdf.ng=normal;
    cfg.shoreFootprint=0;
    assert(!windowSun::inAir(origin,key,wall).images);
    cfg.shoreFootprint=1;
    const auto g=windowSun::inAir(origin,key,wall);
    assert(g.images==shore::Pool && g.blend==origin.y && g.narrow>g.broad);
    assert(g.fraction>0 && g.fraction<.5f);
    assert(!windowSun::inAir(origin+vec(0,0,-41),key,wall).images);
    assert(!windowSun::inAir(origin-vec(0,19,0),key,wall).images);
    const float ordinary=-aim.x/PI;
    const float mixed=solarMix(g,ordinary,aim);
    assert(mixed>8.f*ordinary);
    const V m=unit(key.dir-aim);
    const Frame frame=frameOf(normal);
    unsigned seed=260011;
    constexpr int count=1<<21;
    double sum=0.,sq=0.;
    for(int i=0;i<count;i++) {
        V wi;
        if(random01(seed)<g.fraction) wi=sampleSolar(g,seed);
        else {
            const float u=random01(seed),phi=random01(seed)*(2.f*PI);
            wi=toWorld(frame,vec(sqrtf(u)*cosf(phi),sqrtf(u)*sinf(phi),sqrtf(1.f-u)));
        }
        const V v=wi-m*(2.f*dot3(wi,m))-key.dir;
        if(dot3(v,v)>2.f*key.oneMinusCos) continue;
        assert(shore::estimate(grid,origin,wi,0.f)>0.f);
        const float c=dot3(normal,wi);
        const double w=c/(double(key.solid)*solarMix(g,c/PI,wi));
        sum+=w;
        sq+=w*w;
    }
    const double mean=sum/count,expected=-aim.x*(1.-.5*key.oneMinusCos);
    const double se=std::sqrt((sq/count-mean*mean)/(count-1));
    std::printf("bank density ratio %.3f, directional mean %.5f expected %.5f se %.5f\n",
                mixed/ordinary,mean,expected,se);
    assert(se<.043 && std::abs(mean-expected)<4.*se);
    cfg.shoreFootprint=0;
    params.waves=saved;
    params.camera[C_TIME]=time;
}

int main() {
    refractedDisk();
    glintCoin();
    dispersiveReflection();
    OfflineParams cfg{};
    params.offline=&cfg; cfg.waterGuide=4;
    bank(cfg);
    weather::SurfaceTile pool;
    pool.add({{{-14,0,-12},{-14,0,12},{-3,0,12},{-3,0,-12}},3});
    weather::SurfaceAtlas atlas;
    atlas.begin(-16,-16,32);
    atlas.merge(0,0,0,pool);
    atlas.finish();
    auto grid=atlas.view(0,0,atlas.data.data());
    assert(grid.levels==SurfaceGrid::Flat);
    distantMist(grid);
    const V d=shore::axis(sourceDirection);
    assert(shore::depth(grid,p,d)==1.f);
    assert(shore::depth(grid,p+vec(4,0,0),d)==0.f);
    // The near point can be outside the map. A projected point still
    // has to land on water, even if the entire lake has a single level.
    assert(shore::depth(grid,vec(18,4.5f,0),d)==4.5f);
    auto terraces=grid;
    terraces.levels=SurfaceGrid::Mixed;
    terraces.pool=3.f;
    assert(shore::depth(terraces,p,d)==1.f && shore::depth(terraces,p+vec(0,0,-14),d)==0.f);
    for(V l:{sourceDirection,up,unit(vec(.9f,.04f,.5f)),unit(vec(.2f,.8f,-.45f))})
        for(float a:{.015f,.18f}) testDensity(l,a);
    checkWindRms();
    {
        const auto old=params.waves;
        std::vector<float> water(sea::LAYERS*sea::PADDED);
        params.waves.ocean.height=water.data();
        params.camera[C_SWELL]=1.f;
        for(float speed:{.25f,3.8f,28.f}) for(float angle:{-1.2f,.32f,3.9f}) {
            params.camera[C_SPEED]=speed;
            params.camera[C_WIND]=angle;
            for(V l:{sourceDirection,up,unit(vec(.9f,.04f,.5f)),unit(vec(.2f,.8f,-.45f))})
                testDensity(l,.035f);
        }
        params.waves=old;
    }
    liveImages(grid);
    integrate(-1,2.5f,grid);
    integrate(2,13.25f,grid);
    integrate(14,2.5f,grid);
    std::puts("PASS bank projection, directional Jacobian and resampled solar integral");
}
