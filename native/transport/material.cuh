#pragma once
#include "../thin_film.cuh"
#include "../pigment.cuh"
// Spectral interfaces, dispersive branch weights and per-wavelength BSDF evaluation.
SG float spectralIndex(unsigned m,float lambda) {
    const unsigned k=kind(m)==LIQUID_DROP?3:kind(m);
    if(graphics::active(params.shaders,graphics::Indices) && (k==3 || k==1 || k==2 || k==6)) {
        // A non-dispersive interface evaluates the program at a fixed
        // wavelength. All its lanes must see exactly the same geometry.
        const bool varying=k==3?OFF.waterDispersion:OFF.dispersion;
        graphics::Inputs in{};
        in.wavelength=varying?lambda:550.f;
        in.value=vec(varying?waterIndex(lambda):indexOf(3u,1),
                     varying?glassIndex(lambda):indexOf(1u,1),
                     varying?iceIndex(lambda):indexOf(6u,1));
        const V v=graphics::evaluate(params.shaders,graphics::Indices,in);
        return clampf(k==3?v.x:k==6?v.z:v.y,1.00001f,4.f);
    }
    if(k==3) return OFF.waterDispersion?waterIndex(lambda):indexOf(m,1);
    if(!OFF.dispersion) return indexOf(m,1);
    if(k==1 || k==2) return glassIndex(lambda);
    if(k==6) return iceIndex(lambda);
    return 1.f;
}
SG bool dispersive(unsigned from,unsigned to) {
    const unsigned a=kind(from), b=kind(to);
    const bool water=OFF.waterDispersion && (waterIndexKind(a) || waterIndexKind(b));
    const bool solid=OFF.dispersion && (a==1 || a==2 || a==6 || b==1 || b==2 || b==6);
    return water || solid;
}
SG float interfaceIndex(unsigned m,float lambda) { return m?spectralIndex(m,lambda):1.f; }
// The normal and hemisphere transform are independent of wavelength.
// Share them with secondary lanes and the light-path adjoint.
struct InterfaceSide { V ns; bool water, tOk; };
SG V sideFace(V dir,V ng) { return dot3(dir,ng)<0.f?ng:-ng; }
SG bool dispersiveBoundary(const Surface& sf,Boundary b) {
    return dispersive(b.from,b.to) || (OFF.waterDispersion && paneWater(sf));
}
SG rough::Exit sampleSpectralBoundary(V d,const Surface& sf,Boundary b,float wavelength,unsigned seed,bool light=false,float trial=-1.f) {
    const float ni=interfaceIndex(b.from,wavelength),nt=interfaceIndex(b.to,wavelength);
    if(paneWater(sf)) return rainGlass::sample(d,sf.ng,sf.ns,ni,nt,spectralIndex(3u,wavelength),light,seed,trial);
    return rough::sample(d,sideFace(d,sf.ng),sf.boundaryAlpha,ni,nt,seed);
}
SG Interface interfaceOnNormal(V dir,V ng,Boundary b,float lambda,const InterfaceSide& side,bool& tOk) {
    const float ni=interfaceIndex(b.from,lambda), nt=interfaceIndex(b.to,lambda);
    const Interface f=side.water?waveFrame::solve(dir,sideFace(dir,ng),side.ns,ni,nt):
                                 solveInterface(dir,side.ns,ni,nt);
    tOk=f.fresnel<1.f;
    return f;
}
SG Interface interfaceSpectralN(V dir,V ng,V point,unsigned material,Boundary b,float lambda,float time,InterfaceSide& side,bool displaced=false) {
    const V face=sideFace(dir,ng);
    side.water=kind(material)==3;
    side.ns=side.water?waveFrame::normal(face,waterNormalAt(slopeBase(face,displaced),point,time)):face;
    return interfaceOnNormal(dir,ng,b,lambda,side,side.tOk);
}
// A shared reflection / transmission coin has to cover every active lane.
// At the critical angle the hero can be totally reflected while other
// wavelengths still transmit. In the mixed region choose the mean Fresnel
// and divide each branch by the actual proposal. Away from this region the
// hero already has good support. Collapse and reconnection retain their
// single-hero transmission density.
SG float splitReflection(V dir,V ng,Boundary b,const InterfaceSide& side,
                         const Interface& hero,const Wavelengths& w) {
    if(side.tOk && hero.fresnel>.0001f && hero.fresnel<.2f) return hero.fresnel;
    float sum=hero.fresnel;
    bool transmit=side.tOk;
#pragma unroll
    for(int i=1;i<NW;++i) {
        bool ok;
        const Interface fi=interfaceOnNormal(dir,ng,b,w.l[i],side,ok);
        sum+=fi.fresnel;
        transmit=transmit||ok;
    }
    if(!transmit) return 1.f;
    return sum>0.f?clampf(sum*(1.f/NW),.0001f,.9999f):0.f;
}

