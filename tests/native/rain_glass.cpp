// Distribution, reciprocity and stationary transport in a closed furnace.
// Compile the device helpers on CPU. No Minecraft client or ray tracer.
#include "../../native/rain_glass.cuh"
#include <cassert>
#include <algorithm>
#include <cstdio>
#include <cmath>

namespace {
float length3(V x) { return sqrtf(dot3(x,x)); }
constexpr float glass=1.51852f,water=1.3335f;
const V ng=vec(1,0,0);

void checkField() {
    WaveField field{};
    field.clock=21.25f; field.rain=4.24f;
    field.cellX=-26784321; field.cellZ=24567891;
    field.driftX=.25f; field.driftZ=.875f;
    WaveField other=field;
    other.cellX+=256; other.cellZ-=128;
    WaveField wrapped=field;
    wrapped.clock+=64.f;
    WaveField next=field;
    next.clock+=1.f/24.f;
    unsigned seed=452453u,active=0,lee=0,moving=0;
    float maxSlope=0.f;
    for(int i=0;i<250000;++i) {
        const V p=vec(-3.6875f,63.f+floorf(random01(seed)*8192.f)/4096.f,
                     1.f+floorf(random01(seed)*4096.f)/4096.f);
        V a,b,c,d;
        auto eval=[&](V& out,V at,const WaveField& f,float angle=PI) {
            return rainGlass::relief(out,at,ng,f,1.f,8.f,angle);
        };
        bool wet=eval(a,p,field);
        assert(wet==eval(b,p+vec(-256,0,128),other) && wet==eval(c,p,wrapped));
        lee+=eval(d,p,field,0.f);
        bool later=eval(d,p,next);
        moving+=wet!=later || (wet && length3(d-a)>.005f);
        if(!wet) continue;
        ++active;
        assert(length3(b-a)==0.f && length3(c-a)==0.f);
        assert(fabsf(length3(a)-1.f)<1.e-6f && dot3(a,ng)>.70f);
        maxSlope=std::max(maxSlope,length3(a-ng));
        if(active<=500) {
            SurfaceColumn col[2]={{70.f,-1.e6f,0,70.f},{62.f,62.f,0,62.f}};
            WaveField covered=field;
            covered.surface={col,2,1,-4.25f,floorf(p.z)};
            assert(eval(d,p,covered) && length3(d-a)==0.f);
            col[1].roof=p.y+2;
            assert(!eval(d,p,covered));
            col[1].roof=col[1].water=p.y+.03f;
            assert(!eval(d,p,covered));
            assert(!rainGlass::relief(d,p,vec(0,1,0),field,1.f,8.f,PI));
            assert(!rainGlass::relief(d,p,ng,field,0.f,8.f,PI));
            assert(!rainGlass::relief(d,p,ng,WaveField{},1.f,8.f,PI));
        }
    }
    printf("wet %u leeward %u changing %u / 250000, max normal delta %.3f\n",active,lee,moving,maxSlope);
    assert(active>20000 && active<85000 && lee>600 && lee<active*.25 && moving>1000 && moving<active*.5);
}

void flatLimit() {
    constexpr int N=400000;
    int reflect=0,internal=0;
    for(int i=0;i<N;++i) {
        const auto e=rainGlass::sample(-ng,ng,ng,1.f,glass,water,false,hash32(i));
        assert(e.weight==1 && e.order>=1);
        assert(e.transmitted?(e.dir.x==-1 && fabsf(e.eta2*glass*glass-1)<1.e-6f):
               (e.dir.x==1 && e.eta2==1));
        assert(e.transmitted==(e.order%2==0));
        reflect+=!e.transmitted;
        internal+=e.order>2;
    }
    double a=std::pow((water-1.)/(water+1.),2),b=std::pow((glass-water)/(glass+water),2);
    double expected=a+(1-a)*(1-a)*b/(1-a*b);
    printf("normal incidence reflection %.6f, series %.6f, higher order %d\n",double(reflect)/N,expected,internal);
    assert(fabs(double(reflect)/N-expected)<.001 && internal>750);
}

// Most of the coating is viewed through the centre of the cap. For
// axial incidence the first two refractions must be the geometrical
// Snell solutions, not a blended glass normal.
void angles() {
    float worst=0.f,reverse=0.f;
    int count=0;
    for(float slope:{0.f,.03f,.12f,.29f,.42f,.55f,.624f}) {
        V ns=unit(ng+vec(0,slope*.6f,slope*.8f));
        const Interface a=solveInterface(-ng,ns,1.f,water);
        const Interface b=solveInterface(a.refracted,ng,water,glass);
        const auto s=rainGlass::sample(-ng,ng,ns,1.f,glass,water,false,hash32(77));
        assert(s.transmitted && s.order==2);
        worst=std::max(worst,length3(b.refracted-s.dir));
        // Projected area along a chord. A common change of basis does
        // not affect the result. Cover both seams and extreme grazing.
        const auto map=rainGlass::section(ng,ns);
        double jac=0;
        constexpr int n=32768;
        for(int k=0;k<n;++k) {
            const float x=-1.f+(2*k+1.f)/n,z=sqrtf(1-x*x);
            const V dir=vec(z,.6f*x,.8f*x);
            float J,K;
            const V v=map.map(dir,ng,ns,false,J);
            const V w=map.map(v,ns,ng,true,K);
            reverse=std::max(reverse,length3(w-dir));
            assert(J>0 && J<8 && std::abs(J*K-1)<.0001f);
            assert(dot3(v,ns)>0.f && std::abs(length3(v)-1.f)<.00001f);
            ++count;
            jac+=J;
        }
        assert(std::abs(jac/n-1.)<.00005);
    }
    printf("%d angular checks, axial Snell error %.2g, map round trip %.2g\n",count,worst,reverse);
    assert(worst<2.e-6f && reverse<5.e-6f);
}

void furnace(V ns) {
    unsigned seed=2555927;
    int checked=0,reflections=0,high=0;
    constexpr int N=550000;
    double flux[2]={},moment[2]={};
    for(int side=0;side<2;++side) {
        const float ni=side?glass:1.f,nt=side?1.f:glass;
        for(int i=0;i<N;++i) {
            const V d=cosineDirection(side?ng:-ng,seed);
            const unsigned sd=randomWord(seed);
            const auto e=rainGlass::sample(d,ng,ns,ni,nt,water,true,sd);
            if(!e.weight) continue;
            assert(e.weight>0.f && std::isfinite(e.weight));
            const bool out=side!=e.transmitted;
            assert((out?-e.dir.x:e.dir.x)>0.f);
            assert(fabsf(length3(e.dir)-1.f)<3.e-6f);
            flux[out]+=ni*ni*e.weight;
            moment[out]+=ni*ni*e.weight*fabsf(e.dir.x);
            high+=e.order>2;
            if(i%19 || fabsf(d.x)<.05f || fabsf(e.dir.x)<.05f) continue;
            const auto eye=rainGlass::sample(d,ng,ns,ni,nt,water,false,sd);
            assert(eye.order==e.order && (e.order<=12 ? eye.weight==1.f : eye.weight>1.f) && length3(eye.dir-e.dir)==0);
            const auto reverse=rainGlass::sample(-e.dir,ng,ns,out?glass:1.f,out?1.f:glass,water,true,sd);
            if(reverse.order!=e.order) continue;
            assert(length3(d+reverse.dir)<.0008f);
            assert(fabsf(reverse.weight*e.weight/(eye.weight*eye.weight)-1.f)<.002f);
            assert(fabsf(reverse.eta2*e.eta2-1.f)<1.e-5f);
            checked++;
            reflections+=!reverse.transmitted;
        }
    }
    printf("matched reverse walks %d (%d reflected), higher order %d\n",checked,reflections,high);
    assert(checked>30000 && reflections>500 && high>5000);
    for(int k=0;k<2;++k) {
        const double expected=N*(k?glass*glass:1.);
        printf("side %d flux %.6f moment %.6f\n",k,flux[k]/expected,moment[k]/expected);
        assert(fabs(flux[k]/expected-1)<.006 && fabs(moment[k]/expected-2./3)<.005);
    }
}
}
int main() {
    setvbuf(stdout,nullptr,_IONBF,0);
    checkField();
    flatLimit();
    angles();
    furnace(unit(ng+vec(0,.45f,-.18f)));
    furnace(unit(ng+vec(0,.625f,0)));
    puts("PASS");
}
