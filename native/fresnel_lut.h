#pragma once
// Directional energy of a rough dielectric boundary.
// x: outgoing cosine, refined around the critical angle
// y: log roughness, z: signed function of the index ratio.
// Each row holds T(c)/sqrt(T_avg), and sqrt(T_avg) for the irradiance shortcut.
// T = 1 - integral(GGX * F * cos). The two directional factors give a
// reciprocal diffuse BRDF whose integral is exactly Rd * (1 - E_spec).
#if !defined(__CUDACC__) && !defined(__CUDACC_RTC__)
#include <algorithm>
#include <array>
#include <cmath>
#include <vector>
#include <future>
#endif
namespace boundaryLut {
constexpr int Half=32, Cosines=2*Half+1, Width=Cosines+1, Height=33, Depth=113;
constexpr float Minimum=.045f;
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
#define LAYER_FN static __device__ __forceinline__
#else
#define LAYER_FN static inline
#endif

// Relative index of the paint / carrier, with the LabPBR F0 specified in air.
LAYER_FN float relative(float airF0,float host) {
    const float r=sqrtf(fminf(.99990f,fmaxf(0.f,airF0)));
    return (1.f+r)/((1.f-r)*host);
}
// Unpolarized dielectric Fresnel, also for eta<1. Evaluate the transmitted
// normal component directly. At equal indices there is no grazing reflection.
LAYER_FN float fresnel(float c,float eta) {
    const float e=eta*eta;
    if(e==1.f) return 0.f;
    const float q=(e-1.f)+c*c;
    if(q<=0.f) return 1.f;
    const float s=sqrtf(q),a=(c-s)/(c+s),b=(e*c-s)/(e*c+s);
    return .5f*(a*a+b*b);
}
LAYER_FN float zIndex(float eta) {
    // Two media close to index-matched can still exhibit a narrow critical
    // or grazing lobe. Give the innermost 20 slices to this transition.
    const float q=sqrtf(fabsf(log2f(eta)));
    const float range=eta<1.f?.912848f:1.67864f;
    const float s=q<.125f?log2f(1.f+1016.f*q)*(20.f/7.f):
                  20.f+((Depth/2-20)/range)*(sqrtf(q-.0625f)-.25f);
    return (Depth/2)+copysignf(fminf(float(Depth/2),s),eta-1.f);
}
LAYER_FN float yIndex(float alpha) {
    return fmaxf(0.f,(1.f-log2f(alpha)/log2f(Minimum*Minimum))*(Height-1));
}
LAYER_FN float xIndex(float c,float alpha,float eta) {
    if(eta>=1.f) return sqrtf(c)*(Cosines-1);
    const float critical=sqrtf(fmaxf(0.f,1.f-eta*eta));
    const float delta=c-critical, width=alpha*(eta+alpha);
    if(delta<0.f) {
        const float u=log2f((c+width)/(width-delta))/log2f(1.f+critical/width);
        return (1.f+u)*(.5f*Half);
    }
    return Half+log2f(1.f+delta/width)/log2f(1.f+(1.f-critical)/width)*Half;
}
struct Energy { float transmission,loss,peak,average; };
static_assert(sizeof(Energy)==4*sizeof(float),"RGBA boundary texture");

#if !defined(__CUDACC__) && !defined(__CUDACC_RTC__)
// Built once per process. Spherical-cap sampling of visible GGX normals
// cancels the very narrow D at the smooth end of the table. The remaining
// integrand is F times G2/G1. Reflecting the azimuth halves the domain.
struct Node { float u,x,y; };
constexpr int Samples=1024;
using Sequence=std::array<Node,Samples>;
inline float integrate(const Sequence& seq,float c,float a,float eta) {
    const float nv=std::max(c,.00001f),vx=a*sqrtf(1.f-nv*nv);
    const float sv=sqrtf(nv*nv+vx*vx),x=vx/sv,z=nv/sv;
    float sum=0.f;
    for(const Node& u:seq) {
        const float hz=u.u*(1.f+z),t=hz-z,r=sqrtf(std::max(0.f,1.f-t*t));
        const float hx=a*(x+r*u.x),hy=a*r*u.y;
        const float inv=1.f/sqrtf(hx*hx+hy*hy+hz*hz);
        const float vh=(sqrtf(1.f-nv*nv)*hx+nv*hz)*inv;
        const float nl=2.f*vh*hz*inv-nv;
        if(nl<=0.f) continue;
        const float sl=sqrtf(a*a+(1.f-a*a)*nl*nl);
        sum+=fresnel(vh,eta)*(nl*(sv+nv)/(nl*sv+nv*sl));
    }
    return std::max(0.f,1.f-sum/Samples);
}
inline float abscissa(int i,float alpha,float eta) {
    if(eta>=1.f) {
        const float u=float(i)/(Cosines-1);
        return u*u;
    }
    const float critical=sqrtf(std::max(0.f,1.f-eta*eta));
    const float u=float(i-Half)/Half,width=alpha*(eta+alpha);
    if(i<Half) {
        const float v=expf(log1pf(critical/width)*(1.f+2.f*u));
        return std::clamp((v*(critical+width)-width)/(1.f+v),0.f,critical);
    }
    return std::min(1.f,critical+width*expm1f(log1pf((1.f-critical)/width)*u));
}

// Angular moments of the diffuse substrate under the same GGX interface.
// p(u)=2u T(u)/mean(T). After azimuthal integration of the signed Fujii
// term, g(v)=sin(theta_v) * E_p[sin(theta_u)*(1/max(u,v)-1)]/pi.
// This is decreasing in v. The peak g(0) normalizes a single bounce
// and its deficit U(v)=g(0)-g(v) is non-negative. See rough_diffuse.cuh.
// Two cumulative integrals build all outgoing angles in linear time.
inline void angular(Energy* out,const float* t,const float* mu) {
    constexpr double pi=3.14159265358979323846;
    constexpr double offset=.5/1.7320508075688772;
    double s[Cosines]{},cs[Cosines]{};
    for(int i=1;i<Cosines;i++) {
        const double step=double(mu[i])-mu[i-1];
        s[i]=s[i-1]; cs[i]=cs[i-1];
        for(double k:{.5-offset,.5+offset}) {
            const double c=mu[i-1]+step*k;
            const double f=t[i-1]+k*(t[i]-t[i-1]);
            const double term=step*f*std::sqrt(std::max(0.,1.-c*c));
            s[i]+=term;
            cs[i]+=term*c;
        }
    }
    const double norm=pi*t[Cosines], end=s[Cosines-1]-cs[Cosines-1],peak=end/norm;
    double mean=0.;
    for(int i=0;i<Cosines;i++) {
        const double c=mu[i];
        const double sum=end-s[i]+(c>0.?cs[i]/c:0.);
        const double g=std::sqrt(std::max(0.,1.-c*c))*sum/norm;
        out[i]={t[i],float(std::max(0.,peak-g)),float(peak),0.f};
        if(i) {
            // Simpson is exact for c times two linear interpolants.
            const double a=mu[i-1],b=t[i-1],d=out[i-1].loss;
            const double j=t[i],k=out[i].loss;
            mean+=(c-a)/3.*(a*b*d+c*j*k+.5*(a+c)*(b+j)*(d+k));
        }
    }
    const float avg=float(mean/t[Cosines]);
    for(int i=0;i<Cosines;i++) out[i].average=avg;
    // The last texel also stores a lower bound on transmission(c) /
    // coupling(c) in air. Across an interval the numerator is a convex
    // combination and the denominator is monotonic. With eta>=1 all
    // rows have the same abscissas, so the bound survives interpolation.
    float lower=1.f;
    for(int i=1;i<Cosines;i++) {
        const float x=1.f-.5f*mu[i],coupled=1.f-x*x*x*x*x;
        if(coupled>0.f) lower=std::min(lower,std::min(t[i-1],t[i])/coupled);
    }
    out[Cosines]={t[Cosines],.98f*lower,float(peak),avg};
}
inline void row(Energy* target,const Sequence& seq,int y,int z) {
    float out[Width]{},mu[Cosines]{};
    const float alpha=exp2f(log2f(Minimum*Minimum)*(1.f-float(y)/(Height-1)));
    const float s=std::abs(z-Depth/2);
    const float t=.25f+(s-20.f)*((z<Depth/2?.912848f:1.67864f)/(Depth/2-20));
    const float q=s<20.f?(exp2f(s*(7.f/20.f))-1.f)/1016.f:t*t+.0625f;
    const float eta=exp2f(z<Depth/2?-q*q:q*q);
    float sum=0.f,prev=0.f;
    for(int i=0;i<Cosines;i++) {
        const float c=mu[i]=abscissa(i,alpha,eta);
        out[i]=eta==1.f?1.f:integrate(seq,c,alpha,eta);
        // Integrate the piecewise linear T(c) with density 2c.
        if(i) sum+=(c-prev)*((2.f*prev+c)*out[i-1]+(prev+2.f*c)*out[i])*(1.f/3.f);
        prev=c;
    }
    out[Cosines]=sqrtf(std::max(sum,1.e-7f));
    for(int i=0;i<Cosines;i++) out[i]/=out[Cosines];
    angular(target,out,mu);
}
inline const std::vector<Energy>& table() {
    static const auto data=[] {
        Sequence seq{};
        for(int i=0;i<Samples;i++) {
            unsigned rev=0;
            for(int mask=Samples>>1,x=i;mask;mask>>=1,x>>=1) if(x&1) rev|=mask;
            const float angle=3.14159265359f*(rev+.5f)/Samples;
            seq[i]={(i+.5f)/Samples,cosf(angle),sinf(angle)};
        }
        std::vector<Energy> a(Width*Height*Depth);
        const int count=std::clamp(int(std::thread::hardware_concurrency()),1,12);
        auto work=[&](int start) {
            for(int z=start;z<Depth;z+=count)
                for(int y=0;y<Height;y++) row(&a[(z*Height+y)*Width],seq,y,z);
        };
        std::vector<std::future<void>> pool;
        for(int i=1;i<count;i++) pool.emplace_back(std::async(std::launch::async,work,i));
        work(0);
        for(auto& f:pool) f.get();
        return a;
    }();
    return data;
}
// Scalar boundary queries need only the directional transmission.
// Keep the same corner weights and operation order as the full Energy.
template<class Read,class Mix> inline auto trilinear(float x,float y,float z,Read read,Mix mix) {
    const int i=std::clamp(int(x),0,Width-2),j=std::clamp(int(y),0,Height-2),k=std::clamp(int(z),0,Depth-2);
    const auto* a=table().data()+i+Width*(j+Height*k);
    const float u=x-i,v=y-j,w=z-k;
    auto line=[&](int off) { return mix(read(a[off]),read(a[off+1]),u); };
    auto plane=[&](int start) { return mix(line(start),line(start+Width),v); };
    return mix(plane(0),plane(Width*Height),w);
}
inline Energy energy(float x,float y,float z) {
    auto mix=[](Energy a,Energy b,float t) {
        return Energy{a.transmission+t*(b.transmission-a.transmission),
                      a.loss+t*(b.loss-a.loss),a.peak+t*(b.peak-a.peak),a.average+t*(b.average-a.average)};
    };
    return trilinear(x,y,z,[](Energy a){return a;},mix);
}
inline float lookup(float x,float y,float z) {
    return trilinear(x,y,z,[](const Energy& a){return a.transmission;},
                     [](float a,float b,float t){return a+t*(b-a);});
}
#else
static __device__ __forceinline__ Energy energy(float x,float y,float z) {
    const auto a=tex3D<float4>(params.boundaryTable,x+.5f,y+.5f,z+.5f);
    return {a.x,a.y,a.z,a.w};
}
LAYER_FN float lookup(float x,float y,float z) {
    return energy(x,y,z).transmission;
}
#endif
#undef LAYER_FN
} // namespace boundaryLut
