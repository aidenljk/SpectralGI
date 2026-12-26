#pragma once
#include "conductor.cuh"

#include "octahedral.cuh"
#include "ice_direction.cuh"

// One finish fits in a float. Positive fractions transmit, negative
// fractions describe pile, -2-S coats an opaque surface and wood uses
// negative 24-bit integers with a nonzero high byte. Inside a scattering
// chart (-2,-1) stores the unscattered substrate fraction. On its
// diffuse-only exit the same range holds an ice displacement. For frosted leaves
// each LabPBR translucency code reserves a 64-wide interval. Storing the
// square root keeps a thin deposit precise. S <= 36.81 for 8 mm at 40 um.
struct SurfaceLayer {
    float share;
    __host__ __device__ static SurfaceLayer localPigment(float fraction) {
        return {-1.75f+.5f*fraction};
    }
    __host__ __device__ float localFraction() const {
        return share< -1.f && share> -2.f ? 2.f*(share+1.75f) : 1.f;
    }
    __host__ __device__ bool grain() const { return share<=-65536.f; }
    __host__ __device__ bool frosted() const { return share<=-64.f && !grain(); }
    __host__ __device__ float sheen() const { return share< -1.f?0.f:fmaxf(0.f,-share); }
    __host__ __device__ int leafCode() const { return int(-share*(1.f/64.f)); }
    __host__ __device__ float leafShare() const { return leafCode()*(1.f/380.f); }
    __host__ __device__ float snow() const {
        if(share>=-2.f || grain()) return 0.f;
        if(share> -64.f) return -2.f-share;
        const float x=(-share-64.f*leafCode())*.125f;
        return x*x;
    }
    // Proposal only. Both lobes keep support as the snow thickens.
    __host__ __device__ float transmission() const {
        return frosted()?leafShare()/(1.f+snow()):fmaxf(0.f,share);
    }
};
SG SurfaceLayer snowLayer(float S,float t) {
    return {t>0.f?-64.f*int(t*380.f+.5f)-8.f*sqrtf(S):-2.f-S};
}

// Opaque surface BSDF: GGX with rough diffuse (rough_diffuse.cuh), or
// Ashikhmin-Shirley coupled diffuse (reciprocal: symmetric in the
// incoming and outgoing directions, and its cosine-weighted average of the incoming
// factor is exactly 1) + GGX specular with height-correlated Smith masking, plus an
// optional thin diffuse transmission lobe
// for foliage. Sampling picks one lobe; throughput always uses the full mixture pdf
// (one-sample MIS over lobes), so every lobe combination stays unbiased.
struct Bsdf {
    V diffuse, f0;          // Linear diffuse reflectance and normal-incidence Fresnel.
    V ns, ng;               // Shading and geometric normals, both on the incident side.
    float alpha;            // GGX alpha = roughness^2.
    SurfaceLayer layer;
    float pSpec;            // Lobe selection probability for the specular lobe.
    // Foliage texel (scene.cuh leafNormal): ns is the plane of the leaf the texel stands for, not the face it is drawn
    // on, and reflection / transmission are decided by that plane alone (same side of the leaf as wo: reflection,
    // other side: transmission), whichever side of the face the light is on - a leaf block is a volume of leaves.
    // ns is oriented towards wo by flipping (a two-sided leaf: the BSDF does not change with the sign of its normal),
    // never by the fallback to ng. ng stays the face's normal for ray offsets and area densities.
    // Value-initialize Bsdf records. These fields share one byte so
    // an optical boundary needs no extra storage in paths or photon maps.
    unsigned char lambertOnly:1; // diffusion exit or absorbing, emission-only quad
    unsigned char leaf:1;
    unsigned char granular:1;    // rough diffuse under a dielectric interface
    unsigned char reuseBase:1;   // live GI collects only the separable part at x2
    unsigned char exterior:4;   // kind of the incident dielectric (0 air)
    unsigned char coat=0;  // water-film coverage, quantised fraction
    unsigned char response=0; // 1..31 pigments, 32 black emitter, 33 whitewater, 64..223 leaves, 230..237 conductors, 255 albedo F0, 0 generic
    unsigned char tag=0;   // spatial classification shared by all directions and wavelengths
};
static_assert(sizeof(Bsdf)==64,"stored BSDF must fit one cache line");
// A coupled diffusion exit keeps its raw map in ns for interface
// transmission. Its angular measure, guides and proposal stay geometric.
SG V scatterNormal(const Bsdf& m) { return m.lambertOnly && m.granular?m.ng:m.ns; }
constexpr unsigned char BLACK_EMITTER=32, WHITE_WATER=33;
SG unsigned metalId(const Bsdf& m) { return m.response>=230?m.response:0u; }
#include "snow_optics.cuh"
#include "leaf.cuh"
SG unsigned pigmentId(const Bsdf& m) { return m.response<=31 || foliage::profile(m)?m.response&31u:0u; }
#include "immersion.cuh"
constexpr float ALBEDO_CAP=.90f;
#ifdef SG_GRAPHICS
#include "graphics_material.cuh"
#endif
// value = f * |cos| on the shading normal. Diffuse holds the complete
// pigment contribution except at a GI vertex, which routes just its
// separable base through the reservoir and leaves the residual in value.
struct BsdfEval { V value; float pdf; V diffuse; };

