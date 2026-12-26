#include "../../native/optics.cuh"
#include "../../native/atmosphere/transport.cuh"
#include "../../native/atmosphere/finite.cuh"
#include <cassert>
#include <cstdio>
#include <vector>
#include <algorithm>
#include <cmath>
#include <random>
#include <array>

using namespace atmosphere;
namespace {
void checkFinite(V x) {
    for(int k=0;k<3;++k) assert(std::isfinite(component(x,k)) && component(x,k)>=0.f);
}
float delta(V x,V y) {
    x=x-y;
    return std::max({std::abs(x.x),std::abs(x.y),std::abs(x.z)});
}

// A small portable solve uses the same formal transport but an independent
// scheduling order. No GPU, game, or proprietary SDK in the unit test.
struct Problem {
    Grid g;
    std::vector<F4> columns,first,field,bounce,irradiance;
    std::vector<Weight> matrix;
    Problem(Grid shape,float turbidity):g(shape),columns(AIR_X*AIR_H),first(cells(g)*directions(g)),
        field(first.size()),bounce(first.size()),irradiance(g.suns),
        matrix(g.heights*directions(g)*directions(g)) {
        g.columns=columns.data();
        g.source=bounce.data();
        g.radiance=field.data();
        g.first=first.data();
        g.matrix=matrix.data();
        g.irradiance=irradiance.data();
        g.turbidity=turbidity;
        for(int y=0;y<AIR_H;++y) for(int x=0;x<AIR_X;++x)
            columns[y*AIR_X+x]=four(columnsAt(x,y),0.f);
    }
    void phaseTest() {
        float furnace=0.f,reciprocity=0.f;
        const int n=directions(g);
        for(int h=0;h<g.heights;h++) {
            std::vector<Weight> scale(n,{1,1}),next(n);
            std::vector<float> mass(n);
            float area=0.f;
            for(int j=0;j<n;++j) {
                mass[j]=ordinate(g,h,j).weight;
                area+=mass[j];
            }
            assert(fabsf(area-1.f)<.00001f);
            for(int pass=0;pass<12;pass++) {
                for(int d=0;d<n;d++) next[d]=updateScale(g,h,d,scale.data());
                scale.swap(next);
            }
            for(int i=0;i<n;i++) {
                float r=0.f,m=0.f;
                for(int j=0;j<n;j++) {
                    auto p=balanced(g,h,i,j,scale.data());
                    auto q=balanced(g,h,j,i,scale.data());
                    matrix[(h*n+j)*n+i]=p;
                    r+=p.r; m+=p.m;
                    reciprocity=std::max({reciprocity,fabsf(p.r/q.r*mass[i]/mass[j]-1),
                                         fabsf(p.m/q.m*mass[i]/mass[j]-1)});
                }
                furnace=std::max({furnace,fabsf(r-1.f),fabsf(m-1.f)});
            }
        }
        std::printf("row residual %.8g reciprocal residual %.8g\n",furnace,reciprocity);
        assert(furnace<.00012f && reciprocity<.000005f);
    }
    void moonCheck() {
        const int n=directions(g)*g.heights,first=localOffset(g.width,g.height,g.groups);
        const int count=first+4*g.heights+n*(1+g.groups);
        // Compare the combined field with two ordinary single-emitter
        // solutions. Use a different reflection ratio in each colour.
        std::vector<F4> sun(count),moon(count),both(count);
        const V power=vec(.00164f,.0014f,.00116f);
        auto prepare=[&](std::vector<F4>& data,float up,bool pair) {
            g.view=data.data()+DIFFUSE;
            g.sun=up;
            g.moon=pair?1.f:0.f;
            for(int i=0;i<n;i++) finiteSource(g,i,power,pair?twilightFade(up):1.f);
            return Slice{data.data()+first,1,g.heights,g.zeniths,g.azimuths};
        };
        float error=0.f;
        for(float up:{-.028f,-.14f,-.58f,-1.f}) {
            auto a=prepare(sun,up,false),b=prepare(moon,-up,false),c=prepare(both,up,true);
            for(float h:{.002f,.45f,5.f,38.f}) for(float v:{-.62f,.01f,.67f,.98f})
                for(float az:{0.f,.41f,1.62f,2.5f,3.14f}) {
                    const float dot=up*v+horizontal(up)*horizontal(v)*cosf(az);
                    auto p=atmosphereCell(h,v,up,dot,.0005f,.001f);
                    auto q=atmosphereCell(h,v,-up,-dot,.0005f,.001f);
                    const V expected=localRgb(a,p,.86f)*twilightFade(up)+localRgb(b,q,.63f)*power;
                    const V mixed=localRgb(c,p,.86f,.63f);
                    error=std::max(error,delta(expected,mixed)/std::max(1.e-18f,maximum(expected)));
                }
            // Two independent parameterizations of the same sky and
            // its opposite boundary. Cover the zenith, nadir and limb.
            for(int x=0;x<g.width;++x) for(int y=0;y<=g.height+g.height/2;y+=3) {
                BoundaryLight p{},q{};
                g.sun=up;
                const V mixed=color3(viewAt(g,x,y,&p,-1.f));
                g.sun=-up;
                const V expected=color3(viewAt(g,g.width-x-1,y,&q));
                error=std::max(error,delta(expected,mixed)/std::max(1.e-12f,maximum(expected)));
                assert(delta(color3(p.solar),color3(q.solar))<2.e-6f);
                assert(delta(color3(p.diffuse),color3(q.diffuse))<2.e-6f);
            }
        }
        std::printf("two-emitter superposition max %.8g\n",error);
        assert(error<.0001f);
        g.moon=0;
        g.view=nullptr;
    }

