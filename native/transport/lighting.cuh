#pragma once
// ---- light selection
SG bool cellHasLights(int cell) { return cell>=0 && params.lightCells[cell*LIGHT_SLOTS].index!=0xffffffffu; }
// Keep a global tail even if the local power proxy rejects a face.
SG float localShare() {
#ifndef SPECTRALGI_PACKET
    if(params.lightPower) return .95f;
#else
    if(!(params.flags&REFERENCE)) return 0.9f;
#endif
    return .5f;
}
SG float emitterChoice(int cell,int index) {
    const float a=cellHasLights(cell)?localShare():0.f;
    return (a>0.f?a*localEmitterProbability(cell,index):0.f)+(1.f-a)*globalEmitterProbability(index);
}
#include "light_choice.cuh"
SG LightPick lightStrategies() {
    LightPick s{0,0,0,0.f,0.f,0.f};
    const KeyLight k=keyLight();
    s.sun=maximum(k.E)>1e-9f && !((params.flags&SUN_ONLY) && !k.sun);
    s.emitters=params.emitterCount>0 && !(params.flags&SUN_ONLY);
    s.env=envTotal()>0.f && !(params.flags&SUN_ONLY);
    const float n=float(s.sun+s.emitters+s.env);
    if(n>0.f) { s.pSun=s.sun/n; s.pEmitters=s.emitters/n; s.pEnv=s.env/n; }
    if(n>1.f && graphics::active(params.shaders,graphics::LightMix)) {
        graphics::Inputs in{};
        in.value=vec(s.pSun,s.pEnv,s.pEmitters);
        const V weight=graphics::bound(graphics::evaluate(params.shaders,graphics::LightMix,in),0.f,1.e4f)
                       *vec(float(s.sun),float(s.env),float(s.emitters));
        const float sum=weight.x+weight.y+weight.z;
        // Retain support for each present source. The camera walk, light
        // tracing, MIS and emission densities use this same distribution.
        if(sum>1.e-12f) {
            const V p=in.value*.03f+weight*(.97f/sum);
            s.pSun=p.x; s.pEnv=p.y; s.pEmitters=p.z;
        }
    }
    return s;
}

#include "lamp_sampling.cuh"

// Offline rays reach across the whole snapshot (the real-time FAR_RAY = 320 would cut off light paths from the
// infinite-light disc and distant geometry); RAY_INFINITE marks connections to the sun / sky.
constexpr float RAY_INFINITE=1e20f;
// (Medium vertices of the atmosphere can lie outside the scene's bounding sphere, so offline rays are unbounded.)
SG float offlineFar() { return 1e19f; }
// The light and camera passes must agree before either relinquishes the straight-through
// caustic. A missing photon in this iteration is a zero estimate, never a fallback to PT.
SG bool cameraWaterBeam() {
    return OFF.ptCaustics && OFF.mediumHead && OFF.volumes && kind(cameraMediumOf())==3 &&
           !(OFF.ptcOff&(1|8|16));
}