// Wavelength splitting (dispersive refraction): band 0 = the packet's four wavelengths travel together, band 1..NW =
// wavelength band-1 alone. A path of four wavelengths that refracts dispersively becomes four single-wavelength
// branches, each refracted with its own index and carrying only its own channel (the other channels zero), weighted
// (1-F_i)/(1-F_hero) against the hero's sampling of the event. Every branch is a path of its own wavelength sampled
// with that wavelength's density, so its channel keeps the ordinary 1/NW share of the packet estimate - unlike the
// collapse to the hero (x NW, the other three dropped: every caustic of a dispersive interface turned into one
// saturated wavelength per path; under water that was all sunlight, relMSE 8.5x that without dispersion).
// (Selects, not array indexing with a run-time lane: a dynamically indexed per-thread array lives in local memory,
// which cost the path tracer 24% when the interface wavelength was read as w.l[lane].)
SG float laneWavelength(const Wavelengths& w,int band) {
    if constexpr (NW==1) return w.l[0];
    else return band<=1?w.l[0]:band==2?w.l[1]:band==3?w.l[2]:w.l[3];
}
SG SP bandOnly(const SP& s,int lane) {
    SP r;
#pragma unroll
    for(int i=0;i<NW;++i) r.v[i]=i==lane?s.v[i]:0.f;
    return r;
}