SG float pow5(float x) { float x2=x*x; return x2*x2*x; }
SG V schlick(V f0,float c) { return f0+(gray(1.f)-f0)*pow5(1.f-sat(c)); }
SG float ggxD(float nh,float a2) {
    const float d=(1.f-nh)*(1.f+nh)+a2*nh*nh;
    return a2/(PI*d*d);
}
// Smooth metals can have alpha squared near 4e-6. A dot product rounded to 1 then changes the
// specular peak by several percent. Use the cross product for sin^2 in that range.
SG float ggxHalfD(V n,V h,float nh,float a2) {
    if(a2>=.0025f) return ggxD(nh,a2);
    const V v=cross3(n,h);
    const float d=dot3(v,v)+a2*nh*nh;
    return a2/(PI*d*d);
}
SG float visibleReflectionPdf(float nv,float a2,float D) {
    return .5f*D/(nv+sqrtf(a2+(1.f-a2)*nv*nv));
}
SG float smithG1(float c,float a2) { return 2.f*c/(c+sqrtf(a2+(1.f-a2)*c*c)); }
// V = G2 / (4 n.l n.v), height-correlated.
SG float smithVis(float nl,float nv,float a2) {
    return .5f/fmaxf(nl*sqrtf(nv*nv*(1.f-a2)+a2)+nv*sqrtf(nl*nl*(1.f-a2)+a2),1e-9f);
}
struct Frame { V t,b,n; };
SG Frame frameOf(V n) {
    V t=unit(cross3(fabsf(n.y)<.9f?vec(0,1,0):vec(1,0,0),n));
    return {t,cross3(n,t),n};
}
SG V toLocal(const Frame& f,V v) { return vec(dot3(v,f.t),dot3(v,f.b),dot3(v,f.n)); }
SG V toWorld(const Frame& f,V v) { return f.t*v.x+f.b*v.y+f.n*v.z; }
#include "brushed.cuh"
// Visible-normal sampling with spherical caps (Dupuy & Benyoub 2023).
SG V sampleVisibleNormal(V wo,float ax,float ay,float u1,float u2) {
    V vh=unit(vec(ax*wo.x,ay*wo.y,wo.z));
    float phi=2.f*PI*u1, z=(1.f-u2)*(1.f+vh.z)-vh.z, r=sqrtf(sat(1.f-z*z)), s,c;
    sincosf(phi,&s,&c);
    V h=vec(r*c,r*s,z)+vh;
    return unit(vec(ax*h.x,ay*h.y,fmaxf(h.z,1e-6f)));
}
SG V sampleVisibleNormal(V wo,float alpha,float u1,float u2) {
    return sampleVisibleNormal(wo,alpha,alpha,u1,u2);
}

