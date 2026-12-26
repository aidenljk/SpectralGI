// Test the independent proposal, including its slope-space Jacobian.
// These statistics only measure where it samples. The walk is tested by WaterFieldTest.
#include "../../native/optics.cuh"
#include "../../native/solar_footprint.cuh"
#include <cassert>
#include <initializer_list>
#include <cstdio>

// The proposal may represent one wavelength or the whole visible packet.
// Integrate in an independent set of coordinates covering the unit disk
// and its unbounded tail, including oblique and nearly overhead sources.
static void packet() {
    constexpr float eta=.74865f, spread=.00284f, radius=.00470106f;
    const V up=vec(0,1,0);
    unsigned seed=9543;
    int core=0, tail=0;
    constexpr int samples=250000;
    double mean=0.;
    for(int i=0;i<samples;i++) {
        const float y=.035f+.965f*random01(seed);
        const V l=vec(sqrtf(1.f-y*y),y,0),a=vec(-y,l.x,0),b=vec(0,0,1);
        const V flat=-solveInterface(-l,up,1.f,1.f/eta).refracted;
        sunlight::Disk d{}, single{};
        assert(sunlight::project(d,{},0,flat,l,a,b,radius,eta,-1,{},spread)>0);
        assert(sunlight::project(single,{},0,flat,l,a,b,radius,eta,-1,{})>0);
        assert(fabsf(d.inverse)<=1.00001f*fabsf(single.inverse));
        // The transmitted centres of the extreme indices must fall inside
        // the enlarged footprint of a flat interface.
        for(float delta:{-spread,spread}) {
            const V w=-solveInterface(-l,up,1.f,1.f/(eta+delta)).refracted;
            const float rel=sunlight::density(d,w)/sunlight::density(d,flat);
            assert(rel>.45f);
        }
        const V v=sunlight::sample(d,seed);
        const float x=(v.x/v.y-d.center.x)/d.u.x, z=v.z/(v.y*d.v.z);
        core+=x*x+z*z<.5f;
        tail+=x*x+z*z>1.f;
        // Draw independently from q=r^2=u/(1-u); transform to solid angle.
        const float u=random01(seed), r=sqrtf(u/(1-u)), t=2.f*PI*random01(seed);
        const V w=unit(d.center+(d.u*cosf(t)+d.v*sinf(t))*r);
        const float weight=sunlight::density(d,w)*PI*w.y*w.y*w.y/(fabsf(d.inverse)*(1-u)*(1-u));
        assert(std::isfinite(weight));
        mean+=weight;
    }
    printf("packet normalized %.6f core %.5f tail %.5f\n",mean/samples,double(core)/samples,double(tail)/samples);
    assert(fabs(mean/samples-1.)<.008 && fabs(double(core)/samples-.5)<.004 && fabs(double(tail)/samples-.04)<.002);
}
static void step() {
    // A short, sloping path in a stepped river. The outgoing rays
    // intersect the higher column, one block above the local level.
    SurfaceColumn cells[8]{};
    SurfaceGrid grid{};
    grid.x=330; grid.z=58; grid.width=8; grid.height=1; grid.columns=cells;
    for(int j=0;j<8;j++) cells[j].water=j<3?62.8879f:61.94f;
    float c[CAMERA_FLOATS]{};
    c[C_TIME]=1903.906f;
    const WaveField field=waterField(0,0,c,grid);
    const V up=vec(0,1,0),sun=unit(vec(-.775f,.632f,0)),side=vec(-sun.y,sun.x,0);
    constexpr float eta=1.3335f,r=.00470106f;
    const V flat=-solveInterface(-sun,up,1.f,eta).refracted;
    int seen[2]{},total=0;
    unsigned seed=891451;
    for(int j=0;j<4096;j++) {
        const V p=vec(334.16f+random01(seed)*.16f,60,58.28f+random01(seed)*.5f);
        const float local=cells[4].water-p.y, projected=sunlight::projectedDepth(grid,p,flat,local);
        assert(projected==cells[2].water-p.y);
        for(int i=0;i<2;i++) {
            sunlight::Disk disk{};
            const float h=i?projected:local;
            if(!sunlight::project(disk,p,h,flat,sun,side,vec(0,0,1),r,1.f/eta,c[C_TIME],field)) continue;
            const V w=sunlight::sample(disk,seed);
            const V x=p+w*(projected/w.y);
            const V n=waterNormal(up,x,c[C_TIME],field);
            const Interface f=solveInterface(w,-n,eta,1.f);
            const V e=f.refracted-sun;
            seen[i]+=columnAt(grid,x)==2 && f.fresnel<1.f && dot3(e,e)<r*r;
            assert(sunlight::density(disk,w)>0.f);
        }
        ++total;
    }
    std::printf("stepped shoreline disc hits: vertical %d, projected %d of %d\n",seen[0],seen[1],total);
    assert(seen[1]>.70f*total && seen[1]>seen[0]+.3f*total);
    // A cycle, a storey above, or a missing column must keep the
    // original guess. It does not veto the physical path.
    const V point=vec(334.2f,60,58.5f);
    cells[2].water=61.f;
    assert(sunlight::projectedDepth(grid,point,flat,1.94f)==1.94f);
    cells[2].water=80.f;
    assert(sunlight::projectedDepth(grid,point,flat,1.94f)==1.94f);
    assert(sunlight::projectedDepth({},point,flat,1.94f)==1.94f);
}

