// Compare the two-flux solution against repeated, independently added
// thin sheets. The inputs are integrated coefficients in the whole slab.
#include "../../native/optics.cuh"
#include "../../native/spectrum.cuh"
#include "../../native/graphics_eval.cuh"
#include "../../native/surface_grid.h"
static Params params{};
#include "../../native/scene.cuh"

#include <cassert>
#include <cstdio>
#include <cmath>

static double stack(double b,double S,double K) {
    // First-order conservative transfer across 2^-33 of the layer.
    double r=std::ldexp(S,-33),t=1.-std::ldexp(S+K,-33);
    for(int i=0;i<33;i++) {
        const double through=t*t/(1.-r*r);
        r+=through*r;
        t=through;
    }
    return r+t*t*b/(1.-r*b);
}

// Integrate a cross-section perpendicular to a three-block-high eave.
// Even in wind the two edges share one column's deposit and no more.
static void eave() {
    using namespace snowFilm;
    SurfaceColumn cols[25]{};
    for(int i=0;i<25;i++) cols[i].roof=i%5<3?1.f:4.f;
    SurfaceGrid g{cols,5,5,-2.f,-2.f};
    auto at=[&](float dx,V wind={},bool leaf=false,float z=.5f) {
        const V p=vec(1.f+dx,1.f,z);
        return deposit(g,p,columnAt(g,p),wind,.5f,leaf);
    };
    for(V w:{V{},windFractions(12.f,0.f),windFractions(9.f,PI),windFractions(6.f,.75f)}) {
        const float open=at(-.5f,w);
        assert(open>0.f && at(0.f,w)==.5f*open && at(.5f,w)==0.f);
        assert(at(-.00001f,w)>=at(.00001f,w) && at(-.00001f,w)-at(.00001f,w)<.00001f);
        assert(at(.01f,w,true)==0.f && at(-.01f,w,true)==open);
        float previous=open;
        for(int j=-100;j<=100;j++) {
            float dx=j*.005f;
            const float a=at(dx,w);
            assert(a>=0.f && a<=previous+1.e-5f);
            assert(fabsf(a+at(-dx,w)-open)<2.e-6f);
            assert(fabsf(a-at(dx,w,false,.999f))<1.e-5f);
            previous=a;
        }
    }
    assert(at(.1f,windFractions(12.f,0.f))>at(.1f) && at(.1f)>0.f);
    cols[13].roof=2.f; // solid step
    assert(at(.01f)==0.f && at(-.01f)==1.f);
    cols[13].roof=4.f;
    cols[12].roof=0.f; // floor at another height
    assert(at(.01f)==0.f);
}

// Increasing the regional dose expands existing clumps and thickens
// the layer. A shaded leaf or a blade pointing edge-on cannot catch it.
static void spray() {
    SurfaceColumn cols[25]{};
    for(auto& c:cols) c.roof=c.solid=1.f;
    SurfaceGrid grid{cols,5,5,-2.f,-2.f};
    params.camera[C_GRAIN_RADIUS]=90.f;
    params.waves=waterField(0,0,params.camera,grid);
    auto load=[](V p,float mm,V ns=vec(0,1,0)) {
        Surface s{};
        s.point=p;
        s.ng=vec(0,1,0);
        s.ns=ns;
        s.leaf=true;
        s.layer.share=.5f;
        s.albedo=vec(.13f,.34f,.04f);
        s.f0=gray(.04f);
        params.camera[C_SNOW]=mm;
        snowFilm::apply(s,0.f,0.f);
        assert(s.layer.transmission()>0.f && s.layer.transmission()<=.5f);
        return s.layer.snow();
    };
    int first=0,now=0,late=0;
    for(int i=0;i<96;i++) for(int j=0;j<96;j++) {
        const V p=vec((i+.5f)/24.f-2.f,1.f,(j+.5f)/24.f-2.f);
        const float a=load(p,.1f),b=load(p,1.05f),c=load(p,8.f);
        assert(0.f<=a && a<=b && b<=c && c<36.81f);
        first+=a>0.f; now+=b>0.f; late+=c>0.f;
        assert(load(p,8.f,vec(1,0,0))==0.f);
        assert(load(p-vec(0,3,0),8.f)==0.f);
    }
    printf("upper spray %d %d %d of 9216\n",first,now,late);
    fflush(stdout);
    assert(first>0 && first<now && now<late && late<9216);
}

