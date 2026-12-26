#pragma once
// Compact-support waterfall mist. Each kernel is rho0 * max(0, 1-r^2)^2
// in ellipsoid coordinates. The line integral is a quintic. Analytic
// transmittance and sampled collisions share the same clipped interval.
#include "optics.cuh"

#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
#define SG_MIST_MEMBER __forceinline__ __device__
#else
#define SG_MIST_MEMBER inline
#endif
namespace mist {
constexpr float anisotropy=.76f;

struct Chord {
    float centre,halfLength,peak,lo,hi;
    // Integral between normalized offsets. Factor out the interval to
    // avoid subtracting two nearly equal CDF values near the boundary.
    static SG_MIST_MEMBER float area(float a,float b) {
        const float m=(a+b)*.5f,h=(b-a)*.5f;
        // 1-m^2 = (1-a*b)-h^2. Preserve the low bits at either tip
        // even when (a+b)/2 rounds to the endpoint. A double product
        // avoids a software fmaf call on generic x86 host builds.
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
        const float c=fmaf(-a,b,1.f)-h*h;
#else
        const float c=float(1.-double(a)*b)-h*h;
#endif
        return (b-a)*(c*c+h*h*(2.f*m*m-2.f/3.f+.2f*h*h));
    }
    SG_MIST_MEMBER float depth() const { return peak*halfLength*area(lo,hi); }
    SG_MIST_MEMBER float distance(float s) const { return centre+halfLength*s; }
    // Integral from the left endpoint to -1+h. Folding at the
    // midpoint keeps the cubic zero at the origin on either side.
    static SG_MIST_MEMBER float tail(float h) {
        return h*h*h*(4.f/3.f-h*(1.f-.2f*h));
    }
    SG_MIST_MEMBER float invert(float value) const {
        const float inv=1.f/fmaxf(peak*halfLength,1.e-30f);
        const float left=tail(1.f+lo)+value*inv;
        const bool right=left>8.f/15.f;
        // Form the residual BEFORE normalizing it. Even a small
        // subtraction error in the full CDF moves hits near the tips.
        const float delta=(right?depth()-value:value)*inv;
        const float a=right?-hi:lo;
        const float target=right?tail(1.f+a)+delta:left;
        // Interpolate tail^{-1}(8 x^3/15) / x at six Chebyshev nodes
        // on [0,1], then take one Newton step on the clipped integral.
        const float x=cbrtf(1.875f*target);
        const float h=x*(.73674654f+x*(.13998163f+x*(.007798705f+
                         x*(.20892764f+x*(-.27009373f+x*.17642666f)))));
        const float u=h-1.f,d=h*(2.f-h);
        const float root=u+(delta-area(a,u))/fmaxf(d*d,1.e-30f);
        return distance(clampf(right?-root:root,lo,hi));
    }
};

SG bool clip(Chord& c,const MistNode& n,V o,V d,float end) {
    const V scale=vec(n.u,n.v,n.w),p=(o-vec(n.x,n.y,n.z))*scale,v=d*scale;
    const float inv=1.f/dot3(v,v);
    const float t=-dot3(p,v)*inv;
    const V perpendicular=p+v*t;
    const float a=1.f-dot3(perpendicular,perpendicular);
    if(a<=0.f) return false;
    const float h=sqrtf(a*inv);
    if(t+h<=0.f || t-h>=end) return false;
    const float lo=fmaxf(-1.f,-t/h),hi=fminf(1.f,(end-t)/h);
    c={t,h,n.peak*a*a,lo,hi};
    return hi>lo;
}

SG float inverse(float x) { return fabsf(x)>1.e-22f?1.f/x:(x<0.f?-1.e22f:1.e22f); }
struct Ray {
    V o,d,inv;
    SG_MIST_MEMBER bool meets(const MistNode& n,float end) const {
        const V a=(vec(n.x,n.y,n.z)-o)*inv,b=(vec(n.u,n.v,n.w)-o)*inv;
        const float lo=fmaxf(fminf(a.x,b.x),fmaxf(fminf(a.y,b.y),fminf(a.z,b.z)));
        const float hi=fminf(fmaxf(a.x,b.x),fminf(fmaxf(a.y,b.y),fmaxf(a.z,b.z)));
        return fmaxf(lo,0.f)<=fminf(hi,end);
    }
    SG_MIST_MEMBER bool next(MistField field,unsigned& index,float end,Chord& c) const {
        while(index<field.count) {
            const MistNode& n=field.nodes[index++];
            if(!n.skip) {
                if(clip(c,n,o,d,end)) return true;
            } else if(!meets(n,end)) index=n.skip;
        }
        return false;
    }
};
SG Ray ray(V o,V d) { return {o,d,vec(inverse(d.x),inverse(d.y),inverse(d.z))}; }

#undef SG_MIST_MEMBER
// Directional and environment photons must cover all possible
// scattering positions. Use the root box of each packed tree. A
// singleton stores a centre and reciprocal axes instead of a box.
SG float radius(MistField f,V origin) {
    float r2=0.f;
    for(unsigned i=0;i<f.count;) {
        const MistNode& n=f.nodes[i++];
        const V a=vec(n.x,n.y,n.z)-origin;
        V span;
        if(n.skip) {
            const V b=vec(n.u,n.v,n.w)-origin;
            span=vec(fmaxf(fabsf(a.x),fabsf(b.x)),fmaxf(fabsf(a.y),fabsf(b.y)),
                     fmaxf(fabsf(a.z),fabsf(b.z)));
            i=n.skip;
        } else span=vec(fabsf(a.x)+1.f/n.u,fabsf(a.y)+1.f/n.v,fabsf(a.z)+1.f/n.w);
        r2=fmaxf(r2,dot3(span,span));
    }
    return sqrtf(r2);
}

// The water photon grid estimates the sum of the collision densities
// at a point. Query the same compact support without choosing a ray.
SG_OPTICAL float density(MistField f,V p) {
    float rho=0.f;
    for(unsigned i=0;i<f.count;) {
        const MistNode& n=f.nodes[i++];
        if(n.skip) {
            if(p.x<n.x || p.y<n.y || p.z<n.z || p.x>n.u || p.y>n.v || p.z>n.w) i=n.skip;
        } else {
            const V x=(p-vec(n.x,n.y,n.z))*vec(n.u,n.v,n.w);
            const float h=fmaxf(0.f,1.f-dot3(x,x));
            rho+=n.peak*h*h;
        }
    }
    return rho;
}

SG bool any(MistField f,V o,V d,float end) {
    unsigned i=0; Chord c;
    return f.count && ray(o,d).next(f,i,end,c);
}
// Smallest interval containing all intersected droplets. Equiangular
// sampling can land in a gap. There the scattering coefficient is zero.
SG_OPTICAL bool span(MistField f,V o,V d,float limit,float& first,float& last) {
    const Ray r=ray(o,d);
    unsigned i=0; Chord c;
    first=limit; last=0.f;
    while(r.next(f,i,limit,c)) {
        // Retain exact segment endpoints when the eye or target is
        // inside a kernel. Reconstructing them from the chord loses ulps.
        first=c.lo> -1.f?0.f:fminf(first,fmaxf(0.f,c.centre-c.halfLength));
        last=c.hi<1.f?limit:fmaxf(last,fminf(limit,c.centre+c.halfLength));
    }
    return last>first;
}

enum class Extra { None, Moment, Density };
template<Extra Measure=Extra::None>
SG_OPTICAL float depth(MistField f,V o,V d,float end,float* extra=nullptr) {
    unsigned i=0; Chord c;
    float total=0.f,weighted=0.f;
    const Ray r=ray(o,d);
    while(r.next(f,i,end,c)) {
        const float tau=c.depth();
        if constexpr(Measure==Extra::Density) {
            const float u=(end-c.centre)/c.halfLength;
            const float q=fmaxf(0.f,1.f-u*u);
            weighted+=c.peak*q*q;
        } else if constexpr(Measure==Extra::Moment) {
            // Integral of u(1-u^2)^2 from lo to hi.
            const float a=1.f-c.lo*c.lo,b=1.f-c.hi*c.hi;
            weighted+=c.centre*tau+c.peak*c.halfLength*c.halfLength*((a*a*a-b*b*b)/6.f);
        }
        total+=tau;
    }
    if constexpr(Measure!=Extra::None) *extra=weighted;
    return total;
}

// The minimum of the independent inhomogeneous Poisson processes has
// the sum density, including overlapping lobes. Consume an exponential
// optical distance across empty kernels by memorylessness. After a hit,
// restart the exponential and only inspect earlier points of later lobes.
// A nonnegative budget supplies the first optical distance, for example
// when conditioning on a collision anywhere along the camera segment.
template<class R>
SG_OPTICAL float collision(MistField f,V o,V d,float end,R& rng,float budget=-1.f) {
    unsigned i=0; Chord c;
    const Ray r=ray(o,d);
    float answer=1.e30f;
    while(r.next(f,i,end,c)) {
        if(budget<0.f) budget=-logf(fmaxf(1.f-rng.next(),1.e-12f));
        const float tau=c.depth();
        if(budget>=tau) budget-=tau;
        else {
            answer=end=clampf(c.invert(budget),0.f,end);
            budget=-1.f;
        }
    }
    return answer;
}
} // namespace mist
