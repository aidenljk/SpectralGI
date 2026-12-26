#include "../../native/sea/spectrum.cuh"
#include "../../native/water_height.cuh"
#include <cassert>
#include <complex>
#include <cstdio>
#include <vector>
#include <random>

namespace {
using namespace sea;
using Complex=std::complex<double>;
std::vector<float> build(Wind wind,float time) {
    // Deliberately slow direct complex DFT, independent of the CUDA
    // radix-two transforms, including the border and modulo convention.
    std::vector<Complex> basis(CELLS),spectrum(CELLS),a(CELLS);
    std::vector<float> grid(LAYERS*PADDED);
    for(int k=0;k<N;k++) for(int x=0;x<N;x++)
        basis[k*N+x]=std::polar(1.,TWO_PI*k*x/N);
    for(int b=0;b<LAYERS;b++) {
        double energy=0;
        for(int i=0;i<CELLS;++i) {
            auto m=mode(wind,b,i%N,i/N);
            energy+=m.w*m.w*.5;
            auto c=evolve(m,time);
            spectrum[i]=Complex(c.x,c.y);
        }
        for(int z=0;z<N;z++) for(int x=0;x<N;x++) {
            Complex sum{};
            for(int k=0;k<N;k++) sum+=basis[x*N+k]*spectrum[z*N+k];
            a[z*N+x]=sum;
        }
        double rms=0;
        for(int z=0;z<STRIDE;z++) for(int x=0;x<STRIDE;x++) {
            Complex sum{};
            int i=(x+N-1)%N,j=(z+N-1)%N;
            for(int k=0;k<N;k++) sum+=basis[j*N+k]*a[k*N+i];
            grid[b*PADDED+z*STRIDE+x]=float(sum.real());
            if(x<N && z<N) rms+=sum.real()*sum.real();
        }
        std::printf("band %d modal rms %.7f control rms %.7f\n",b,sqrt(energy),sqrt(rms/CELLS));
        assert(energy>0 && std::isfinite(rms));
    }
    return grid;
}

void physical() {
    float error=0;
    for(float ratio:{.2f,.8f,1.f,1.6f,4.f}) {
        double integral=0;
        for(int i=0;i<4096;i++) integral+=spreading(float(std::cos(i*TWO_PI/4096)),ratio);
        assert(std::abs(integral*TWO_PI/4096-1.)<1.e-6);
    }
    for(int i=0;i<20000;i++) {
        float k=25.f*i/20000;
        float power=0;
        for(int j=0;j<BANDS;j++) power+=partition(j,k);
        error=std::max(error,std::abs(power-1.f));
    }
    Wind w{3.8f,1.f,0.f,1.f,8};
    double forward=0,back=0,energy=0,curvature=0;
    int active=0;
    for(int b=0;b<BANDS;b++) for(int i=0;i<CELLS;i++) {
        F4 m=mode(w,b,i%N,i/N);
        assert(std::isfinite(m.w) && m.w>=0);
        if(m.w==0) continue;
        ++active;
        const int x=i%N<N/2?i%N:i%N-N,z=i/N<N/2?i/N:i/N-N;
        const double k=std::hypot(x,z)*TWO_PI/period(b);
        double exact=sqrt((GRAVITY*k+CAPILLARITY*k*k*k)*tanh(DEPTH*k));
        double omega=m.z*TWO_PI/LOOP;
        assert(std::abs(omega-exact)<4.5e-5);
        F4 early=evolve(m,0),late=evolve(m,float(LOOP));
        assert(std::hypot(early.x-late.x,early.y-late.y)<1.e-7f);
        double power=double(m.w)*m.w*.5;
        if(x>0) forward+=power;
        if(x<0) back+=power;
        energy+=power;
        curvature+=power*k*k*k*k;
    }
    std::printf("%d modes, height %.7f curvature %.7f wind ratio %.6f partition %.9g\n",
                active,sqrt(energy),sqrt(curvature),forward/back,error);
    assert(active>10000 && forward>10*back && error<1.e-6f);
    assert(sqrt(energy)>.012 && sqrt(energy)<.024);
    assert(sqrt(curvature)>.15 && sqrt(curvature)<.3);
}
void surfaceTest() {
    Wind wind{8.5f,.8f,-.6f,1.5f,8};
    auto controls=build(wind,31.25f);
    SurfaceColumn columns[16*16]{};
    for(int i=0;i<16*16;i++)
        columns[i].fetch=std::min(1.f,float((i/16+i%16)%6)*.25f);
    float cam[CAMERA_FLOATS]{};
    cam[C_TIME]=31.25f; cam[C_FEATURES]=WATER_WAVES; cam[C_SWELL]=1.5f;
    WaveField field=waterField(0,0,cam,{columns,16,16,-8,-8});
    field.ocean={controls.data(),nullptr,.27f};
    float worst=0,grad=0,symmetry=0,range=0;
    int shoulder=0;
    std::mt19937 rng(334);
    std::uniform_real_distribution<float> unit(-5.9f,5.9f);
    for(int i=0;i<17000;i++) {
        V p=vec(unit(rng),0,unit(rng));
        if(i%10==0) p.x=floorf(p.x)+.5f;
        if(i%11==0) p.z=0.f;
        auto t=surface<true>(p,field);
        if(fabsf(t.value)>.064f) ++shoulder;
        range=std::max(range,fabsf(t.value));
        const float step=.00065f;
        const V dx=vec(step,0,0),dz=vec(0,0,step);
        auto diff=[&](V delta) {
            auto a=surface<false>(p-delta,field),b=surface<false>(p+delta,field);
            return vec(b.value-a.value,b.x-a.x,b.z-a.z)/(2*step);
        };
        V x=diff(dx),z=diff(dz);
        grad=std::max({grad,fabsf(x.x-t.x),fabsf(z.x-t.z)});
        worst=std::max({worst,fabsf(x.y-t.xx),fabsf(x.z-t.xz),fabsf(z.y-t.xz),fabsf(z.z-t.zz)});
        symmetry=std::max(symmetry,fabsf(x.z-z.y));
    }
    std::printf("jet max gradient %.7f Hessian %.7f reciprocity %.7f shoulder %d envelope %.6f\n",
                grad,worst,symmetry,shoulder,range);
    assert(shoulder>100 && range<=.10901f);
    assert(grad<.0012f && worst<.005f && symmetry<.004f);
    field.surface={};
    float rebase=0;
    for(int t=0;t<1024;++t) {
        V p=vec((t%32)*.125f-2.f,0,(t/32)*.125f-2.f);
        field.cellX=-29450000; field.cellZ=29510000;
        auto a=surface<true>(p,field);
        field.cellX+=1024; field.cellZ-=1024;
        auto b=surface<true>(p+vec(-1024,0,1024),field);
        rebase=std::max({rebase,fabsf(a.value-b.value),fabsf(a.x-b.x),fabsf(a.z-b.z)});
    }
    std::printf("rebase max %.8g\n",rebase);
    assert(rebase<1.e-6f);
}
}

int main() {
    physical();
    surfaceTest();
    std::puts("PASS finite-depth spectrum, direct DFT, spline Jacobian and world anchoring");
}