    void finiteCheck() {
        const int n=directions(g)*g.heights;
        int first=localOffset(g.width,g.height,g.groups);
        std::vector<F4> data(first+2*g.heights+n*(1+g.groups));
        g.view=data.data()+DIFFUSE;
        g.band.response[0]={1.f,0.f,0.f,0.f};
        g.band.response[1]={0.f,1.f,0.f,0.f};
        g.band.response[2]={0.f,0.f,1.f,0.f};
        const Slice l{data.data()+first,1,g.heights,g.zeniths,g.azimuths};
        const Gas gas=groupGas(g);
        float angularError=0.f,groundError=0.f,integralError=0.f,columnError=0.f;
        for(float sun:{-.048f,0.f,.5f,1.f}) {
            g.sun=sun;
            for(int i=0;i<n;i++) finiteSource(g,i);
            for(float h:{.005f,.02f,.5f,2.f,4.f,9.f,22.f,35.f,99.f}) {
                for(float v:{-1.f,-.9f,-.15f,-.003f,0.f,.24f,.8f,1.f}) for(int j=0;j<=20;j++) {
                    const float dot=v*sun+horizontal(v)*horizontal(sun)*cosf(PI*j/20.f);
                    const Location t=locate(l,h,v,sun,dot);
                    const F4 x=fieldSample(l.records+2*g.heights+n,l,t,1);
                    const F4 y=sourceAt(g,h,sun,v,dot);
                    angularError=std::max(angularError,delta(color3(x),color3(y)));
                    if (v<horizonCos(h) && j%5==0) {
                        BoundaryLight b{};
                        F4 path=integrate<true,true>(g,gas,h,sun,v,dot,128,&b);
                        F4 total=integrate<true,true>(g,gas,h,sun,v,dot,128);
                        F4 both=sum(path,scale(sum(b.solar,b.diffuse),gas.soil));
                        groundError=std::max(groundError,delta(color3(both),color3(total)));
                    }
                }
            }
            // A finite path that ends at the shell must recover the complete
            // downward sky integral with just the boundary term removed.
            if(sun<.2f) continue;
            for(float h:{.005f,.02f,.1f,.3f}) for(float v:{-1.f,-.7f,-.25f}) {
                float dot=v*sun+horizontal(v)*horizontal(sun)*.8f;
                const float end=pathToGround(h,v);
                V tr=gray(1.f),light=gray(0.f);
                for(int i=0;i<32;++i) {
                    Cell p=atmosphereCell(h,v,sun,dot,end*i/32,end*(i+1)/32);
                    V tau=opticalDepth(gas,p.mass),attenuation=transmittance(tau);
                    auto beam=collimated(g.columns,p,1.f);
                    Location t=locate(l,p.height,p.vertical,p.solar,dot);
                    V diffuse=color3(fieldSample(l.records+2*g.heights+n,l,t,1));
                    V src{};
                    for(int j=0;j<3;++j) {
                        V m=vec(component(gas.rayleigh,j),component(gas.extinction,j),component(gas.absorption,j));
                        float q=monochromaticLight(p,m,beam,component(diffuse,j));
                        if(j==0) src.x=q;
                        if(j==1) src.y=q;
                        if(j==2) src.z=q;
                    }
                    light=light+tr*src*exponentialAverage(tau,attenuation);
                    tr=tr*attenuation;
                }
                BoundaryLight boundary{};
                V expected=color3(integrate<true,true>(g,gas,h,sun,v,dot,512,&boundary));
                integralError=std::max(integralError,delta(expected,light)/maximum(expected));
            }
        }
        // Vertical exponential layers also have closed-form optical depths.
        for(float h:{.001f,.5f,3.f,20.f}) for(float d:{.005f,.1f,.4f,1.f,2.f}) {
            V mass=gray(0.f);
            int steps=1+int(d*9);
            for(int i=0;i<steps;++i) mass=mass+atmosphereCell(h,1,.5f,.5f,i*d/steps,(i+1)*d/steps).mass;
            for(int k=0;k<2;k++) {
                double scale=k==0?8.:1.2;
                double exact=-scale*std::exp(-h/scale)*std::expm1(-d/scale);
                columnError=std::max(columnError,float(std::abs(component(mass,k)/exact-1.)));
            }
        }
        g.view=nullptr;
        std::printf("finite slice %.8g boundary %.8g endpoint %.8g columns %.8g\n",
                    angularError,groundError,integralError,columnError);
        assert(angularError<2.e-6f && groundError<2.e-6f && integralError<3.e-4f && columnError<3.e-6f);
    }
    std::array<F4,5> solve(float change=0.f) {
        const int n=directions(g);
        auto gas=daylightGas(g.turbidity);
        gas.absorption.y+=change;
        g.groups=1;
        for(int i=0;i<3;i++) g.band.medium[i]={component(gas.rayleigh,i),1.f,
            component(gas.absorption,i),component(gas.soil,i)};
        for(int i=0;i<int(first.size());i++)
            field[i]=first[i]=transport<true>(g,i/n/g.suns,i/n%g.suns,i%n);
        std::vector<float> energy;
        double old=0;
        for(int order=1;order<=g.orders;order++) {
            std::vector<F4> samples(field.size());
            for(int i=0;i<int(field.size());i++) {
                checkFinite(color3(field[i]));
                samples[i]=solarSample(g,i,i/n%g.suns);
                checkFinite(color3(samples[i]));
            }
            for(int i=0;i<int(field.size());i++) {
                bounce[i]=convolve(g,gas,i/n/g.suns,samples.data()+i/n*n,i%n);
            }
            double total=0;
            for(int s=0;s<g.suns;s++) {
                auto E=incidentAtGround(g,s);
                checkFinite(color3(E));
                irradiance[s]=E;
                total+=E.x+E.y+E.z;
            }
            energy.push_back(float(total-old));
            old=total;
            if(order<g.orders) for(int i=0;i<int(field.size());i++) {
                F4 L=sum(first[i],transport<false>(g,i/n/g.suns,i/n%g.suns,i%n));
                for(int k=0;k<3;k++) assert(component(color3(L),k)+1.e-6f>=component(color3(field[i]),k));
                field[i]=L;
            }
        }
        std::printf("ground increments");
        for(float f:energy) std::printf(" %.7g",f);
        std::puts("");
        for(int k=1;k<g.orders;k++) assert(energy[k]>=0 && energy[k]<energy[k-1]);
        const F4 direct=integrate<true,false>(g,gas,.02f,-.08f,1.f,-.08f,64);
        const F4 dusk=integrate<true,true>(g,gas,.02f,-.08f,1.f,-.08f,64);
        assert(dusk.x>direct.x && dusk.y>direct.y && dusk.z>direct.z);
        std::printf("twilight zenith direct %.7g %.7g %.7g higher %.7g %.7g %.7g\n",
                    direct.x,direct.y,direct.z,dusk.x-direct.x,dusk.y-direct.y,dusk.z-direct.z);
        Gas vacuum{};
        for(float y:{-1.f,-.2f,-.003f,.003f,.2f,1.f}) {
            F4 empty=integrate<true,true>(g,vacuum,.1f,.5f,y,.2f,20);
            assert(delta(color3(empty),gray(0.f))==0.f && empty.w==0.f);
        }
        return {direct,dusk,groundIrradiance(g,.15f),
                integrate<true,true>(g,gas,.025f,.5f,1.f,.5f,128),
                integrate<true,true>(g,gas,1.f,.15f,-.7f,.5f,128)};
    }
};
}