// ---- Spectral BSDF: the reflectance parameters are upsampled as reflectance spectra and the BSDF is evaluated per
// wavelength (passive at every wavelength whenever the RGB model is passive for reflectances in [0,1]). Upsampling the
// finished RGB BSDF value as an unbounded spectrum instead scaled a bounded shape by 2 max(rgb): a passive red
// material reflected more than it received at long wavelengths (hemispherical albedo 1.7 at 700 nm, review 1).
// For the eight measured conductors, upsample only the artist's tint. The spectral shape and its
// angular change come from the complex refractive index. F0-only metals use Schlick at each wavelength.
// The shape of the multiple-scattering return depends on liquid-water
// absorption (Dierssen 2019, eq. 8). Project out the largest matching
// neutral component. An authored albedo may add a coloured remainder.
SG_OPTICAL SP foamSpectrum(V color,const Wavelengths& w) {
    const V k=sea::foamColor();
    const float base=sat(fminf(color.x/k.x,fminf(color.y/k.y,color.z/k.z)));
    const V residual=color-k*base;
    SP value=sp(0.f);
    if(maximum(residual)>1.e-6f) {
        const float t=fmaxf(1.f-base,1.e-6f);
        value=albedoSpectrum(OFF.rgbTable,residual*(1.f/t),w)*t;
    }
    for(int i=0;i<NW;++i) {
        const float a=aquatic::clear(w.l[i]).absorption;
        value.v[i]=sat(value.v[i]+base*expf(-sqrtf(.0103f*a)));
    }
    return value;
}
// The intrinsic pigment is evaluated before Fresnel coupling or multiple
// scattering. It cannot depend on arrival direction. Reconnected paths
// can cache the same coefficients for all four incident directions.
SG SP diffuseSpectrum(const Bsdf& m,const Wavelengths& w) {
    const float S=m.layer.snow();
    V base=m.diffuse;
    if(S>0.f) {
        // Remove the nonabsorbing RGB proxy before recovering the
        // substrate spectrum. The slab acts once per wavelength.
        const float t=m.layer.frosted()?m.layer.leafShare():0.f;
        base=vec(snowFilm::backing(base.x,S,t),snowFilm::backing(base.y,S,t),snowFilm::backing(base.z,S,t));
    }
    SP d=m.response==WHITE_WATER?foamSpectrum(base,w):
        pigment::spectrum(OFF.rgbTable,base,w,pigmentId(m));
    // On thin foliage this is the bare budget for both sides. Apply
    // the slab after the measured transmission split in dielectricLane.
    if(S>0.f && !m.layer.frosted()) {
        const float mass=S/snowFilm::scattering(1.f,params.camera[C_GRAIN_RADIUS]);
        for(int i=0;i<NW;++i)
            d.v[i]=snowFilm::reflected(d.v[i],S,snowFilm::absorption(mass,w.l[i]));
    }
    if(graphics::active(params.shaders,graphics::Reflectance)) {
        if(m.response==BLACK_EMITTER || metalId(m)) return sp(0.f);
        auto in=graphics::scatterInputs(m,0.f,0.f,0.f);
        for(int i=0;i<NW;++i) {
            in.wavelength=w.l[i];
            in.value=gray(d.v[i]);
            d.v[i]=sat(graphics::evaluate(params.shaders,graphics::Reflectance,in).x);
        }
    }
    return d;
}
SG SP fresnelSpectrum(const Bsdf& m,const Wavelengths& w) {
    V color=metalId(m) && metalId(m)!=255?conductorTint(metalId(m),m.f0):m.f0;
    return albedoSpectrum(OFF.rgbTable,color,w);
}
SG float bareMetalLane(const Bsdf& m,const BsdfParts& p,MultiScatter ms,float tint,float lambda) {
    if(m.exterior) {
        const V nk=metalId(m)==255?artisticConstants(tint):opticalConstants(metalId(m),lambda);
        return metalInMedium(nk,spectralIndex(m.exterior,lambda),p.vh,p.spec,ms,metalId(m)==255?1.f:tint);
    }
    float f=p.fres+(1.f-p.fres)*tint, avg=schlickAverage(tint);
    if(metalId(m)!=255) {
        const V nk=opticalConstants(metalId(m),lambda);
        f=tint*conductorFresnel(p.vh,nk.x,nk.y);
        avg=tint*nk.z;
    }
    return p.spec*f+ms.value*multiWeight(avg,ms.meanLoss);
}
// Pack-selected optical constants and film are properties of the
// material, independent of the two path directions. Coverage mixes
// complete BSDFs, including the rough multiple-scattering tail.
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
static __device__ __noinline__
#else
static inline
#endif
float layeredMetal(const Bsdf& m,const BsdfParts& p,MultiScatter ms,float tint,float lambda) {
    const auto& program=params.shaders;
    auto in=graphics::scatterInputs(m,0.f,0.f,0.f);
    in.albedo=m.f0;
    in.wavelength=lambda;
    const float host=m.exterior?spectralIndex(m.exterior,lambda):1.f;
    const V base=metalId(m)==255?artisticConstants(tint):opticalConstants(metalId(m),lambda);
    V nk=vec(base.x,base.y,metalId(m)==255?1.f:tint);
    bool changed=false;
    if(graphics::active(program,graphics::Conductor)) {
        in.value=nk;
        const V v=graphics::evaluate(program,graphics::Conductor,in);
        changed=v.x!=nk.x || v.y!=nk.y || v.z!=nk.z;
        if(changed) nk=vec(clampf(v.x,.0001f,32768.f),clampf(v.y,0.f,32768.f),sat(v.z));
    }
    V film=vec(0.f,1.46f,1.f);
    if(graphics::active(program,graphics::Film)) {
        in.value=film;
        film=graphics::evaluate(program,graphics::Film,in);
    }
    const float coverage=film.x>0.f?sat(film.z):0.f;
    float result=0.f;
    if(coverage<1.f) {
        const float bare=changed?metalInMedium(nk,host,p.vh,p.spec,ms,nk.z)
                                :bareMetalLane(m,p,ms,tint,lambda);
        result=(1.f-coverage)*bare;
    }
    if(coverage>0.f) {
        const interference::Stack stack{host,clampf(film.y,1.f,4.f),nk.x,nk.y,
                                        2.f*PI*fminf(2000.f,film.x)/lambda};
        const float direct=nk.z*interference::reflectance(stack,p.vh);
        const float avg=ms.value>0.f?nk.z*interference::moment(stack):0.f;
        result+=coverage*(p.spec*direct+ms.value*multiWeight(avg,ms.meanLoss));
    }
    return result;
}
SG float metalLane(const Bsdf& m,const BsdfParts& p,MultiScatter ms,float tint,float lambda) {
    if(params.shaders.mask&graphics::WalkMask&graphics::MetalStages)
        return layeredMetal(m,p,ms,tint,lambda);
    return bareMetalLane(m,p,ms,tint,lambda);
}
SG_OPTICAL snowFilm::Flux frostedLeaf(const Bsdf& m,float d,float lambda) {
    const float S=m.layer.snow(),t=m.layer.leafShare();
    const unsigned leaf=foliage::profile(m);
    const float through=leaf?foliage::transmit(d,t,foliage::ratio(leaf,lambda)):d;
    const float mass=S/snowFilm::scattering(1.f,params.camera[C_GRAIN_RADIUS]);
    return snowFilm::canopy((1.f-t)*d,t*through,S,snowFilm::absorption(mass,lambda));
}
SG float dielectricLane(const Bsdf& m,const BsdfParts& p,float d,float f,float lambda) {
    const unsigned leaf=foliage::profile(m);
    if(m.leaf && m.layer.frosted() && p.diff>0.f) {
        const auto flux=frostedLeaf(m,d,lambda);
        const float q=m.layer.transmission();
        d=p.nl<0.f?flux.t/q:flux.r/(1.f-q);
    } else if(leaf && p.nl<0.f && p.diff>0.f)
        d=foliage::transmit(d,m.layer.transmission(),foliage::ratio(leaf,lambda));
    if(m.granular) {
        const float host=m.exterior?spectralIndex(m.exterior,lambda):1.f;
        const auto t=substrate::evaluate(f,host,m.alpha,p.nv,p.nl,p.vh,p.tangent,false,grainCone(m,p));
        return p.spec*t.F+p.diff*t.diffuse(d);
    }
    if(m.exterior) {
        const float host=spectralIndex(m.exterior,lambda);
        const auto t=immersion::response(f,host,m.alpha,p.nv,fabsf(p.nl),p.vh);
        return p.spec*t.F+p.diff*d*t.diffuse;
    }
    return p.spec*(p.fres+(1.f-p.fres)*f)+p.diff*d*(1.f-f);
}
// Packet paths share the same geometry. A reconnected path has a
// separate view direction and therefore separate factors per wavelength.
SG float pileLane(const Bsdf& m,const sheen::Factors& terms,float d,float f,float bare) {
    const auto pile=sheen::response(terms,d,f);
    return bare+m.layer.sheen()*(pile.specular+pile.diffuse-bare);
}
// Apply the outer interface once, including the pile. Never divide by
// a grazing transmittance or subtract one bright lobe from another.
SG_OPTICAL float waterFilmLane(const Bsdf& m,const BsdfParts& p,float bare,float lambda) {
    const float eta=spectralIndex(3u,lambda);
    const float t=filmAtSurface(m,p,eta);
    return t*bare+boundaryLut::fresnel(p.vh,eta)*p.film;
}
SG_OPTICAL SP waterFilmPacket(const Bsdf& m,const BsdfParts& p,SP bare,const Wavelengths& w) {
    if(!OFF.waterDispersion) {
        const float eta=spectralIndex(3u,550.f);
        const float t=filmAtSurface(m,p,eta);
        const float shine=boundaryLut::fresnel(p.vh,eta)*p.film;
        return bare*t+sp(shine);
    }
    for(int i=0;i<NW;i++) bare.v[i]=waterFilmLane(m,p,bare.v[i],w.l[i]);
    return bare;
}
// The MLT kernel evaluates both subpaths inside every mutation. Sharing
// this routine reduces driver compilation and register pressure there.
#ifdef SG_MLT
SG_OPTICAL
#else
SG
#endif
SP bsdfSpectrum(const Bsdf& m,const BsdfParts& p,const Wavelengths& w) {
    if(p.spec<=0.f && p.diff<=0.f && p.film<=0.f) return sp(0.f);
    const SP f=fresnelSpectrum(m,w);
    SP r;
    if(metalId(m)) {
        if(p.spec<=0.f) return sp(0.f);
        const MultiScatter ms=conductorReturn(m,p);
        for(int i=0;i<NW;++i) r.v[i]=metalLane(m,p,ms,f.v[i],w.l[i]);
    } else {
        const SP d=diffuseSpectrum(m,w);
        // LabPBR supplies a scalar F0. In air it is independent of
        // wavelength, even when the underlying pigment is strongly coloured.
        bool neutral=true;
        for(int i=1;i<NW;++i) neutral&=f.v[0]==f.v[i];
        if(m.granular && m.lambertOnly) {
            // The incident factor is already carried by the walk.
            if(!m.exterior && neutral) {
                const float x=p.diff*subsurface::exit(f.v[0],m.alpha,p.nl,1.f,p.tilt);
                for(int i=0;i<NW;++i) r.v[i]=d.v[i]*x;
            } else for(int i=0;i<NW;++i) {
                const float host=m.exterior?spectralIndex(m.exterior,w.l[i]):1.f;
                r.v[i]=p.diff*d.v[i]*subsurface::exit(f.v[i],m.alpha,p.nl,host,p.tilt);
            }
        } else if(m.granular && !m.exterior && neutral) {
            const auto t=substrate::evaluate(f.v[0],1.f,m.alpha,p.nv,p.nl,p.vh,p.tangent,false,grainCone(m,p));
            for(int i=0;i<NW;++i) r.v[i]=p.spec*t.F+p.diff*t.diffuse(d.v[i]);
        } else {
            for(int i=0;i<NW;++i) r.v[i]=dielectricLane(m,p,d.v[i],f.v[i],w.l[i]);
        }
        // The angular factors have no wavelength dependence. Keep
        // the dye, pile tint and each return to the backing spectral.
        if(m.layer.sheen()>0.f) {
            const auto terms=pileFactors(m,p);
            for(int i=0;i<NW;++i) r.v[i]=pileLane(m,terms,d.v[i],f.v[i],r.v[i]);
        }
    }
    if(m.coat) r=waterFilmPacket(m,p,r,w);
    if(params.shaders.mask&graphics::WalkMask&graphics::ScatteringStages) {
        auto in=graphics::scatterInputs(m,p.nv,p.nl,p.vh);
        float f=graphics::active(params.shaders,graphics::BsdfScale)?
            sat(graphics::evaluate(params.shaders,graphics::BsdfScale,in).x):1.f;
        r=r*f;
        if(graphics::active(params.shaders,graphics::Spectrum)) {
            for(int i=0;i<NW;++i) {
                in.wavelength=w.l[i];
                r.v[i]*=sat(graphics::evaluate(params.shaders,graphics::Spectrum,in).x);
            }
        }
    }
    return r;
}
struct SpecEval { SP value; float pdf; };
SG_OPTICAL SpecEval waterPhase(float particles,V in,V out,const Wavelengths& w) {
    const auto pair=aquatic::lobes(in,out);
    SP value;
#pragma unroll
    for(int i=0;i<NW;++i) value.v[i]=pair.value(aquatic::fraction(particles,w.l[i]));
    return {value,pair.value(aquatic::fraction(particles,aquatic::Green))};
}
SG_OPTICAL SpecEval bubblePhase(V in,V out,const Wavelengths& w) {
    const auto ph=bubble::phase(in,out);
    SP value;
#pragma unroll
    for(int i=0;i<NW;++i) value.v[i]=ph.value(w.l[i]);
    return {value,ph.pdf()};
}
SG SpecEval evalPhase(const Scatter& v,V in,V out,const Wavelengths& w) {
    if(v.bubbles) return bubblePhase(in,out,w);
    if(v.aquatic) return waterPhase(v.particles,in,out,w);
    const float p=henyeyGreenstein(dot3(in,out),v.g);
    return {sp(p),p};
}
// value = f(wo,wi) |ns.wi| per wavelength (medium: the phase function), pdf: density of sampling wi from wo.
SG SpecEval evalScatterSpectral(const Scatter& v,V wi,const Wavelengths& w) {
    if(v.medium) return evalPhase(v,-v.wo,wi,w);
    const BsdfParts p=evalBsdfParts(v.bsdf,v.wo,wi);
    return {bsdfSpectrum(v.bsdf,p,w),p.pdf};
}