// Medium around a point from the geometry alone (older snapshots without the medium outside each emitter face,
// keyframed cinema cameras): six rays along the axes; the first dielectric face each one meets decides (seen from
// behind: inside that block's medium; from the front: the medium beyond a shared face, or air). Opaque faces, films
// and cutouts are stepped through, so the lamp itself or a pool wall does not hide the water around the point. The
// majority of the rays that decided wins, ties go to the upward ray. Rays that leave the world do not vote.
constexpr unsigned EMITTER_MEDIUM_UNKNOWN=0xffffffffu;
template<class T> SG unsigned mediumAt(const T& tracer,V p) {
    unsigned vote[6]; int n=0, upIndex=-1;
    for(int r=0;r<6;++r) {
        const V d=vec(r==2?1.f:r==3?-1.f:0.f,r==0?1.f:r==1?-1.f:0.f,r==4?1.f:r==5?-1.f:0.f);
        V o=p;
        for(int k=0;k<32;++k) {
            const Hit h=tracer.probe(o,d,offlineFar());
            if(h.t<0.f) break;
            const Surface s=unpack<SurfaceRead::Boundary>(h,o,d);
            if(dielectric(s.material)) {
                unsigned own=kind(s.material)==1 || kind(s.material)==6?kind(s.material):s.material;
                unsigned m=dot3(d,s.ng)>0.f?own:(s.contact?s.contact:0u);
                if(kind(m)==1 || kind(m)==6) m=kind(m);
                if(r==0) upIndex=n;
                vote[n++]=m;
                break;
            }
            o=stepAlong(s.point,s.ng,d);
        }
    }
    if(n==0) return 0u;
    int best=-1, bestCount=0;
    for(int i=0;i<n;++i) {
        int c=0;
        for(int j=0;j<n;++j) c+=sameMedium(vote[i],vote[j])?1:0;
        if(c>bestCount || (c==bestCount && i==upIndex)) { best=i; bestCount=c; }
    }
    // Classify the continuous liquid first. Only a query point in
    // the dry volume is in air. Glass and ice retain their identity.
    if(kind(vote[best])==3 && params.dryVolumes.excludes(p.x,p.y,p.z,255u)) return 0;
    return vote[best];
}

SG SP filterSpectrum(const Surface& s,V d,const Wavelengths& w) {
    const float straight=1.f-filmInterface(d,s.ng).fresnel;
    return albedoSpectrum(OFF.rgbTable,s.albedo,w)*(straight*(1.f-s.coverage));
}

// Beer transmittance shared by next-event estimation and direct
// camera visibility. Both see the same fog limits and airborne spray.
SG SP segmentTransmittance(SP beta,unsigned medium,V o,V d,float tEnd,bool escaped,const Wavelengths& w) {
    float a,b;
    mediumSpan(medium,o,d,tEnd,escaped,a,b);
    const MediumSpec m=mediumSpectral(medium,w);
    beta=beta*spExp((m.sigmaA+m.sigmaS)*(-(b-a)));
    if(!medium && (fogActive() || mistActive()))
        beta=beta*expf(-fogDepth(o,d,0.f,tEnd));
    else if(kind(medium)==3 && bubblesActive())
        beta=beta*expf(-mist::depth(params.waves.bubbles,o,d,b));
    return beta;
}

// Transmittance of a shadow segment (light sampling): media along the way, thin films pass, dielectrics
// stop it (their light belongs to BSDF paths).
template<class T>
SG SP shadowSpectral(const T& tracer,V o,V d,float limit,Media media,const Wavelengths& w,unsigned& seed,bool look=false,float* eyeDistance=nullptr) {
    SP Tr=sp(1.f);
    const bool finite=limit<RAY_INFINITE;
    const V end=o+d*limit;                 // fixed end point: film offsets must not push it onto the light
    for(int i=0;;++i) {
        // no crossing cap: long chains of films end by compensated roulette (unbiased)
        if(i>=64) { if(random01(seed)>=.9f) return sp(0.f); Tr=Tr*(1.f/.9f); }
        Hit h=tracer.closest(o,d,limit,look);
        const bool escaped=h.t<0.f;
        // Only a thin colour filter can continue a straight shadow ray.
        // Extinction on a blocked segment would have no effect.
        if(!escaped && !thinFilm(materialOf(h))) return sp(0.f);
        const float tEnd=escaped?(finite?limit:1e30f):h.t;
        Tr=segmentTransmittance(Tr,media.current,o,d,tEnd,escaped && !finite,w);
        if(escaped) return Tr;
        // A reverse connection visits the filter nearest the eye last.
        // Report its distance before the numerical origin offset.
        if(eyeDistance) *eyeDistance=limit-h.t;
        Surface s=unpack<SurfaceRead::Filter>(h,o,d);
        // thin film: colour filter and the transmitted Fresnel share
        Tr=Tr*filterSpectrum(s,d,w);
        if(spMax(Tr)<=0.f) return Tr;
        o=stepAlong(s.point,s.ng,d);
        if(finite) { const V rem=end-o; if(dot3(rem,d)<=0.f) return Tr; limit=sqrtf(dot3(rem,rem)); }
        else limit-=h.t;
        if(limit<=0.f) return Tr;
    }
}

