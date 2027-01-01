#pragma once
#include "ray_queries.h"
// A ray query is one monochromatic radiance event. The extension owns
// its path, wavelength probabilities, MIS rule, roulette and film.
// Reuse the transport shared by the existing light and camera walks.
namespace ray {
SG void describe(Output& out,const Surface& s,bool front,const Wavelengths& w) {
    out.material=s.material;
    out.instance=s.instance;
    out.quad=s.quad;
    if (params.panels && s.instance>=params.panelBase) {
        const auto& model=params.panels[s.instance-params.panelBase];
        out.instance=model.section;
        out.quad+=model.first;
    }
    out.area=0.f;
    if(kind(s.material)==5) {
        // Geometric area is independent of emitter selection, UV cropping
        // and whether a uniform emitter bypassed the texture lookup.
        const Quad& q=params.sections[s.instance][s.quad];
        const V p=position(q.v[0]),diag=position(q.v[2])-p;
        const V a=cross3(position(q.v[1])-p,diag);
        const V b=cross3(diag,position(q.v[3])-p);
        out.area=.5f*(sqrtf(dot3(a,a))+sqrtf(dot3(b,b)));
    }
    out.layer=s.layer.share;
    out.contact=s.contact;
    out.flags|=(s.displaced?Displaced:0u)|(s.upperTriangle?Upper:0u);
    out.flags|=(front?Front:0u)|(s.leaf?Leaf:0u)|(unsigned(s.metal)<<8)|(unsigned(s.tag)<<16)|(unsigned(s.coat)<<24);
    out.geometric=four(s.ng,s.coverage);
    out.shading=four(s.ns,s.alpha);
    out.albedo=four(s.albedo,float(s.pigment));
    // Report the intrinsic entrance material. A subsequent sampled
    // displacement may use a different, symmetric pair of endpoints.
    Bsdf m{};
    m.diffuse=s.albedo; m.alpha=s.alpha; m.leaf=s.leaf; m.tag=s.tag; m.layer=s.layer;
    const bool interfaceOnly=transmissive(s.material) && s.coverage<=0.f;
    const bool lamp=kind(s.material)==5 && (s.material&UNIFORM_EMITTER);
    m.response=diffuseResponse(s);
    float diffuse=lamp || interfaceOnly || s.metal?0.f:diffuseSpectrum(m,w).v[0];
    if(m.leaf && m.layer.transmission()>0.f) {
        const float q=m.layer.transmission();
        if(m.layer.frosted()) {
            const auto flux=frostedLeaf(m,diffuse,w.l[0]);
            diffuse=flux.r/(1.f-q);
            out.response.z=flux.t;
        } else {
            const unsigned id=foliage::profile(m);
            out.response.z=q*(id?foliage::transmit(diffuse,q,foliage::ratio(id,w.l[0])):diffuse);
        }
    }
    out.f0=four(s.f0,diffuse);
}
SG void surfaceLight(Output& out,const Surface& s,const bidir::State& st) {
    if(!(out.flags&Front) || kind(s.material)!=5) return;
    out.radiance.x=emitterSpectrum(s,st.w,st.d).v[0];
    const int i=emitterIndexOf(s.instance,s.quad);
    if(i<0) return;
    // A probe can hit a dark but opaque part of a lamp (a handle).
    // Outside the sampled rectangle the reverse density is exactly zero.
    const Emitter& e=params.emitters[i];
    if(e.uv2.z!=0.f && !(maximum(s.emission)>0.f)) {
        const V a=color3(e.edgeU),b=color3(e.edgeV),n=cross3(a,b),d=s.point-color3(e.corner);
        const float u=dot3(d,cross3(b,n)),v=dot3(d,cross3(n,a)),det=dot3(n,n);
        if(u<0.f || v<0.f || u>det || v>det) return;
    }
    const float r=out.position.w, c=fmaxf(fabsf(dot3(s.ng,st.d)),1.e-6f);
    out.radiance.z=lightStrategies().pEmitters*globalEmitterProbability(i)*r*r/
                   (c*fmaxf(params.emitters[i].corner.w,1.e-12f));
}
SG void environment(Output& out,const bidir::State& st) {
    out.event=Sky;
    const bool inside=st.media.current!=0;
    const KeyLight k=keyLight();
    const LightPick mix=lightStrategies();
    out.radiance.x=sourceSpectrum(skyRadiance(st.d),st.w,st.d,EnvironmentSource).v[0];
    if(!inside) {
        out.radiance.y=sourceSpectrum(keyRadiance(k,st.d,st.o),st.w,st.d,KeySource).v[0];
        out.radiance.z=mix.env?mix.pEnv*envPdf(st.d):0.f;
        // Direction density is independent of visibility, lunar phase
        // within the cone and the value at the selected wavelength.
        out.radiance.w=inKeyCone(k,st.d)?mix.pSun/k.solid:0.f;
    }
}

SG void specular(Output& out,const Input& in,const bidir::State& st,const bidir::Hitinfo& h,bidir::Rng& rng) {
    out.event=h.film?Film:BoundaryHit;
    if(!h.film && sampledBoundary(h.sf)) {
        // A sample-only scattering event. A smooth-interface split request
        // has no effect here. The marginal angular density is not available.
        const auto step=sampleSpectralBoundary(st.d,h.sf,h.b,st.w.l[0],rng.seed());
        out.flags|=Rough;
        out.shading=four(paneWater(h.sf)?(h.front?h.sf.ns:-h.sf.ns):sideFace(st.d,h.sf.ng),
                         h.sf.boundaryAlpha);
        out.response.z=float(step.order);
        out.response.w=sqrtf(step.eta2);
        if(!(step.weight>0.f)) return;
        out.direction=four(step.dir,0.f);
        out.continuation=four(interfaceOrigin(h.sf,step.dir),step.weight*step.eta2);
        if(step.transmitted) { out.medium=h.b.next.current; out.outer=h.b.next.outer; }
        else out.flags|=Reflected;
        return;
    }
    out.flags|=Delta;
    const Interface& f=h.f;
    out.response.z=f.fresnel;
    out.response.w=f.eta;
    // Thin-film transmission has already been sampled in advance().
    // A forced branch on glass or water includes its probability in
    // the weight. The two forced branches may be added without MIS.
    const bool forced=!h.film && (in.options&(Reflect|Transmit));
    const bool reflect=h.film || (forced?(in.options&Reflect)!=0:rng.next()<f.fresnel);
    if(!h.film) out.shading=four(h.side.ns,0.f);
    if(!reflect && !h.side.tOk) return;
    const float probability=h.film?1.f:reflect?f.fresnel:1.f-f.fresnel;
    const float scale=reflect?1.f:f.eta*f.eta;
    const V d=reflect?f.reflected:f.refracted;
    out.response.x=probability*scale;
    out.direction=four(d,probability);
    out.continuation=four(interfaceOrigin(h.sf,d),scale*(forced?probability:1.f));
    if(reflect) out.flags|=Reflected;
    else { out.medium=h.b.next.current; out.outer=h.b.next.outer; }
}

SG void directLight(Output& out,const bidir::Hitinfo& h,const bidir::State& st,const SolarGuide& solar,float spatial,unsigned seed) {
    // Independent dimensions: requesting the optional shadow test must
    // not perturb the continuation stream or the next vertex's seed.
    const auto lights=bidir::makeLights(read3(OFF.sceneCenter),OFF.sceneRadius);
    bidir::Illum il{};
    bidir::Rng rng{hash32(seed^0x74ab205fu)};
    if(!bidir::illuminate(lights,h.p,rng,st.w,il) || il.directPdfW<=0.f) return;
    const SpecEval bsdf=bidir::evalDirS(h.sc,h.sc.wo,il.dir,st.w);
    const V start=bidir::startOf(h,il.dir);
    unsigned shadowSeed=rng.seed();
    const SP tr=bidir::visibility(OptixTracer{},start,il,st.media,st.w,shadowSeed);
    out.source=1u+unsigned(il.source);
    out.light=four(il.dir,il.directPdfW);
    out.direct={il.Le.v[0]*tr.v[0],spatial*bsdf.value.v[0],solarMix(solar,bsdf.pdf,il.dir),il.finite?il.dist:0.f};
}

SG void scatter(Output& out,const Input& in,bidir::Hitinfo& h,bidir::State& st,bidir::Rng& rng) {
    out.event=h.medium?Volume:SurfaceHit;
    SP weight=sp(1.f);
    if(h.medium) {
        if(h.sc.bubbles) {
            out.flags|=Bubble;
            out.albedo.w=bubble::cosine(st.w.l[0]);
        } else if(h.sc.aquatic) {
            out.albedo.w=aquatic::averageCosine(h.sc.particles,st.w.l[0]);
            out.response.z=aquatic::fraction(h.sc.particles,st.w.l[0]);
        } else out.albedo.w=h.sc.g;
    } else {
        surfaceLight(out,h.sf,st);
        if(h.sc.diffusionFace) {
            const V original=h.p;
            scatterSpatial(h.sc,h.p,weight,st.w,rng.seed());
            if(dot3(h.p-original,h.p-original)>0.f) out.flags|=Spatial;
        }
        const Bsdf face=bidir::orient(h.sc.bsdf,h.sc.wo);
        out.geometric=four(face.ng,out.geometric.w);
        out.shading=four(scatterNormal(face),face.alpha);
    }
    // Report the full proposal density in both directions of the
    // camera / direct-light MIS pair, including evaluation requests.
    SolarGuide solar{};
    if(in.options&Solar) {
        const auto lights=bidir::makeLights(read3(OFF.sceneCenter),OFF.sceneRadius);
        solar=bidir::cameraGuide(lights,st,h);
    }
    if(in.options&Direct) directLight(out,h,st,solar,weight.v[0],in.seed);
    V wi;
    const bool manual=in.options&Evaluate;
    if(manual) {
        // A replay of the sampled float vector must evaluate exactly the
        // same distribution. An extra rsqrt can move a critical ray by
        // an ulp, magnified by the inverse Snell map near tangency.
        wi=color3(in.evaluate);
        if(fabsf(dot3(wi,wi)-1.f)>1.e-6f) wi=unit(wi);
    }
    else if(!bidir::pickSolar(solar,rng,wi) && !bidir::sampleScatter(h.sc,rng,wi)) return;
    const SpecEval e=bidir::evalDirS(h.sc,h.sc.wo,wi,st.w);
    const float value=e.value.v[0]*weight.v[0];
    const float pdf=solarMix(solar,e.pdf,wi);
    out.direction=four(wi,pdf);
    out.continuation=four(bidir::startOf(h,wi),manual?value:pdf>0.f?value/pdf:0.f);
    out.response.w=e.pdf;
    out.response.x=value;
    out.response.y=bidir::pdfDir(h.sc,wi,h.sc.wo);
}

SG void run(Output& out,const Input& in) {
    const unsigned command=in.options&3u;
    const float limit=in.origin.w>0.f?in.origin.w:RAY_INFINITE;
    bidir::State st{};
    st.o=color3(in.origin);
    st.d=unit(color3(in.direction));
    st.look=(in.options&Look)!=0;
    st.len=1; st.band=1; st.specular=true; st.finite=true;
    st.media={in.medium==~0u?cameraMediumOf():in.medium,in.outer};
    st.beta=sp(1.f);
    out.medium=st.media.current; out.outer=st.media.outer;
    out.instance=out.quad=~0u;
    out.foreground.w=1.f;
    out.seed=in.seed;
    #pragma unroll
    for(int i=0;i<NW;++i) { st.w.l[i]=in.direction.w; st.w.pdf[i]=1.f; }
    out.observer=four(filmRgb(st.beta,st.w),1.f);
    const OptixTracer tracer{};
    if(command==Locate) {
        out.event=MediumId;
        out.medium=mediumAt(tracer,st.o);
        out.outer=0;
    } else if(command==Visibility) {
        out.event=Shadow;
        out.observer.w=shadowSpectral(tracer,st.o,st.d,limit,st.media,st.w,out.seed,st.look).v[0];
    } else if(command==Intersect) {
        const Hit hit=tracer.closest(st.o,st.d,fminf(limit,offlineFar()),st.look);
        if(hit.t<0.f) {
            if(in.origin.w>0.f) out.event=Miss;
            else environment(out,st);
            return;
        }
        const Surface s=unpack(hit,st.o,st.d);
        describe(out,s,dot3(s.ng,st.d)<0.f,st.w);
        out.position=four(s.point,hit.t);
        out.event=dielectric(s.material)?BoundaryHit:thinFilm(s.material)?Film:SurfaceHit;
        if(sampledBoundary(s)) { out.flags|=Rough; out.shading.w=s.boundaryAlpha; }
        else if(out.event==BoundaryHit) out.shading.w=0.f;
        surfaceLight(out,s,st);
    } else {
        bidir::Rng rng{in.seed};
        bidir::Hitinfo h{};
        float first=-1.f;
        const auto event=bidir::advance<true>(tracer,st,rng,h,&first);
        out.medium=st.media.current; out.outer=st.media.outer;
        out.observer.w=st.beta.v[0];
        if(event==bidir::ESCAPE) environment(out,st);
        else if(event==bidir::DEAD) out.event=Absorbed;
        else {
            out.position=four(h.p,h.dist);
            if(!h.medium) describe(out,h.sf,h.front,st.w);
            if(event==bidir::SPECULAR) specular(out,in,st,h,rng);
            else scatter(out,in,h,st,rng);
        }
        if((in.options&Camera) && first>=0.f) {
            const auto m=atmosphere::foreground(st.d,first,st.w);
            out.foreground=four(m.plate,m.through.v[0]);
            out.observer.w*=m.through.v[0];
            // A transmitting filter can lead to the sky. Preserve the
            // key-hit density and reuse the sky's unused material slot.
            if(event==bidir::ESCAPE) out.albedo.w=m.light.v[0];
            else out.radiance.w=m.light.v[0];
        }
        out.seed=rng.s;
    }
}
} // namespace ray

extern "C" __global__ void __raygen__queries() {
    const unsigned i=optixGetLaunchIndex().x;
    ray::Output out{};
    ray::run(out,OFF.queryInput[i]);
    OFF.queryOutput[i]=out;
}
