#pragma once
#include "../solar_footprint.cuh"
#include "../resampling.cuh"
#include "../shore_sun.cuh"

// Reference and interactive RGB walks use different proposals. The
// surface mixture below applies only to interactive play. Volumetric
// and underwater reference proposals keep their own densities.
// Sample the reflected solar disk after scattering in air. This compact
// guide shares the survey and elliptical slope distribution with the
// spectral walk. The actual water normal, visibility and Fresnel factor
// still come from the path. The light/phase MIS pair keeps the original
// phase density since this step already applies the proposal ratio.
namespace solarPool {
struct Guide {
    V flat;
    float broad, narrow, blend;
    unsigned char images;
};
// A specular wall can reflect an image of the sun in a lake. In
// axis-aligned worlds either horizontal component can change sign.
// Fold each *direction* before evaluating the original anisotropic
// density. The Jacobian of each reflection is one.
struct SurfaceGuide { V sun; float primary,x,z,back; };
SG SurfaceGuide surface(const KeyLight& k,V p,V normal,float importance) {
    const auto& grid=params.waves.surface;
    if(!k.sun || !(k.dir.y>.02f) || !grid.columns || grid.levels==SurfaceGrid::Dry ||
       !(p.y>grid.pool-.28f && p.y<grid.pool+160.f)) return {};
    const V d=shore::axis(k.dir);
    const float facing=dot3(normal,d);
    const float main=k.dir.y<.30f?.195f:k.dir.y<.55f?.055f:.015f;
    const float primary=facing<-.12f?0.f:main;
    const float q=k.dir.y<.32f?(importance<.25f?.024f:.015f):.0035f;
    const float x=2.f*d.x*normal.x,z=2.f*d.z*normal.z;
    return {k.dir,primary,facing-x<-.12f?0.f:q,facing-z<-.12f?0.f:q,
            facing-x-z<-.12f?0.f:.5f*q};
}
SG shore::Image lobe(V sun) {
    const float width=shore::bandwidth();
    return shore::image(Guide{sun,SUN_1MC,SUN_1MC+.5f*width*width,0.f,0});
}
SG float share(const SurfaceGuide& g) { return g.primary+g.x+g.z+g.back; }
SG bool draw(const SurfaceGuide& g,unsigned seed,V& wi) {
    if(!(share(g)>0.f)) return false;
    unsigned branch=hash32(seed^0x71ae84d3u);
    const float u=random01(branch);
    if(u>=share(g)) return false;
    const float radius=random01(branch);
    wi=shore::sample(lobe(g.sun),radius,random01(branch));
    if((u>=g.primary && u<g.primary+g.x) || u>=g.primary+g.x+g.z) wi.x=-wi.x;
    if(u>=g.primary+g.x) wi.z=-wi.z;
    return true;
}
SG float surfacePdf(const SurfaceGuide& g,V wi,float base) {
    if(!(share(g)>0.f)) return base;
    auto a=lobe(g.sun);
    float result=base*(1.f-share(g));
    if(g.primary>0.f) result+=g.primary*shore::density(a,wi);
    if(g.x>0.f) result+=g.x*shore::density(a,vec(-wi.x,wi.y,wi.z));
    if(g.z>0.f) result+=g.z*shore::density(a,vec(wi.x,wi.y,-wi.z));
    if(g.back>0.f) result+=g.back*shore::density(a,vec(-wi.x,wi.y,-wi.z));
    return result;
}

SG float sample(const KeyLight& k,V p,const Scatter& v,V& w,unsigned& seed,bool& chosen) {
    Guide g{k.dir,k.oneMinusCos,0.f,0.f,0};
    shore::add(g,p,gray(0.f));
    if(!g.images) return 1.f;
    const auto a=shore::image(g);
    const float overlap=henyeyGreenstein(-dot3(v.wo,a.d),v.g);
    const float q=clampf(.1f+.39f*overlap,.1f,.28f);
    sunlight::Disk disk{};
    const float r=.20f*shore::glint(disk,g,p);
    const float draw=random01(seed);
    chosen=draw<r+(1.f-r)*q;
    float inv=1.f;
    if(draw<r) w=-sunlight::sample(disk,seed);
    else if(chosen) w=shore::resample<8>(g,p,seed,inv);
    const float m=henyeyGreenstein(-dot3(v.wo,w),v.g);
    const float base=(1.f-q)*m+q*shore::density(a,w);
    return inv*m/(r>0.f?(1.f-r)*base+r*sunlight::density(disk,-w):base);
}
SG bool reflect(const Interface& f,bool pool,unsigned& seed,V& weight) {
    const float q=shore::reflectionChance(f.fresnel,pool && inKeyCone(keyLight(),f.reflected));
    const bool selected=random01(seed)<q;
    weight=weight*shore::branchWeight(f.fresnel,q,selected);
    return selected;
}

SG V oneBand(int band) {
    return vec(band==0?3.f:0.f,band==1?3.f:0.f,band==2?3.f:0.f);
}
// A perfect reflection is independent of the IOR. The provisional
// band only selected a branch. Average over that choice conditional
// on reflection. Its marginal probability is the mean of the three
// actual coins, including any tilting towards the sun. Refraction
// still keeps one wavelength and its own conditional weight.
SG_OPTICAL V reflectionWeight(V dir,V face,V n,const Boundary& b,bool glint) {
    const V incident=-waveFrame::toFacet(-dir,face,n);
    const float r=solveInterface(incident,n,indexOf(b.from,0),indexOf(b.to,0)).fresnel;
    const float g=solveInterface(incident,n,indexOf(b.from,1),indexOf(b.to,1)).fresnel;
    const float blue=solveInterface(incident,n,indexOf(b.from,2),indexOf(b.to,2)).fresnel;
    const float sum=shore::reflectionChance(r,glint)+shore::reflectionChance(g,glint)+shore::reflectionChance(blue,glint);
    return sum>0.f?vec(r,g,blue)*(3.f/sum):gray(0.f);
}
SG bool splitBand(const Interface& f,bool pool,unsigned& seed,V& weight,int& band,
                  V dir,V face,V n,const Boundary& b) {
    const bool glint=pool && inKeyCone(keyLight(),f.reflected);
    const float q=shore::reflectionChance(f.fresnel,glint);
    if(random01(seed)>=q) {
        weight=weight*oneBand(band)*shore::branchWeight(f.fresnel,q,false);
        return false;
    }
    weight=weight*reflectionWeight(dir,face,n,b,glint);
    band=-1;
    return true;
}
// From water the disk is refracted. Draw the BSDF/guide coin before
// generating a direction. A null BSDF event is part of the proposal.
SG bool below(const KeyLight& k,V p,float n,const Scatter& v,V& w,unsigned& seed,
              bool& chosen,float& pdf,V& throughput) {
    const V flat=-solveInterface(-k.dir,vec(0,1,0),1.f,n).refracted;
    const Frame frame=frameOf(flat);
    const auto& waves=params.waves;
    const auto& surface=waves.surface;
    const float time=params.camera[C_TIME];
    const float radius=time<0.f?.003f:.013f+.45f*shore::bandwidth()*(1.f-.68f*k.dir.y);
    const shore::Image broad{flat,frame.t,frame.b,radius,radius};
    const int at=columnAt(surface,p);
    const float height=at<0?-1.f:sunlight::projectedDepth(surface,p,flat,surface.columns[at].water-p.y);
    float blend=0.f;
    sunlight::Disk disk{};
    if(time<0.f || (height>0.f && height<6.f)) {
        const Frame light=frameOf(k.dir);
        blend=.85f*sunlight::project(disk,p,time<0.f?0.f:height,flat,k.dir,light.t,light.b,
                                     sqrtf(2.f*k.oneMinusCos),1.f/n,time,waves,0.f,params.waterMesh);
    }
    const float q=v.medium?.18f:.32f;
    const float r=random01(seed);
    chosen=r<q;
    if(chosen) {
        if(r<blend*q) w=sunlight::sample(disk,seed);
        else {
            const float u=random01(seed);
            w=shore::sample(broad,u,random01(seed));
        }
    } else if(v.medium) w=samplePhase(v,seed);
    else if(!sampleBsdf(v.bsdf,v.wo,seed,w)) return false;
    const BsdfEval e=evalScatter(v,w);
    if(!(e.pdf>0.f) || maximum(e.value)<=0.f) return false;
    const float density=(1.f-blend)*shore::density(broad,w)+(blend>0.f?blend*sunlight::density(disk,w):0.f);
    pdf=e.pdf;
    throughput=throughput*e.value*(1.f/((1.f-q)*pdf+q*density));
    return true;
}
} // namespace solarPool
