#pragma once
// Homogeneous, passive water. The optical coefficients are per block (one metre).
// Direction sampling uses the same phase measure for importance and radiance.
namespace aquatic {
struct Water { float absorption,scattering; };
#include "pure_water.h"

SG Water clear(float nm) {
    if (nm>750.f) {
        // Continue the former near-infrared tail beyond the measured table.
        const float u=clampf((nm-750.f)*.1f,0.f,8.f);
        const float a=u<1.f?2.857f-.307f*u:u<3.f?2.55f-.095f*(u-1.f):
            u<5.f?2.36f-.145f*(u-3.f):u<7.f?2.07f-.015f*(u-5.f):2.04f-.02f*(u-7.f);
        return {a,.0004f*powf(750.f/nm,4.32f)};
    }
    const float t=clampf((nm-360.f)*.2f,0.f,78.f);
    const int i=min(int(t),77);
    const Water a=pure[i],b=pure[i+1];
    return {a.absorption+(t-i)*(b.absorption-a.absorption),a.scattering+(t-i)*(b.scattering-a.scattering)};
}

// A bounded palette fit, not an inference of water chemistry from sRGB.
// Anchor the dissolved tail at 440 nm and the particle loading at 550.
// Never make a dyed water body more transparent than the pure sample.
struct Profile { float dissolved,neutral,particles; };
SG Profile profile(unsigned medium,float turbidity) {
    const V a=waterAbsorption(medium);
    const float neutral=.008f*(a.x/.30f+2.f*(a.y/.085f))*(1.f/3.f);
    return {fmaxf(0.f,a.z-.00635f-neutral),neutral,
            turbidity*sqrtf((a.y/.085f)*(a.z/.045f))};
}
SG Water coefficients(Profile p,float nm) {
    const Water w=clear(nm);
    return {w.absorption+p.neutral+p.dissolved*expf(-.014f*(nm-440.f)),w.scattering+p.particles*(550.f/nm)};
}
SG float fraction(float particles,float nm) {
    const float b=clear(nm).scattering;
    return b/(b+particles*(550.f/nm));
}
SG float averageCosine(float particles,float nm) {
    return .92996306f*(1.f-fraction(particles,nm));
}

// The RGB walk uses three fixed wavelengths, and the packet walk evaluates
// the same profiles at the actual lane wavelengths. Air is a separate medium.
constexpr float LiveLoading=.012f,Red=610.f,Green=550.f,Blue=460.f;
SG V rgbExtinction(unsigned medium,V& scattering) {
    const bool drop=kind(medium)==LIQUID_DROP;
    const Profile p=drop?Profile{}:profile(medium,LiveLoading);
    const Water r=coefficients(p,Red),g=coefficients(p,Green),b=coefficients(p,Blue);
    scattering=drop?gray(0.f):vec(r.scattering,g.scattering,b.scattering);
    return vec(r.absorption,g.absorption,b.absorption)+scattering;
}

// F is the scattering probability in a cone. q = sin^2(angle/2).
// dF/dq divided by 4*pi is the density per unit solid angle.
struct Knot { float q,u,slope; };
#include "particle_curve.h"
constexpr int Bins=(Octaves+1)*Divisions+1;
struct Interval {
    float lo,width,base,mass,rate,a,b;
    inline explicit Interval(int i) {
        const Knot l=curve[i],r=curve[i+1];
        lo=l.q; width=r.q-l.q; base=l.u; mass=r.u-l.u;
        rate=mass/width; a=l.slope/rate; b=r.slope/rate;
    }
    // A monotone rational quadratic shares endpoint derivatives and CDF
    // values between bins. Sample its exact inverse, including bin zero.
    inline float density(float q) const {
        const float t=sat((q-lo)/width),s=1.f-t;
        const float d=1.f+(a+b-2.f)*s*t;
        return (rate/(4.f*PI))*(b*t*t+2.f*t*s+a*s*s)/(d*d);
    }
    inline float invert(float u) const {
        const float p=sat((u-base)/mass);
        const float c=a-p*(a+b-2.f);
        const float root=sqrtf(fmaxf(0.f,c*c+4.f*(1.f-c)*p));
        return lo+width*(2.f*p/(c+root));
    }
};

SG_OPTICAL float particleDensity(float q) {
    const float x=log2f(fmaxf(q,curve[1].q))*float(Divisions);
    const int i=q<curve[1].q?0:min(Bins-1,1+int(float(Octaves*Divisions)+x+fmaxf(0.f,x+float(Divisions))));
    return Interval(i).density(q);
}
SG_OPTICAL float particleQuantile(float u) {
    int lo=0,hi=Bins;
    #pragma unroll
    for (int k=0;k<7;++k) {
        const int m=(lo+hi)/2;
        if (curve[m].u<=u) lo=m;
        else hi=m;
    }
    return Interval(lo).invert(u);
}
static_assert(Bins<=128,"Increase the quantile search depth");
constexpr float Depolarization=.835f;
struct Lobes {
    float molecule,particle;
    inline float value(float weight) const {
        // Preserve the molecular tail when the particle peak is large.
        return molecule*weight+particle*(1.f-weight);
    }
};
SG Lobes lobes(V incoming,V outgoing) {
    // 1 - dot() rounds to zero before the forward mass has vanished.
    const V chord=incoming-outgoing;
    const float q=sat(.25f*dot3(chord,chord)),mu=1.f-2.f*q;
    return {(1.f+Depolarization*mu*mu)/(4.f*PI*(1.f+Depolarization/3.f)),particleDensity(q)};
}
SG float molecularQuantile(float u) {
    // A mixture of a uniform cosine and the inverse CDF of 3*cos^2/2.
    const float x=u*(1.f+Depolarization/3.f);
    return x<1.f?x:.5f*(1.f+cbrtf(fminf(1.f,2.f*(x-1.f)*(3.f/Depolarization)-1.f)));
}
SG V sample(V direction,float weight,unsigned& seed) {
    const float u=random01(seed);
    const float q=u<weight?molecularQuantile(u/weight):particleQuantile((u-weight)/(1.f-weight));
    const float r=2.f*sqrtf(fmaxf(0.f,q*(1.f-q)));
    float s,c;
    sincosf(2.f*PI*random01(seed),&s,&c);
    return toWorld(frameOf(direction),vec(r*c,r*s,1.f-2.f*q));
}
} // namespace aquatic