// Thin dielectric coat. Attenuate the substrate on both crossings with a symmetric
// directional term. The coat samples its own visible GGX normals and never changes the
// channel carrying diffuse illumination through the real-time demodulation pass.
constexpr float WATER_R0=.02037f; // base reflectance of water and foam geometry
SG float filmCoverage(const Bsdf& m) { return m.coat*(1.f/255.f); }
SG float filmFresnel(float c) { return boundaryLut::fresnel(sat(c),indexOf(3u,1)); }
SG float filmTransmission(const Bsdf& m,float nv,float nl,float eta) {
    const float t=(1.f-boundaryLut::fresnel(sat(nv),eta))*(1.f-boundaryLut::fresnel(sat(nl),eta));
    return 1.f-filmCoverage(m)*(1.f-t);
}
SG float filmTransmission(const Bsdf& m,float nv,float nl) {
    return filmTransmission(m,nv,nl,indexOf(3u,1));
}
SG float filmAlpha(const Bsdf& m) {
    const float rough=.015f+.21f*(1.f-filmCoverage(m));
    return fminf(.28f,.011f+m.alpha*rough);
}
SG float coatShare(const Bsdf& m) { return filmCoverage(m)*.71f; }
SG float coupling(float c) { return 1.f-pow5(1.f-.5f*sat(c)); }
#include "wood.cuh"
#include "rough_diffuse.cuh"
#include "sheen.cuh"
#include "spatial_boundary.cuh"
// Diffuse lobe integrated over a uniform irradiance (ambient floor).
SG V baseIrradianceBrdf(const Bsdf& m,float nv) {
    if(m.lambertOnly) {
        const V d=m.granular?m.diffuse*subsurface::exitRgb(m,-1.f):m.diffuse;
        return d*((m.coat?filmTransmission(m,nv,.65f):1.f)/PI);
    }
    if(m.granular) {
        const float host=m.exterior?indexOf(m.exterior,1):1.f;
        auto integrated=[&](float f,float color) {
            return substrate::evaluate(f,host,m.alpha,nv,-1.f,0.f,0.f).diffuse(color);
        };
        return vec(integrated(m.f0.x,m.diffuse.x),integrated(m.f0.y,m.diffuse.y),integrated(m.f0.z,m.diffuse.z))*m.layer.localFraction()*
               ((m.coat?filmTransmission(m,nv,.65f):1.f)/PI);
    }
    if(m.exterior) return immersion::diffuse(m,nv,-1.f)*(1.f-m.layer.transmission());
    return foliage::rgb(m,1.f)*(gray(1.f)-m.f0)*(coupling(nv)*(1.f-m.layer.transmission())*(m.coat?filmTransmission(m,nv,.65f):1.f)/PI);
}
SG V diffuseIrradianceBrdf(const Bsdf& m,float nv) {
    const V base=baseIrradianceBrdf(m,nv);
    return m.layer.sheen()>0.f?mix3(base,sheen::undercoat(m,sat(nv)),m.layer.sheen()):base;
}
SG float specularProbability(V diffuse,V f0,float nv) {
    float fs=luminance(schlick(f0,nv)), fd=luminance(diffuse)*(1.f-fs);
    // A lobe loses its proposal only when it is exactly zero (dark leaves still transmit).
    if(fd<=0.f) return 1.f;
    if(fs<=0.f) return 0.f;
    return clampf(fs/(fs+fd),.05f,.95f);
}
SG float specularProbability(const Bsdf& m,float nv,V wo={}) {
    if(m.lambertOnly) return 0.f;
    // A rough conductor also has a broad, multiple-scattering reflection. Sample that part by cosine.
    const V pigment=m.granular?m.diffuse*m.layer.localFraction():m.diffuse;
    float base=specularProbability(pigment,m.f0,nv);
    if(m.exterior && !metalId(m)) {
        // Proposal only. Keep both lobes in support even at a hero-lane
        // index match or TIR. Rough facets and other wavelengths differ.
        const float eta=boundaryLut::relative(luminance(m.f0),indexOf(m.exterior,1));
        const float fs=boundaryLut::fresnel(sat(nv),eta),d=luminance(pigment);
        base=d>0.f?clampf(fs/(fs+d*(1.f-fs)),.04f,.96f):1.f;
    }
    float p=metalId(m)?1.f-.65f*m.alpha*m.alpha:
                  m.coat?base+(1.f-base)*filmCoverage(m)*(.21f+.63f*filmFresnel(nv)):base;
    if(m.layer.sheen()>0.f) {
        const float q=sheen::proposal(sheen::width(m.alpha),sat(nv),luminance(m.diffuse));
        p+=m.layer.sheen()*(q+(1.f-q)*coatShare(m)-p);
    }
#ifdef SG_GRAPHICS
    const auto axes=brushed::axes(m);
    if(axes.x>0.f) p=brushed::proposal(axes,wo);
    return graphics::proposal(m,nv,p);
#else
    return p;
#endif
}

