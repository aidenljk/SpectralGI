#pragma once
#include "bsdf.cuh"

// Multiple scattering at a lossless, isotropic GGX dielectric boundary.
// Heitz et al., Multiple-Scattering Microfacet BSDFs with the Smith Model,
// 2016. Heights are represented by -log(CDF) on the current side. Crossing
// the dielectric flips the height distribution. All positions are local
// latent variables at one path vertex, with no displacement of the hit.
namespace rough {
struct Exit {
    V dir;
    float weight;          // throughput of the microsurface walk, before eta^2
    float eta2;            // (incident index / exit index)^2
    bool transmitted;
    int order;
};

// If z points away from the bulk, the ray can leave without encountering
// another facet. Test escape before dividing by the positive projected
// area. For z < 0 the signed Smith lambda is -1-lambda(-z).
SG bool escape(V dir,float alpha,float opticalStep,float& depth) {
    const float z=dir.z;
    const float t=alpha*alpha*(dir.x*dir.x+dir.y*dir.y);
    const float length=sqrtf(z*z+t);
    if(z>0.f) {
        const float area=.5f*t/(length+z);
        if(opticalStep*z>=area*depth) return true;
        depth-=opticalStep*z/area;
    } else if(z<0.f) depth+=opticalStep*(-2.f*z/(length-z));
    return false;
}
SG float opposite(float depth) {
    return depth<.69314718f?-logf(fmaxf(-expm1f(-depth),1.e-35f)):-log1pf(-expf(-depth));
}

// Spherical-cap sampling, also valid when looking up from a valley
// (wi.z < 0). Compute the small cap height without subtracting two
// nearly equal numbers. The existing upper-hemisphere sampler only
// handles views arriving at a surface from outside the microsurface.
SG V facet(V wi,float a,float u,float v) {
    const V view=unit(vec(a*wi.x,a*wi.y,wi.z));
    const float size=view.z>=0.f?1.f+view.z:(view.x*view.x+view.y*view.y)/(1.f-view.z);
    const float dz=v*size;
    const float radius=sqrtf(fmaxf(0.f,dz*(2.f-dz)));
    float s,c;
    sincosf(2.f*PI*u,&s,&c);
    return unit(vec(a*(view.x+radius*c),a*(view.y+radius*s),(1.f-v)*size));
}

// Isolate variable-length scattering from the renderer's primary sample
// dimensions. Sharing the starting seed couples wavelengths while allowing
// different TIR decisions. No fixed scattering-order cut-off.
SG_OPTICAL Exit sample(V in,V face,float alpha,float ni,float nt,unsigned seed) {
    if(ni==nt) return {in,1.f,1.f,true,0};
    const Frame frame=frameOf(face);
    V d=toLocal(frame,in);
    float depth=0.f,weight=1.f;
    bool inside=false;
    int hits=0;
    for(;;) {
        const float opticalStep=-logf(fmaxf(random01(seed),.5f/16777216.f));
        if(escape(d,alpha,opticalStep,depth)) {
            const V out=inside?-d:d;
            const float eta=inside?ni/nt:1.f;
            return {unit(toWorld(frame,out)),weight,eta*eta,inside,hits};
        }
        // A grazing path can recross many facets when the two indices
        // nearly match. The grazing refracted cosine scales as sqrt(dn/n).
        // Delay roulette on this scale. Use a quadratic survival tail so
        // that the compensation grows polynomially, even for a long walk.
        if(!(++hits&63)) {
            const float h=float(hits);
            if(h*h*fabsf(ni-nt)>=256.f*alpha*alpha*fmaxf(ni,nt)) {
                const float q=h/(h+64.f);
                if(random01(seed)>=q*q) return {gray(0.f),0.f,1.f,inside,hits};
                weight/=q*q;
            }
        }
        const float u=random01(seed),v=random01(seed);
        const V m=facet(-d,alpha,u,v);
        const Interface f=solveInterface(d,m,inside?nt:ni,inside?ni:nt);
        if(random01(seed)<f.fresnel) {
            d=unit(f.reflected);
        } else {
            d=-unit(f.refracted);
            inside=!inside;
            depth=opposite(depth);
        }
    }
}
} // namespace rough