// The surface chart is area preserving and the profile is reversible. Its
// forward and adjoint densities cancel in the MIS recurrences. Disable the
// cell guide at the displaced lobe: the adjoint would need the entry cell.
SG void scatterSpatial(Scatter& v,V& p,SP& beta,const Wavelengths& w,unsigned seed,V sourceNs) {
    const diffusion::Result r=diffusion::apply(v,p,seed,sourceNs);
    if(r.transmitted) v.cell=-1;
    beta=beta*r.gain;
    if(r.invPdf>0.f) {
#pragma unroll
        for(int i=0;i<NW;++i)
            beta.v[i]*=r.invPdf*diffusion::response(r.slab,w.l[i],r.distance,
                                                  diffusion::wavelengthScale(r.scales,w.l[i]));
        const Bsdf& b=v.bsdf;
        if(b.granular) {
            const SP x=albedoSpectrum(OFF.rgbTable,r.entry.f0,w),y=fresnelSpectrum(b,w);
            const float a=r.entry.alpha,c=r.cosine;
            const float firstHost=b.exterior?spectralIndex(b.exterior,w.l[0]):1.f;
            const float first=subsurface::entry(x.v[0],a,c,y.v[0],b.alpha,firstHost,r.tilt);
            beta.v[0]*=first;
            for(int i=1;i<NW;++i) {
                const float host=b.exterior?spectralIndex(b.exterior,w.l[i]):1.f;
                const bool same=host==firstHost && x.v[0]==x.v[i] && y.v[0]==y.v[i];
                beta.v[i]*=same?first:subsurface::entry(x.v[i],a,c,y.v[i],b.alpha,host,r.tilt);
            }
            if(b.coat && r.tilt.cosine>0.f) {
                if(!OFF.waterDispersion)
                    beta=beta*subsurface::filmGate(b,c,r.tilt,spectralIndex(3u,550.f));
                else for(int i=0;i<NW;++i)
                    beta.v[i]*=subsurface::filmGate(b,c,r.tilt,spectralIndex(3u,w.l[i]));
            }
        }
    }
}
// Bidirectional vertices retain the raw shading normal at the hit.
SG void scatterSpatial(Scatter& v,V& p,SP& beta,const Wavelengths& w,unsigned seed) {
    scatterSpatial(v,p,beta,w,seed,v.bsdf.ns);
}