// Test membership by projecting onto the plane normal to the sun.
// Skip only a small neighbourhood of a grazing edge in double precision.
void checkTerminator() {
    std::mt19937 rng(707);
    std::uniform_real_distribution<float> unit(0.f,1.f);
    int partial=0,checked=0;
    for(int i=0;i<90000;i++) {
        const float h=.001f+95.f*sq(unit(rng));
        const float s=-.26f+.3f*unit(rng),v=unit(rng)*2.f-1.f;
        const float dot=v*s+horizontal(v)*horizontal(s)*cosf(PI*unit(rng));
        const float end=v<horizonCos(h)?pathToGround(h,v):pathLength(h,v);
        auto q=earthShadow(PLANET+h,h,s,v,dot,end);
        assert(q.begin>=0.f && q.begin<=q.end && q.end<=end);
        partial+=q.end>q.begin && q.end-q.begin<end;
        for(int j=0;j<9;j++) {
            const double t=end*unit(rng),r=double(PLANET)+h;
            const double u=r*s+t*dot;
            const double test=h*(2.*PLANET+h)+t*(2.*r*v+t)-u*u;
            if(std::abs(test)<.25) continue;
            assert((u<0. && test<0.)==(q.begin<t && t<q.end));
            ++checked;
        }
    }
    std::printf("terminator probes %d, partial intervals %d\n",checked,partial);
    assert(checked>800000 && partial>1000);
}

int main() {
    checkTerminator();
    for(float h:{.001f,.02f,.32f,2.f,20.f,77.f}) {
        for(int i=0;i<=100;i++) {
            float mu=i*.02f-1.f;
            const bool ground=mu<horizonCos(h);
            const float length=ground?pathToGround(h,mu):pathLength(h,mu);
            assert(length>0 && fabsf(altitude(h,mu,length)-(ground?0.f:TOP))<.0001f);
        }
    }
    Problem p({10,17,10,8,16,7,32,24},2.2f);
    p.phaseTest();
    constexpr float step=.00002f;
    auto base=p.solve();
    p.finiteCheck();
    p.moonCheck();
    auto low=p.solve(-step),high=p.solve(step);
    for(int i=0;i<int(base.size());++i) {
        float slope=(low[i].y-high[i].y)/(.00004f);
        std::printf("ozone %d analytic %.8g central %.8g relative %.7g\n",
                    i,base[i].w,slope,base[i].w/slope-1);
        assert(slope>0.f && std::abs(base[i].w/slope-1)<.003f);
    }
    std::puts("PASS angular transport");
}
