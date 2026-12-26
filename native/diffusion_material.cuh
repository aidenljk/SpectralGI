#pragma once
#include "slab.cuh"

namespace diffusion {
// The amplitude for authored maps belongs to the spatial lobe on solid
// surfaces. On real cutouts the same channel retains thin transmission.
SG unsigned char mask(const Surface& s) {
    if(s.metal) return 0;
    const unsigned id=(s.material>>8)&255u;
    if(id!=Authored && (id<FirstCustom || !(id&1u))) return 255;
    return static_cast<unsigned char>(sat(2.f*s.layer.transmission())*255.f+.5f);
}
SG void prepare(Scatter& v,const Surface& s) {
    v.diffusionFace=0;
    if(kind(s.material)!=MATERIAL || dot3(v.wo,s.ng)<=0.f || params.camera[C_DIFFUSION]<=-1.f) return;
    v.diffusionMask=mask(s);
    if(v.diffusionMask) v.diffusionFace=find(params.diffusion,s.instance,s.quad);
}

// Invert the quad chart and pack the barycentrics exactly as trace() does.
// Both ends read the same albedo, material AO, pack edits and wetting model.
SG Surface at(const Face& f,V p) {
    const Quad& q=params.sections[f.instance][f.quad];
    const V a=position(q.v[0]),b=position(q.v[1])-a,c=position(q.v[3])-a;
    const V delta=position(q.v[2])-a;
    const V rel=(p-read3(f.low))+vec(fminf(delta.x,0.f),fminf(delta.y,0.f),fminf(delta.z,0.f));
    const float u=sat(dot3(rel,b)/dot3(b,b)), v=sat(dot3(rel,c)/dot3(c,c));
    const unsigned tri=v>u;
    const float y=tri?u:u-v,z=tri?v-u:v;
    const unsigned uv=unsigned(y*65535.f+.5f)|(unsigned(z*65535.f+.5f)<<16);
    return unpack<SurfaceRead::Diffusion>({0.f,2*f.quad+tri,f.instance,uv},p,gray(0.f));
}

// Before the angular sample, transport holds the weight shared by all
// connections. At a coupled exit the entry contribution also belongs to
// this weight. Keep just the parameters needed for its wavelength lookup.
struct Boundary {
    V f0;
    float alpha;
};
struct Flight {
    Slab slab;
    V scales;
    float distance, invPdf;
    bool transmitted;
};
struct Result : Flight {
    float gain=1.f;
    Boundary entry{};
    float cosine=0.f;
    subsurface::Tilt tilt{};
};

struct Displacement {
    Flight flight;
    V point, wo, ng, ns, color;
    Boundary exit;
    float amount,direction;
    unsigned char pigment,tag,coat;
};

// Draw one normalized displacement, shared by the wavelength packet. Use
// min(mask(x),mask(y)) so the spatial lobe is symmetric even at a sharp
// texture boundary. A rejected displacement deposits the scattered energy
// locally, including its wavelength correction.
SG_OPTICAL Displacement sample(unsigned id,unsigned source,V p,V wo,V pigment,bool coupled,unsigned seed) {
    const Atlas& atlas=params.diffusion;
    const Model m=model(atlas.faces[id-1].profile);
    const float t=random01(seed)*255.f;
    const float amount=m.strength*sat(1.f+params.camera[C_DIFFUSION]);
    const float scale=coupled?subsurface::Travel*amount:amount;
    Displacement d{};
    d.amount=sat(amount*(float(source)*(1.f/255.f)));
    Flight& r=d.flight;
    if(t>=scale*source) return d;
    float sp,cp;
    sincosf(2.f*PI*random01(seed),&sp,&cp);
    r.scales=m.scale;
    const float xi=random01(seed);
    const float row=atlas.faces[id-1].radiusRow;
    if(row) {
        // One broadband proposal for all lanes. Positive throughout the
        // truncated disk. response() evaluates the actual wavelength.
        const RadiusFit fit=radiusFit(row,540.f);
        r.distance=iceRadius(xi,fit);
        r.invPdf=1.f/iceDistribution(r.distance,fit).pdf;
    } else {
        r.distance=radius(xi,m.scale);
        r.invPdf=1.f/mixture(r.distance,m.scale);
    }
    End end=walk(atlas,id,p,wo,cp,sp,r.distance);
    const float xiSide=random01(seed);
    auto family=iceDirection::Legacy;
    if(row && coupled)
        family=random01(seed)<.25f?iceDirection::Broad:iceDirection::Forward;
    r.slab=splitSlab(atlas,id,end,r.distance,xiSide,r.invPdf,family);
    const Face& exit=atlas.faces[end.face-1];
    const Surface s=at(exit,end.p);
    const bool local=t>=scale*mask(s);
    if(family!=iceDirection::Legacy) {
        const int axis=(local?atlas.faces[id-1].normal:exit.normal)/2;
        const V tangent=local?basis(axis,cp,sp,0.f):end.tangent;
        d.direction=iceDirection::encode(axis,tangent,iceDirection::memory(row,r.distance,family),local);
    }
    if(local) return d;
    r.transmitted=true;
    d.pigment=s.pigment; d.tag=s.tag; d.coat=s.coat;
    d.exit={s.f0,s.alpha};
    d.point=end.p; d.wo=end.wo; d.ng=normal(exit); d.ns=s.ns;
    const V k=s.albedo*pigment;
    d.color=vec(sqrtf(sat(k.x)),sqrtf(sat(k.y)),sqrtf(sat(k.z)));
    return d;
}

SG Result apply(Scatter& v,V& p,unsigned seed,V sourceNs) {
    const Bsdf& b=v.bsdf;
    const auto d=sample(v.diffusionFace,v.diffusionMask,p,v.wo,b.diffuse,b.granular,seed);
    v.diffusionFace=0;
    Result r{d.flight};
    if(!r.invPdf) {
        // The local proposal carries *all* the reflection, even at unit
        // subsurface strength. Its pigment contributes only the remainder.
        if(b.granular && d.amount>0.f) {
            r.gain=subsurface::local(v.bsdf,d.amount);
            v.bsdf.pSpec=specularProbability(b,sat(dot3(b.ns,v.wo)),v.wo);
        }
        return r;
    }
    if(!r.transmitted && !b.granular) return r;
    Bsdf m{};
    m.diffuse=r.transmitted?d.color:b.diffuse;
    if(!r.transmitted || d.pigment==pigmentId(b)) m.response=pigmentId(b);
    if(!r.transmitted || d.tag==b.tag) m.tag=b.tag;
    m.ng=m.ns=r.transmitted?d.ng:b.ng;
    m.lambertOnly=true;
    if(b.granular) {
        r.gain=1.f/subsurface::Travel;
        r.entry={b.f0,b.alpha};
        r.cosine=sat(dot3(v.wo,b.ng));
        // On mask rejection both crossings use the raw entry normal.
        m.ns=r.transmitted?d.ns:sourceNs;
        m.granular=true;
        m.layer.share=d.direction;
        m.exterior=b.exterior;
        m.f0=r.transmitted?d.exit.f0:b.f0;
        m.alpha=r.transmitted?d.exit.alpha:b.alpha;
        m.coat=(!b.exterior && r.transmitted && d.coat>b.coat)?d.coat:b.coat;
        r.tilt=subsurface::receiver(sourceNs,b.ng,v.wo,r.cosine,b.alpha,m.coat!=0);
    } else m.alpha=1.f;
    if(r.transmitted) {p=d.point; v.wo=d.wo;}
    v.bsdf=m;
    return r;
}
#ifdef SPECTRALGI_REALTIME
SG void scatterRgb(Scatter& v,V& p,V& beta,unsigned& seed,V sourceNs) {
    const Result r=apply(v,p,hash32(seed+=0x9e3779b9u),sourceNs);
    beta=beta*r.gain;
    if(r.invPdf>0.f) {
        beta=beta*vec(response(r.slab,610.f,r.distance,r.scales.x),
                      response(r.slab,550.f,r.distance,r.scales.y),
                      response(r.slab,460.f,r.distance,r.scales.z))*r.invPdf;
        const Bsdf& b=v.bsdf;
        if(b.granular) {
            const float host=b.exterior?indexOf(b.exterior,1):1.f;
            auto incident=[&](float x,float y) {
                return subsurface::entry(x,r.entry.alpha,r.cosine,y,b.alpha,host,r.tilt);
            };
            if(b.coat) beta=beta*subsurface::filmGate(b,r.cosine,r.tilt,indexOf(3u,1));
            const V a=r.entry.f0,f=b.f0;
            const float x=incident(a.x,f.x);
            beta=beta*vec(x,a.x==a.y && f.x==f.y?x:incident(a.y,f.y),
                            a.x==a.z && f.x==f.z?x:incident(a.z,f.z));
        }
    }
}
#endif
} // namespace diffusion