// The camera's equiangular lamp strategy: the hull [a, b] of its scattering spans, the
// probability q it runs with, and the light cell its lamp choice uses (that of the hull's midpoint).
struct EquiSeg { V o, d; float a, b, q; int cell; };

// Equiangular lamp sampling along the CAMERA segment (Kulla & Fajardo 2012), before the path loop. In a scattering
// medium a lamp's single scattering is concentrated near the lamp, while free flight puts its vertices anywhere along
// the ray (in a 12-block fogged room only a quarter of the camera rays scatter at all, uniformly in depth): a lamp
// point y is chosen as light sampling does, then a point x on the camera ray with density ~ 1 / |x - y|^2, and the
// in-scattering at x is estimated with one shadow ray. Three strategies produce such (x, y): free flight + light
// sampling (P1), this one (P2), free flight + phase sampling hitting the lamp (P3); power heuristic over the three,
// per component (homogeneous medium, height fog, mist or bubbles). Only the camera segment: per segment
// everywhere it doubled the path tracer's cost per sample (a third ray per segment, and the loop's register pressure
// slowed every scene by 21%) for a 13% lower error in a fogged cellar. Used where lamps can dominate the medium's
// light in water, height fog, local mist or night haze. The segment stores the hull, q and lamp-choice cell.
template<class T>
SG V equiCamera(const T& tracer,V o,V d,Media media,const MediumSpec& ms,const Wavelengths& w,
                const LightPick& lights,int nl,const KeyLight& key,const Hit& h0,unsigned& seed,EquiSeg& seg) {
    V out=gray(0.f);
    seg=EquiSeg{o,d,0.f,0.f,0.f,-1};
    if(!OFF.equiangular || !lights.emitters || !OFF.volumes) return out;
    const bool water=kind(media.current)==3;
    float lo=0.f,hi=0.f;
    const bool drops=!media.current && mistActive() &&
        mist::span(params.waves.mist,o,d,h0.t>=0.f?h0.t:offlineFar(),lo,hi);
    const bool entrained=water && bubblesActive() &&
        mist::span(params.waves.bubbles,o,d,h0.t>=0.f?h0.t:openWaterEnd(o,d),lo,hi);
    if(!water && (media.current || !(drops || fogActive() || (!key.sun && hazeActive())))) return out;
#ifndef SPECTRALGI_PACKET
    // Avoid an extra lamp-distance sample in sunlit water or spray
    // when the pilot sees little local light. Sample the pilot in the
    // droplets themselves. The camera can be several cells away.
    // Both ordinary strategies retain support and see seg.q == 0.
    const bool local=drops && lights.sun && !fogActive();
    if(key.sun && (water || local) && OFF.equiangular>=2) {
        const int cell=params.lightPower?lightCellOf(local?o+d*(.5f*(lo+hi)):o):-1;
        if(cell>=0) {
            // Eight probes, plus a small allowance for shadow edges.
            const LightPower p=params.lightPower[cell];
            if(p.lamps+.02f*p.potential<.01f*LIGHT_PROBE_SAMPLES*luminance(key.E)) return out;
        } else if(local) return out;
    }
#endif
    const bool hit=h0.t>=0.f;
    {
        float a=1e30f, b=-1e30f, t0, t1;
        if(spMax(ms.sigmaS)>0.f) { mediumSpan(media.current,o,d,hit?h0.t:1e30f,!hit,t0,t1); if(t1>t0) { a=t0; b=t1; } }
        if(!media.current && fogSpan(o,d,hit?h0.t:1e30f,t0,t1)) { a=fminf(a,t0); b=fmaxf(b,t1); }
        if(drops || entrained) { a=fminf(a,lo); b=fmaxf(b,hi); }
        if(!(b>a)) return out;
        seg.a=a; seg.b=b; seg.q=1.f; seg.cell=lightCellOf(o+d*(.5f*(a+b)));
    }
    const SP beta0=sp(1.f);
    const auto picked=lamps::along(o,d,seg.a,seg.b,seg.cell,
                                 !media.current && fogActive()?OFF.fogAnisotropy:drops?mist::anisotropy:ms.g,lights,seed);
    if(picked.index>=0) {
        const int index=picked.index;
        const Emitter& e=params.emitters[index];
        const V y=picked.target,ny=picked.normal;
        const float t=picked.t,pe=picked.pe;
        const V x=onSegment(o,d,t);
        V wi=y-x; const float d2=dot3(wi,wi), dist=sqrtf(d2);
        wi=wi*(1.f/fmaxf(dist,1e-12f));
        const float cosL=-dot3(ny,wi), area=fmaxf(e.corner.w,1e-12f);
        const float pa2=seg.q*picked.probability/area;
        if(pe>0.f && cosL>0.f && dist>1e-5f && pa2>0.f) {
            const auto pd=flightPdf(ms,media.current,o,d,hit,h0.t,beta0,w,t);
            if(pd.medium>0.f || pd.rhoLayer>0.f || pd.rhoLocal>0.f) {
                const float toArea=cosL/d2;                         // solid angle at x -> lamp area
                const float P2=pe*pa2/toArea;                       // (t, solid angle) measure
                const int cellX=lightCellOf(x);
                const float lamp=vertexLights(lights,cellX).pEmitters;
                const float P1l=nl*lamp*emitterChoice(cellX,index)/area/toArea;
                const float splitX=(0<OFF.splitDepth)?float(max(1,OFF.bsdfSplits)):1.f;
                Scatter vx; vx.medium=true; vx.wo=-d; vx.cell=guideFind(x);
                SP sum=sp(0.f);
                if(pd.medium>0.f) {
                    applyPhase(vx,ms);
                    const SpecEval phase=evalPhase(vx,d,wi,w);
                    const float w2=misWeight3(P2,pd.medium*P1l,pd.medium*splitX*guideMix(phase.pdf,vx,wi,true));
                    sum=sum+ms.sigmaS*(phase.value*w2);
                }
                auto grey=[&](float density,float flight,bool compact) {
                    if(!(density>0.f)) return;
                    applyPhase(vx,ms,!compact,compact,media.current);
                    const SpecEval ph=evalPhase(vx,d,wi,w);
                    const float w2=misWeight3(P2,flight*P1l,flight*splitX*guideMix(ph.pdf,vx,wi,true));
                    sum=sum+ph.value*(density*w2);
                };
                grey(pd.rhoLayer,pd.layer,false);
                grey(pd.rhoLocal,pd.local,true);
                if(spMax(sum)>0.f) {
                    // transmittance along the segment up to x (exact: absorption + scattering of the medium in
                    // its span, the fog's optical depth), then to the lamp (shadow ray, as light sampling)
                    float ma,mb; mediumSpan(media.current,o,d,hit?h0.t:1e30f,!hit,ma,mb);
                    const float span=fmaxf(0.f,fminf(t,mb)-ma);
                    const SP Tx=spExp((ms.sigmaA+ms.sigmaS)*(-span))*pd.greyT;
                    const V segment=offsetPoint(y,ny,-wi)-x;
                    const float limit=sqrtf(dot3(segment,segment));
                    if(limit>1e-6f) {
                        const SP Tr=shadowSpectral(tracer,x,segment*(1.f/limit),limit,media,w,seed);
                        if(!spZero(Tr)) {
                            const SP L=sourceSpectrum(emitterRadiance(e,picked.coord),w,wi,LampSource,{y,ny});
                            // The camera walk integrates the additive foreground
                            // once. This alternative first collision needs only
                            // the same wavelength-dependent attenuation.
                            const auto front=atmosphere::foreground(d,t,w,false);
                            out=out+filmRgb(front.through*Tx*sum*L*Tr*(picked.correction/P2),w);
                        }
                    }
                }
            }
        }
    }
    return out;
}
