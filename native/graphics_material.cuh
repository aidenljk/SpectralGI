#pragma once
// Hooks at transport boundaries. Proposal edits only change sampling (also the reverse PDF).
// The two attenuation stages see an unordered pair of cosines and cannot break reciprocity.
namespace graphics {
SG Inputs scatterInputs(const Bsdf& m,float nv,float nl,float vh) {
    Inputs in{};
    in.value=gray(1.f);
    in.albedo=m.diffuse;
    // The displaced substrate is diffuse. Its angular boundary factors
    // already used the individual widths. Exposing just the second width
    // here would make a pack see different inputs on the reverse walk.
    in.roughness=m.lambertOnly && m.granular?1.f:sqrtf(m.alpha);
    in.leaf=float(m.leaf);
    in.metal=float(metalId(m)!=0);
    in.metalId=float(metalId(m));
    in.tag=float(m.tag);
    in.angle=vec(fminf(nv,fabsf(nl)),fmaxf(nv,fabsf(nl)),vh);
    return in;
}
SG float proposal(const Bsdf& m,float nv,float p) {
    // An authored spectrum can add diffuse reflection or transmission
    // even to a black RGB texel. Give both lobes support in both directions.
    if (!metalId(m) && active(params.shaders,Reflectance)) p=clampf(p,.02f,.98f);
    if (!active(params.shaders,Proposal) || p<=0.f || p>=1.f) return p;
    auto in=scatterInputs(m,nv,nv,0.f);
    in.value=gray(p);
    return clampf(evaluate(params.shaders,Proposal,in).x,.02f,.98f);
}
SG float attenuation(Inputs& in,float lambda) {
    float f=1.f;
    if (active(params.shaders,BsdfScale)) f=sat(evaluate(params.shaders,BsdfScale,in).x);
    if (active(params.shaders,Spectrum)) {
        in.wavelength=lambda;
        f*=sat(evaluate(params.shaders,Spectrum,in).x);
    }
    return f;
}
SG V rgbAttenuation(const Bsdf& m,float nv,float nl,float vh) {
    auto in=scatterInputs(m,nv,nl,vh);
    V response=gray(active(params.shaders,BsdfScale)?sat(evaluate(params.shaders,BsdfScale,in).x):1.f);
    if (active(params.shaders,Spectrum)) {
        in.wavelength=610.f;
        response.x*=sat(evaluate(params.shaders,Spectrum,in).x);
        in.wavelength=550.f;
        response.y*=sat(evaluate(params.shaders,Spectrum,in).x);
        in.wavelength=460.f;
        response.z*=sat(evaluate(params.shaders,Spectrum,in).x);
    }
    return response;
}
SG V emission(V radiance,float u,float v) {
    if (!active(params.shaders,Emission) || !(maximum(radiance)>0.f)) return radiance;
    Inputs in{};
    in.value=radiance;
    in.uv=vec(u,v,0.f);
    return bound(evaluate(params.shaders,Emission,in),0.f,1.e4f);
}
SG V materialPosition(V p) {
    const float x=p.x+params.shaders.originX,z=p.z+params.shaders.originZ;
    return vec(x-4096.f*floorf(x/4096.f),p.y,z-4096.f*floorf(z/4096.f));
}
SG Inputs glazing(unsigned m,V point,V ng,float u,float v) {
    Inputs in{};
    const unsigned k=kind(m);
    in.position=materialPosition(point);
    in.normal=ng;
    in.uv=vec(u,v,0.f);
    in.source=vec(float(k==1),float(k==2),float(k==6));
    in.albedo=k==2?linear(rgb24(m>>8)):gray(1.f);
    return in;
}
// Scalar perceptual roughness. Keep 0 exact so a pack can restore
// polished panes, including their deterministic slab connections.
SG float frost(float value,unsigned m,V point,V ng,float u,float v) {
    if(active(params.shaders,Frost)) {
        auto in=glazing(m,point,ng,u,v);
        in.value=gray(value);
        value=sat(evaluate(params.shaders,Frost,in).x);
    }
    return value>0.f?fmaxf(value*value,1.e-5f):0.f;
}
// The normal is specified in the same world axes on both sides
// of a pane. The mask keeps a flat film distinct from dry glass.
template<class HitSurface> SG void glassWater(HitSurface& s,float u,float v) {
    if(!active(params.shaders,GlassWater)) return;
    const bool xFace=fabsf(s.ng.x)>.99999f;
    if(!xFace && !(fabsf(s.ng.z)>.99999f)) return;
    const V t=xFace?vec(0,0,1):vec(1,0,0);
    const float c=dot3(s.ns,s.ng);
    auto in=glazing(s.material,s.point,s.ng,u,v);
    in.value=s.coat?vec(dot3(s.ns,t)/c,s.ns.y/c,1.f):gray(0.f);
    const V a=evaluate(params.shaders,GlassWater,in);
    if(a.x==in.value.x && a.y==in.value.y && a.z==in.value.z) return;
    s.coat=a.z>=.5f?255:0;
    const V tangent=t*a.x+vec(0,a.y,0);
    const float k=fminf(1.f,.625f*rsqrtf(fmaxf(1.e-12f,dot3(tangent,tangent))));
    s.ns=s.coat?unit(s.ng+tangent*k):s.ng;
}
template<class HitSurface> SG Inputs materialInputs(const HitSurface& s,float u,float v) {
    Inputs in{};
    in.position=materialPosition(s.point);
    in.normal=s.ns;
    in.albedo=s.albedo;
    in.roughness=sqrtf(s.alpha);
    in.leaf=float(s.leaf);
    in.metal=float(s.metal!=0);
    in.metalId=float(s.metal);
    in.uv=vec(u,v,0.f);
    return in;
}
template<class HitSurface> SG V edit(HitSurface& s,float u,float v,V grain={}) {
    const auto& g=params.shaders;
    auto in=materialInputs(s,u,v);
    if (active(g,Tag)) {
        in.value=gray(0.f);
        s.tag=static_cast<unsigned char>(clampf(evaluate(g,Tag,in).x,0.f,255.f)+.5f);
        in.tag=float(s.tag);
    }
    // Every stage sees the same original dry material, independent of declaration order.
    if (active(g,Pigment) && !s.metal) {
        const unsigned k=kind(s.material);
        if(k==0 || k==4 || k==diffusion::MATERIAL) {
            in.value=gray(float(s.pigment));
            s.pigment=unsigned(clampf(evaluate(g,Pigment,in).x,0.f,31.f)+.5f);
        }
    }
    if(active(g,Sheen) && !s.metal && !s.leaf && s.layer.transmission()==0.f) {
        const unsigned k=kind(s.material);
        if(k==0 || k==4) {
            in.value=gray(s.layer.sheen());
            s.layer.share=-sat(evaluate(g,Sheen,in).x);
        }
    }
    if(active(g,Grain) && !s.metal && !s.leaf && s.layer.share==0.f &&
       (kind(s.material)==0 || kind(s.material)==4)) {
        in.value=grain;
        grain=evaluate(g,Grain,in);
    }
    if (active(g,Albedo) && !s.metal) {
        in.value=in.albedo;
        s.albedo=bound(evaluate(g,Albedo,in),0.f,ALBEDO_CAP);
    }
    if (active(g,Roughness)) {
        in.value=gray(in.roughness);
        float r=clampf(evaluate(g,Roughness,in).x,.045f,1.f);
        s.alpha=r*r;
    }
    if (active(g,Normal)) {
        in.value=in.normal;
        const V n=unit(evaluate(g,Normal,in));
        if (dot3(n,s.ng)>.04f) s.ns=n;
    }
    if (active(g,F0) && !s.metal) {
        in.value=s.f0;
        s.f0=bound(evaluate(g,F0,in),.0001f,.99f);
    }
    return grain;
}
} // namespace graphics