int main() {
    step();
    packet();
    constexpr float ior=1.3335f, r=.00470106f;
    const V up=vec(0.f,1.f,0.f);
    unsigned seed=44721;
    for(int weather=-1;weather<=3;++weather) {
        float c[CAMERA_FLOATS]{};
        c[C_WIND]=.27f; c[C_SPEED]=8.f; c[C_SWELL]=1.2f; c[C_TIME]=weather<0?-1.f:312.5f;
        c[C_FEATURES]=WATER_WAVES; c[C_PRECIP]=weather==3?1.f:0.f;
        const WaveField waves=waterField(0,0,c,{});
        int active=0, seen=0, center=0, zero=0, total=0;
        double areaError=0;
        constexpr int trials=24000;
        for(int i=0;i<trials;++i) {
            const V p=vec(40*random01(seed),0,40*random01(seed));
            const float h=weather<1?.4f:weather==1?1.8f:4.5f;
            const float mu=.15f+.85f*random01(seed);
            const V L=vec(sqrtf(1-mu*mu),mu,0.f);
            const V U={-mu,L.x,0.f},Vaxis={0.f,0.f,1.f};
            const V flat=-solveInterface(-L,up,1.f,ior).refracted;
            sunlight::Disk d{};
            float blend=sunlight::project(d,p,h,flat,L,U,Vaxis,r,1.f/ior,c[C_TIME],waves);
            assert(blend>=0.f && blend<=1.f);
            if(!blend) continue;
            active++;
            auto onDisk=[&](V w){
                V X=p+w*(h/w.y);
                V N=waterNormal(up,X,c[C_TIME],waves);
                const Interface event=solveInterface(w,-N,ior,1.f);
                V diff=event.refracted-L;
                return event.fresnel<1 && dot3(diff,diff)<r*r;
            };
            center+=onDisk(unit(d.center));
            if(weather<0) {
                // Across a flat interface, solid angles obey Etendue conservation.
                const V u=unit(d.center);
                const double light=PI*pow(1.06*r,2)*mu/(ior*ior*flat.y);
                const double predicted=1./sunlight::density(d,u);
                areaError=fmax(areaError,fabs(predicted/light-1.));
            }
            for(int j=0;j<12;++j) {
                const V wi=sunlight::sample(d,seed);
                auto pdf=sunlight::density(d,wi);
                assert(pdf>=0.f && std::isfinite(pdf) && fabsf(dot3(wi,wi)-1.f)<2.e-6f);
                zero+=!(pdf>0);
                seen+=onDisk(wi);
                total++;
            }
        }
        printf("weather %2d proposals %5d/%d centers %.4f hits %.4f zero %d/%d flat rel err %.8f\n",
               weather,active,trials,double(center)/active,double(seen)/total,zero,total,areaError);
        assert(active>trials/8 && !zero && areaError<1.e-5);
        if(weather<0) assert(seen>.87*total && center==trials);
    }
}
