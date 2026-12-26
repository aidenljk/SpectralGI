#pragma once
// Escape loss of the anisotropic GGX lobe at unit Fresnel. The axes
// are ordered from narrow to wide. Azimuth is folded into [0,pi/2].
// Each (aspect, roughness) slice ends in a row giving the cosine-weighted
// hemispherical mean of the interpolated loss, used to normalise the
// reciprocal multiple-scattering term. See docs/materials.md.
#if !defined(__CUDACC__) && !defined(__CUDACC_RTC__)
#include <algorithm>
#include <array>
#include <cmath>
#include <future>
#include <thread>
#include <vector>
#endif

namespace brushedLut {
constexpr int Mu=48, Phi=16, Wide=40, Aspect=10;
constexpr int Width=Mu+1, Height=Phi+2, Depth=(Wide+1)*(Aspect+1);

#if !defined(__CUDACC__) && !defined(__CUDACC_RTC__)
// Integrate by sampling the VNDF. This cancels D even in narrow polished
// highlights, leaving just G2/G1 for rays in the upper hemisphere.
struct Cap { float u,x,y; };
constexpr int Samples=2048;
using Sequence=std::array<Cap,Samples>;
inline float integrate(const Sequence& seq,float nv,float cosPhi,float sinPhi,float ax,float ay) {
    if(nv<=0 || ay<=0) return 0.f;
    const float r=std::sqrt(1.f-nv*nv),vx=r*cosPhi,vy=r*sinPhi;
    const float x=ax*vx,y=ay*vy,sv=std::sqrt(nv*nv+x*x+y*y);
    const float ux=x/sv,uy=y/sv,uz=nv/sv;
    double sum=0.;
    for(const auto& u:seq) {
        const float hz=u.u*(1.f+uz),z=hz-uz,t=std::sqrt(std::max(0.f,1.f-z*z));
        const float hx=ax*(ux+t*u.x),hy=ay*(uy+t*u.y);
        const float scale=2.f*(vx*hx+vy*hy+nv*hz)/(hx*hx+hy*hy+hz*hz);
        const float nl=hz*scale-nv;
        if(nl<=0.f) continue;
        const float lx=ax*(hx*scale-vx),ly=ay*(hy*scale-vy);
        const float sl=std::sqrt(nl*nl+lx*lx+ly*ly);
        sum+=nl*(sv+nv)/(nl*sv+nv*sl);
    }
    return std::clamp(float(1.-sum/Samples),0.f,1.f);
}
inline void slice(float* out,const Sequence& seq,int k) {
    constexpr double pi=3.141592653589793;
    const float b=std::pow(3.f,float(k/(Wide+1))/Aspect);
    const float rough=float(k%(Wide+1))/Wide,ay=rough*rough,ax=ay/(b*b);
    double mean=0.;
    for(int j=0;j<=Phi;j++) {
        const float x=float(std::cos(.5*pi*j/Phi)), y=float(std::sin(.5*pi*j/Phi));
        float* row=out+j*Width;
        double m=0.;
        for(int i=0;i<=Mu;i++) {
            const float t=float(i)/Mu;
            // At the pole there is a single value for every azimuth.
            row[i]=i==Mu && j?out[i]:integrate(seq,t*t,x,y,ax,ay);
            if(i==0) continue;
            // Linear interpolation in t=sqrt(mu). Two-point Gaussian
            // integration is insufficient here (cubic weight, linear data).
            const double a=double(i-1)/Mu,h=1./Mu;
            const double left=h*(2*a*a*a+2*a*a*h+a*h*h+.2*h*h*h);
            const double right=h*(2*a*a*a+4*a*a*h+3*a*h*h+.8*h*h*h);
            m+=left*row[i-1]+right*row[i];
        }
        mean+=m*(j==0 || j==Phi?.5:1.)/Phi;
    }
    std::fill(out+(Phi+1)*Width,out+Height*Width,float(mean));
}
inline const std::vector<float>& table() {
    // Lazy. The usual sky, isotropic materials and other custom programs
    // never allocate this volume. CPU and GPU share the exact same input.
    static const auto data=[] {
        Sequence seq;
        for(int i=0;i<Samples;i++) {
            unsigned rev=0;
            for(int mask=Samples>>1,x=i;mask;mask>>=1,x>>=1) if(x&1) rev|=mask;
            const float phi=6.28318530718f*(rev+.5f)/Samples;
            seq[i]={(i+.5f)/Samples,std::cos(phi),std::sin(phi)};
        }
        std::vector<float> data(Width*Height*Depth);
        const int count=std::clamp(int(std::thread::hardware_concurrency()),1,12);
        auto work=[&](int start) {
            for(int k=start;k<Depth;k+=count) slice(data.data()+k*Width*Height,seq,k);
        };
        std::vector<std::future<void>> pool;
        for(int i=1;i<count;i++) pool.emplace_back(std::async(std::launch::async,work,i));
        work(0);
        for(auto& f:pool) f.get();
        return data;
    }();
    return data;
}
inline float lookup(float x,float y,float z) {
    const int i=std::clamp(int(x),0,Width-2),j=std::clamp(int(y),0,Height-2),k=std::clamp(int(z),0,Depth-2);
    const float* a=table().data()+i+Width*(j+Height*k);
    const float u=x-i,v=y-j,w=z-k;
    auto line=[&](int off) { return a[off]+u*(a[off+1]-a[off]); };
    auto plane=[&](int start) { return line(start)*(1.f-v)+line(start+Width)*v; };
    return plane(0)*(1.f-w)+plane(Width*Height)*w;
}
#else
static __device__ __forceinline__ float lookup(float x,float y,float z) {
    return tex3D<float>(params.brushedTable,x+.5f,y+.5f,z+.5f);
}
#endif
} // namespace brushedLut
