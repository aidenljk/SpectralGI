// Independent receiver-to-air solid-angle derivative, shallow waterline
// regression, reciprocal root replay and a folded wave with multiple images.
#include "../../native/optics.cuh"
#include "../../native/sun_manifold.cuh"
#include <algorithm>
#include <cassert>
#include <cstdio>
#include <random>

struct D {
    double x,y,z;
    D operator+(D b) const { return {x+b.x,y+b.y,z+b.z}; }
    D operator-(D b) const { return {x-b.x,y-b.y,z-b.z}; }
    D operator*(double v) const { return {x*v,y*v,z*v}; }
};
D asD(V v) { return {v.x,v.y,v.z}; }
double dot(D a,D b) { return a.x*b.x+a.y*b.y+a.z*b.z; }
D cross(D a,D b) { return {a.y*b.z-a.z*b.y,a.z*b.x-a.x*b.z,a.x*b.y-a.y*b.x}; }
D normalise(D a) { return a*(1./sqrt(dot(a,a))); }

// Trace through a locally linear normal field, varying the initial *water*
// direction. The production map instead differentiates the refracted ray
// arriving from air with respect to a point on the horizontal interface.
static double numerical(D sun,D m,D mx,D mz,double n,double h) {
    m=normalise(m); sun=normalise(sun);
    const double ci=dot(sun,m),ct=sqrt(1.-(1.-ci*ci)/(n*n));
    const D w=sun*(1./n)+m*(ct-ci/n);
    auto air=[&](D in) {
        in=normalise(in);
        const D N=normalise(m+mx*(h*(in.x/in.y-w.x/w.y))+mz*(h*(in.z/in.y-w.z/w.y)));
        const double c=dot(N,in);
        return in*n-N*(n*c-sqrt(1.-n*n*(1.-c*c)));
    };
    const D a=normalise(cross({0.,0.,1.},w)),b=cross(w,a);
    const double eps=1.e-7;
    auto diff=[&](D t) { return (air(w+t*eps)-air(w-t*eps))*(.5/eps); };
    return fabs(dot(cross(diff(a),diff(b)),sun));
}

int main() {
    setvbuf(stdout,nullptr,_IONBF,0);
    std::mt19937 engine(405);
    std::uniform_real_distribution<float> uniform(0,1);
    auto u=[&](){return uniform(engine);};
    auto sym=[&](){return 2.f*u()-1.f;};
    const V up=vec(0,1,0);
    for(float y:{-64.f,0.f,63.8879f,320.f}) {
        assert(waterSun::sameLevel(y,std::nextafter(y,y+1.f)));
        assert(!waterSun::sameLevel(y,y+.001f));
        assert(!waterSun::sameLevel(y,y-.1f));
    }
    assert(waterSun::horizontal(-up));
    assert(!waterSun::horizontal(unit(vec(0.f,1.f,.01f))));
    double maxError=0,oldMax=0;
    int samples=0,folds=0;
    for(int i=0;i<70000;i++) {
        const V light=unit(vec(sym(),.08f+u(),sym()));
        const V m=unit(vec(.29f*sym(),1.f,.29f*sym()));
        if(dot3(light,m)<.12f) continue;
        const float n=1.22f+.3f*u(),h=.01f+6.f*u();
        const float scale=i%4==0?0.f:1.25f;
        auto grad=[&](){
            const V raw=vec(sym(),0,sym());
            return (raw-m*dot3(m,raw))*scale;
        };
        const V mx=grad(),mz=grad();
        waterSun::Map r;
        assert(waterSun::landing(light,m,mx,mz,n,h,r));
        const double ref=numerical(asD(light),asD(m),asD(mx),asD(mz),n,h);
        const double got=waterSun::density(r,n);
        assert(std::isfinite(ref) && std::isfinite(got));
        maxError=std::max(maxError,fabs(ref-got)/(1.+ref));
        if(scale==0.f) oldMax=std::max(oldMax,fabs((light.y/r.wi.y)*got/(n*n)-1.));
        folds+=r.det<0.f;
        const float s=expf(28.f*sym());
        assert(fabs(waterSun::weight(float(got),s,true)+waterSun::weight(float(got),s,false)-1.f)<2.e-7);
        ++samples;
    }
    std::printf("Jacobian: %d configurations, %d inverted, max scaled error %.8g, plane-normal bias witness %.6g\n",
                samples,folds,maxError,oldMax);
    assert(samples>55000 && folds>3000 && maxError<4.e-5 && oldMax>.1);
    const V sun=unit(vec(.4915f,.87085f,0.f));
    const float level=63.8879f,n=1.3335f;
    WaveField field{};
    int trials=0;
    for(float x:{-1014.f,-10.f,0.f,2000.f}) for(float h:{.002f,.01f,.03f,.05f,.1f,.15f,.2f,.4f,1.f,2.f}) {
        for(int i=0;i<1024;i++) {
            const V p=vec(x,level-h,3.f*sym());
            waterSun::Root r;
            assert(waterSun::solve(p,sun,level,n,-1.f,field,r));
            const V air=solveInterface(r.wi,-up,n,1.f).refracted;
            assert(dot3(air-sun,air-sun)<1.e-12f);
            assert(fabsf(r.distance*r.wi.y-(level-p.y))<1.e-6f);
            assert(fabsf(n*n/r.jacobian-sun.y/r.wi.y)<1.e-6f);
            ++trials;
        }
    }
    std::printf("Flat plane: %d/%d roots down to .002 blocks\n",trials,trials);
    for(int mode=0;mode<2;mode++) {
        float camera[CAMERA_FLOATS]{};
        camera[C_TIME]=40217.25f;
        camera[C_FEATURES]=mode?WATER_WAVES:0;
        camera[C_WIND]=1.2f; camera[C_SPEED]=4.f; camera[C_SWELL]=1.25f;
        field=waterField(10944.,3072.,camera,{});
        int valid=0,replay=0;
        float maxDist=0.f;
        for(int i=0;i<32768;i++) {
            const float t=camera[C_TIME];
            const V p=vec(-10.f,level-expf(-6.f+7.f*u()),6.f*sym());
            waterSun::Root r,reverse;
            if(!waterSun::solve(p,sun,level,n,t,field,r)) continue;
            ++valid;
            const V m=waterNormal(up,p+r.wi*r.distance,t,field);
            const V air=solveInterface(r.wi,-m,n,1.f).refracted;
            maxDist=std::max(maxDist,sqrtf(dot3(air-sun,air-sun)));
            if(waterSun::solve(p,air,level,n,t,field,reverse) && waterSun::sameRoot(reverse,r.wi.x,r.wi.z)) ++replay;
        }
        std::printf("Waves %d: %d/32768 solved, %d replayed, peak error %.8g\n",mode,valid,replay,maxDist);
        assert(valid>30000 && replay>.998*valid && maxDist<2.e-5f);
    }
    std::puts("PASS water manifold");
}