static void exposure() {
    using namespace snowFilm;
    SurfaceColumn cols[25]{};
    for(auto& c:cols) c.roof=c.solid=1.f;
    SurfaceGrid grid{cols,5,5,-2.f,-2.f};
    // One dimensional transport at the leading and trailing edges.
    auto storage=[&](int cell) {
        const V p=vec(float(cell%5)-1.5f,1.f,float(cell/5)-1.5f);
        return deposit(grid,p,cell,windFractions(12.f,0.f),.5f,false);
    };
    float sum=0.f;
    for(int i=0;i<25;i++) sum+=storage(i);
    assert(fabsf(sum-25.f)<.0001f && storage(10)<1.f && storage(12)==1.f && storage(14)>1.f);
    cols[13].roof=2.f;
    assert(storage(12)>1.f);
    cols[13].roof=1.f;
    params.camera[C_SNOW]=1.f;
    params.camera[C_GRAIN_RADIUS]=115.f;
    params.waves=waterField(0,0,params.camera,grid);
    const V p=vec(.3125f,1.f,.625f);
    auto paint=[](V x,float finish=0.f) {
        Surface s{};
        s.point=x; s.ng=s.ns=vec(0,1,0);
        s.albedo=vec(.16f,.08f,.04f);
        s.f0=gray(.04f);
        s.layer.share=finish;
        snowFilm::apply(s,0.f,0.f);
        return s;
    };
    const auto white=paint(p);
    assert(white.layer.snow()>0.f && white.albedo.x>.4f && white.albedo.x>white.albedo.z);
    assert(!white.layer.grain() && white.layer.sheen()==0.f);
    assert(fabsf(backing(white.albedo.x,white.layer.snow())-.16f)<1.e-5f);
    assert(paint(p-vec(0,1,0)).albedo.x==.16f && paint(p,.5f).albedo.x==.16f);
    assert(paint(p,-.7f).layer.snow()>0.f && paint(p,-65536.f).layer.snow()>0.f);
    // Recover both slopes of the same interpolant by finite differences.
    V slope;
    wet::patch(params.waves,p,1,&slope);
    auto difference=[&](V dir) {
        return 512.f*(wet::patch(params.waves,p+dir/1024.f,1)-wet::patch(params.waves,p-dir/1024.f,1));
    };
    assert(fabsf(difference(vec(1,0,0))-slope.x)<.001f);
    assert(fabsf(difference(vec(0,0,1))-slope.z)<.001f);
    double rms=0;
    for(int x=0;x<128;x++) for(int z=0;z<128;z++) {
        const auto q=paint(vec((x+.5f)/128.f,1.f,(z+.5f)/128.f));
        assert(q.ns.y>0.f && fabsf(dot3(q.ns,q.ns)-1.f)<1.e-5f);
        rms+=q.ns.x*q.ns.x+q.ns.z*q.ns.z;
    }
    rms=sqrt(rms/(128*128));
    std::printf("powder normal rms %.6f\n",rms);
    std::fflush(stdout);
    assert(rms>.04 && rms<.2);
    grid.x-=1024.f; grid.z+=1024.f;
    params.waves=waterField(1024,-1024,params.camera,grid);
    const V shifted=p+vec(-1024,0,1024);
    const auto rebased=paint(shifted);
    assert(white.layer.snow()==rebased.layer.snow() && white.ns.z==rebased.ns.z);
    climate::Field field{};
    field.invSpacing=1.f;
    params.waves.climate=&field;
    assert(paint(shifted).albedo.x==.16f);
    field.phases=climate::Rain;
    std::fill_n(field.types,climate::Count,climate::Rain);
    assert(paint(shifted).albedo.x==.16f);
    field.phases=climate::Snow;
    std::fill_n(field.types,climate::Count,climate::Snow);
    assert(paint(shifted).layer.snow()==white.layer.snow());
}

int main() {
    eave();
    spray();
    exposure();
    using namespace snowFilm;
    double maxProxy=0,maxSlab=0,maxSplit=0;
    assert(std::abs(area(100.f)-32.7154f)<.001f);
    assert(std::abs(ice(550.f).index-1.311f)<1.e-6f);
    assert(std::abs(ice(470.f).absorption-.00522975f)<1.e-7f);
    assert(std::abs(ice(810.f).absorption-2.1719653f)<1.e-5f);
    assert(ice(359.f).index==ice(360.f).index && ice(831.f).index==ice(830.f).index);
    for(float radius:{40.f,100.f,250.f,1000.f,2000.f})
    for(float mass:{0.f,.00001f,.001f,.05f,.2f,1.f,4.f,8.f}) {
        const float s=scattering(mass,radius);
        for(int j=0;j<=100;j++) {
            const float b=j*.01f;
            const float a=proxy(b,s);
            assert(a>=b-1.e-6f && a<=1.f);
            maxProxy=std::max(maxProxy,std::abs(double(backing(a,s))-b));
            for(int nm=360;nm<=830;nm+=5) {
                const float k=absorption(mass,float(nm));
                const float z=reflected(b,s,k);
                assert(z>=0.f && z<=a+1.e-6f);
                const float half=reflected(b,.5f*s,.5f*k);
                maxSplit=std::max(maxSplit,std::abs(double(reflected(half,.5f*s,.5f*k))-z));
                if(j%20==0) maxSlab=std::max(maxSlab,std::abs(stack(b,s,k)-z));
            }
        }
    }
    std::printf("backing %.9g slab %.9g split %.9g\n",maxProxy,maxSlab,maxSplit);
    std::fflush(stdout);
    assert(maxProxy<.0004 && maxSlab<8.e-6 && maxSplit<1.e-6);
    std::puts("PASS ice constants, nonabsorbing limit, finite slab and multiple internal returns");
}