// Common geometric factors and proposal density for RGB, spectral, reverse and reconnected paths.
// The specular proposal can land on the transmitted side of thin foliage and still contributes to the pdf.
struct BsdfParts {
    float spec;
    union { float fres,tangent; };  // Schlick factor, or the diffuse azimuthal numerator
    // Base lobes are uncoated. film is coverage times the visible
    // GGX factor. Evaluate the interface after the substrate mixture.
    float diff, pdf, vh, nv, nl, film;
    union { MultiScatter brushed; float pileD; wood::Cone grain; subsurface::Tilt tilt; }; // mutually exclusive surface lobes
};
SG float filmAtSurface(const Bsdf& m,const BsdfParts& p,float eta) {
    const float l=fabsf(p.nl),t=filmTransmission(m,p.nv,l,eta);
    return m.lambertOnly && m.granular?t*subsurface::filmGate(m,l,p.tilt,eta):t;
}
SG wood::Cone grainCone(const Bsdf& m,const BsdfParts& p) {
    return m.layer.grain() && p.diff>0.f?p.grain:wood::Cone{};
}
SG MultiScatter conductorReturn(const Bsdf& m,const BsdfParts& p) {
    return p.brushed.meanLoss>0.f?p.brushed:multipleScattering(m.alpha,p.nv,p.nl);
}
SG BsdfParts evalBsdfParts(const Bsdf& m,V wo,V wi) {
    const V n=scatterNormal(m);
    const float nv=sat(dot3(n,wo)), nl=dot3(n,wi), gl=dot3(m.ng,wi);
    const float a2=m.alpha*m.alpha;
    BsdfParts r{};
    r.nv=nv; r.nl=nl;
    if(m.granular) r.tangent=dot3(wo,wi)-nv*nl;
    if(m.lambertOnly) {
        r.diff=r.pdf=gl>0.f?fmaxf(nl,0.f)*(1.f/PI):0.f;
        if(m.granular) r.tilt=subsurface::receiver(m.ns,m.ng,wi,sat(gl),m.alpha,m.coat!=0);
        if(m.granular && m.layer.share< -1.f)
            r.diff*=iceDirection::factor(m.layer.share,m.ng,wo,wi,r.tangent);
        r.vh=sqrtf(sat(.5f+.5f*dot3(wo,wi)));
        return r;
    }
    const bool reflect=(gl>0.f || m.leaf) && nl>0.f;
    const bool transmit=(gl<0.f || m.leaf) && nl<0.f && m.layer.transmission()>0.f;
    if(reflect || transmit) {
        const float weight=reflect?(1.f-m.layer.transmission())*nl:-m.layer.transmission()*nl;
        // Immersed surfaces apply their directional coupling per wavelength.
        r.diff=(m.exterior || m.granular)?weight/PI:(28.f/(23.f*PI))*coupling(nv)*coupling(fabsf(nl))*weight;
        r.pdf=(1.f-m.pSpec)*weight*(1.f/PI);
        if(m.granular && m.layer.grain())
            r.grain=wood::evaluate(m,wo,wi,r.pdf);
    }
    if(m.granular) r.diff*=m.layer.localFraction();
    if(reflect || m.pSpec>0.f) {
        const V h=unit(wo+wi);
        const float nh=dot3(m.ns,h), vh=dot3(wo,h);
        if(nh>0.f && vh>0.f) {
            const auto axes=brushed::axes(m);
            if(axes.x>0.f) {
                const V v=toLocal(axes.basis,wo),l=toLocal(axes.basis,wi);
                const float D=brushed::distribution(axes,toLocal(axes.basis,h));
                const float sv=brushed::masking(axes,v);
                r.pdf+=m.pSpec*.5f*D/(nv+sv);
                if(reflect) {
                    r.vh=sat(vh);
                    r.fres=pow5(1.f-r.vh);
                    const float sl=brushed::masking(axes,l);
                    r.spec=.5f*D*nl/fmaxf(nl*sv+nv*sl,1.e-9f);
                    r.brushed=brushed::multiple(axes,v,l);
                }
                return r;
            }
            const float D=ggxHalfD(m.ns,h,sat(nh),a2);
            float pdf=visibleReflectionPdf(nv,a2,D);
            if(m.layer.sheen()>0.f) {
                const float a=sheen::width(m.alpha);
                r.pileD=sheen::quarterD(a,sat(nh));
                pdf+=m.layer.sheen()*(r.pileD/sheen::projected(a,nv)-pdf);
            }
            if(m.coat) {
                const float a=filmAlpha(m),aq=a*a;
                const float layerD=ggxHalfD(m.ns,h,sat(nh),aq);
                pdf+=coatShare(m)*(visibleReflectionPdf(nv,aq,layerD)-pdf);
                if(reflect) r.film=filmCoverage(m)*layerD*smithVis(nl,nv,aq)*nl;
            }
            r.pdf+=m.pSpec*pdf;
            if(reflect) {
                r.vh=sat(vh);
                if(!m.granular) r.fres=pow5(1.f-r.vh);
                r.spec=D*smithVis(nl,nv,a2)*nl;
            }
        }
    }
    return r;
}

SG sheen::Factors pileFactors(const Bsdf& m,const BsdfParts& p,float transmission=1.f) {
    return sheen::factors(m.alpha,p.nv,sat(p.nl),p.pileD,transmission);
}
SG_OPTICAL BsdfEval pileRgb(const Bsdf& m,const BsdfParts& p,BsdfEval bare,V scale) {
    if(p.diff<=0.f && p.spec<=0.f) return bare;
    const auto terms=pileFactors(m,p,m.coat?filmTransmission(m,p.nv,p.nl):1.f);
    const auto x=sheen::response(terms,m.diffuse.x,m.f0.x);
    const auto y=sheen::response(terms,m.diffuse.y,m.f0.y);
    const auto z=sheen::response(terms,m.diffuse.z,m.f0.z);
    const V diffuse=vec(x.diffuse,y.diffuse,z.diffuse);
    const V specular=vec(x.specular,y.specular,z.specular)+gray(p.film);
    const float f=m.layer.sheen();
    return {mix3(bare.value,(diffuse+specular)*scale,f),p.pdf,mix3(bare.diffuse,diffuse*scale,f)};
}
SG BsdfEval evalBsdf(const Bsdf& m,V wo,V wi) {
    BsdfParts p=evalBsdfParts(m,wo,wi);
    if(m.coat) {
        const float t=filmAtSurface(m,p,indexOf(3u,1));
        p.diff*=t;
        p.spec*=t;
        p.film*=filmFresnel(p.vh);
    }
    V scale=gray(1.f);
#ifdef SG_GRAPHICS
    if(params.shaders.mask&graphics::WalkMask&graphics::ScatteringStages)
        scale=graphics::rgbAttenuation(m,p.nv,p.nl,p.vh);
#endif
    if(m.granular) {
        if(p.diff<=0.f && p.spec<=0.f) return {gray(0.f),p.pdf,gray(0.f)};
        const float host=m.exterior?indexOf(m.exterior,1):1.f;
        if(m.lambertOnly) {
            const V value=m.diffuse*subsurface::exitRgb(m,p.nl,p.tilt)*scale*p.diff;
            return {value,p.pdf,value};
        }
        auto layer=[&](float f) {
            return substrate::evaluate(f,host,m.alpha,p.nv,p.nl,p.vh,p.tangent,m.reuseBase,grainCone(m,p));
        };
        const auto x=layer(m.f0.x);
        const auto y=m.f0.y==m.f0.x?x:layer(m.f0.y);
        const auto z=m.f0.z==m.f0.x?x:layer(m.f0.z);
        const V diffuse=vec(x.diffuse(m.diffuse.x),y.diffuse(m.diffuse.y),z.diffuse(m.diffuse.z))*p.diff;
        const V direct=vec(x.F,y.F,z.F)*p.spec+gray(p.film);
        const V base=m.reuseBase?m.diffuse*vec(x.reusable,y.reusable,z.reusable)*p.diff:diffuse;
        const BsdfEval bare{(direct+diffuse)*scale,p.pdf,base*scale};
        return m.layer.sheen()>0.f?pileRgb(m,p,bare,scale):bare;
    }
    if(m.exterior && !metalId(m) && (p.diff>0.f || p.spec>0.f)) {
        const float host=indexOf(m.exterior,1),nl=fabsf(p.nl);
        const auto x=immersion::response(m.f0.x,host,m.alpha,p.nv,nl,p.vh);
        V spec=gray(x.F),d=gray(x.diffuse);
        if(m.f0.x!=m.f0.y || m.f0.x!=m.f0.z) {
            const auto y=immersion::response(m.f0.y,host,m.alpha,p.nv,nl,p.vh);
            const auto z=immersion::response(m.f0.z,host,m.alpha,p.nv,nl,p.vh);
            spec=vec(x.F,y.F,z.F);
            d=vec(x.diffuse,y.diffuse,z.diffuse);
        }
        const V diffuse=foliage::rgb(m,p.nl)*d*p.diff;
        return {(spec*p.spec+diffuse)*scale,p.pdf,diffuse*scale};
    }
    const V diffuse=foliage::rgb(m,p.nl)*(gray(1.f)-m.f0)*p.diff;
    V fresnel=m.f0+(gray(1.f)-m.f0)*p.fres;
    if(metalId(m) && p.spec>0.f) {
        const MultiScatter ms=conductorReturn(m,p);
        V avg;
        if(metalId(m)!=255) {
            const V tint=conductorTint(metalId(m),m.f0);
            fresnel=angularMetal(metalId(m),tint,p.vh,m.exterior);
            avg=tint*rgbEntry(conductorMeanRGB,3*(8*conductorHost(m.exterior)+metalId(m)-230));
        } else if(m.exterior) {
            const float host=indexOf(m.exterior,1);
            const V f=vec(metalInMedium(artisticConstants(m.f0.x),host,p.vh,p.spec,ms,1.f),
                          metalInMedium(artisticConstants(m.f0.y),host,p.vh,p.spec,ms,1.f),
                          metalInMedium(artisticConstants(m.f0.z),host,p.vh,p.spec,ms,1.f));
            return {f*scale,p.pdf,gray(0.f)};
        } else avg=vec(schlickAverage(m.f0.x),schlickAverage(m.f0.y),schlickAverage(m.f0.z));
        const V multi=vec(multiWeight(avg.x,ms.meanLoss),multiWeight(avg.y,ms.meanLoss),
                          multiWeight(avg.z,ms.meanLoss));
        return {(fresnel*p.spec+multi*ms.value)*scale,p.pdf,gray(0.f)};
    }
    const BsdfEval bare{(fresnel*p.spec+diffuse+gray(p.film))*scale,p.pdf,diffuse*scale};
    return m.layer.sheen()>0.f?pileRgb(m,p,bare,scale):bare;
}
// Returns false when the sampled direction carries no energy.
SG bool sampleBsdfAt(const Bsdf& m,V wo,V& wi,float u,float u1,float u2) {
    if(u<m.pSpec) {
        const auto axes=brushed::axes(m);
        const Frame f=axes.x>0.f?axes.basis:frameOf(m.ns);
        const float alpha=m.coat && u<m.pSpec*coatShare(m)?filmAlpha(m):m.alpha;
        const bool fibre=m.layer.sheen()>0.f && u>=m.pSpec*(1.f-(1.f-coatShare(m))*m.layer.sheen());
        const V local=toLocal(f,wo);
        const V half=fibre?sheen::sample(sheen::width(m.alpha),local,u1,u2):
                           sampleVisibleNormal(local,axes.x>0.f?axes.x:alpha,axes.x>0.f?axes.y:alpha,u1,u2);
        const V h=toWorld(f,half);
        wi=h*(2.f*dot3(wo,h))-wo;
    } else if(m.granular && m.layer.grain() && u-m.pSpec<(1.f-m.pSpec)*wood::share(m.layer)) {
        wi=wood::sample(m,wo,u1,u2);
    } else {
        bool through=m.layer.transmission()>0.f && (u-m.pSpec)<(1.f-m.pSpec)*m.layer.transmission();
        V n=through?-m.ns:scatterNormal(m);
        float r=sqrtf(u1),phi=2.f*PI*u2,s,c;
        sincosf(phi,&s,&c);
        Frame f=frameOf(n);
        wi=toWorld(f,vec(r*c,r*s,sqrtf(fmaxf(0.f,1.f-u1))));
    }
    return dot3(m.ng,wi)!=0.f;
}
SG bool sampleBsdf(const Bsdf& m,V wo,unsigned& seed,V& wi) {
    const float u=random01(seed),u1=random01(seed),u2=random01(seed);
    return sampleBsdfAt(m,wo,wi,u,u1,u2);
}
