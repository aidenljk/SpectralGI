#pragma once
#include "optics.cuh"

// Opaque surface BSDF: Ashikhmin-Shirley coupled diffuse (reciprocal: symmetric in the
// incoming and outgoing directions, and its cosine-weighted average of the incoming
// factor is exactly 1) + GGX specular with height-correlated Smith masking, plus an
// optional thin diffuse transmission lobe
// for foliage. Sampling picks one lobe; throughput always uses the full mixture pdf
// (one-sample MIS over lobes), so every lobe combination stays unbiased.
struct Bsdf {
    V diffuse, f0;          // Linear diffuse reflectance and normal-incidence Fresnel.
    V ns, ng;               // Shading and geometric normals, both on the incident side.
    float alpha;            // GGX alpha = roughness^2.
    float translucency;     // Fraction of the diffuse lobe transmitted (thin foliage).
    float pSpec;            // Lobe selection probability for the specular lobe.
    // Foliage texel (scene.cuh leafNormal): ns is the plane of the leaf the texel stands for, not the face it is drawn
    // on, and reflection / transmission are decided by that plane alone (same side of the leaf as wo: reflection,
    // other side: transmission), whichever side of the face the light is on - a leaf block is a volume of leaves.
    // ns is oriented towards wo by flipping (a two-sided leaf: the BSDF does not change with the sign of its normal),
    // never by the fallback to ng. ng stays the face's normal for ray offsets and area densities.
    bool leaf=false;
};
// value = f * |cos| on the shading normal; diffuse = the Lambert part of value.
struct BsdfEval { V value; float pdf; V diffuse; };

SG float pow5(float x) { float x2=x*x; return x2*x2*x; }
SG V schlick(V f0,float c) { return f0+(gray(1.f)-f0)*pow5(1.f-sat(c)); }
SG float ggxD(float nh,float a2) { float d=nh*nh*(a2-1.f)+1.f; return a2/(PI*d*d); }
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
// Visible-normal sampling with spherical caps (Dupuy & Benyoub 2023), isotropic alpha.
SG V sampleVisibleNormal(V wo,float a,float u1,float u2) {
    V vh=unit(vec(a*wo.x,a*wo.y,wo.z));
    float phi=2.f*PI*u1, z=(1.f-u2)*(1.f+vh.z)-vh.z, r=sqrtf(sat(1.f-z*z)), s,c;
    sincosf(phi,&s,&c);
    V h=vec(r*c,r*s,z)+vh;
    return unit(vec(a*h.x,a*h.y,fmaxf(h.z,1e-6f)));
}

SG float coupling(float c) { return 1.f-pow5(1.f-.5f*sat(c)); }
// Diffuse BRDF value (without the cosine): 28/(23 pi) Rd (1-F0) coupling(n.v) coupling(n.l).
SG V diffuseBrdf(const Bsdf& m,float nv,float nl) {
    return m.diffuse*(gray(1.f)-m.f0)*((28.f/(23.f*PI))*coupling(nv)*coupling(nl));
}
// Same lobe integrated over a uniform irradiance (photon map, ambient floor).
SG V diffuseIrradianceBrdf(const Bsdf& m,float nv) {
    return m.diffuse*(gray(1.f)-m.f0)*(coupling(nv)*(1.f-m.translucency)/PI);
}
SG float specularProbability(V diffuse,V f0,float nv) {
    float fs=luminance(schlick(f0,nv)), fd=luminance(diffuse)*(1.f-fs);
    // A lobe loses its proposal only when it is exactly zero (dark leaves still transmit).
    if(fd<=0.f) return 1.f;
    if(fs<=0.f) return 0.f;
    return clampf(fs/(fs+fd),.05f,.95f);
}
SG BsdfEval evalBsdf(const Bsdf& m,V wo,V wi) {
    float nv=dot3(m.ns,wo), nl=dot3(m.ns,wi), gl=dot3(m.ng,wi);
    V value=gray(0.f), diffuse=gray(0.f);
    float pdf=0.f;
    float a2=m.alpha*m.alpha;
    V diffuseWeight=diffuseBrdf(m,nv,fabsf(nl));
    if((gl>0.f || m.leaf) && nl>0.f) {
        V h=unit(wo+wi);
        float nh=sat(dot3(m.ns,h)), vh=sat(dot3(wo,h));
        float D=ggxD(nh,a2);
        diffuse=diffuseWeight*((1.f-m.translucency)*nl);
        value=schlick(m.f0,vh)*(D*smithVis(nl,nv,a2)*nl)+diffuse;
        pdf=m.pSpec*smithG1(nv,a2)*D/(4.f*nv)+(1.f-m.pSpec)*(1.f-m.translucency)*nl*(1.f/PI);
    } else if((gl<0.f || m.leaf) && nl<0.f && m.translucency>0.f) {
        value=diffuse=diffuseWeight*(m.translucency*-nl);
        pdf=(1.f-m.pSpec)*m.translucency*-nl*(1.f/PI);
    }
    // The specular lobe can propose directions that land in the transmission region;
    // its density there still belongs to the mixture.
    if(!((gl>0.f || m.leaf) && nl>0.f) && m.pSpec>0.f) {
        V h=unit(wo+wi);
        float nh=dot3(m.ns,h);
        if(nh>0.f && dot3(wo,h)>0.f) pdf+=m.pSpec*smithG1(nv,a2)*ggxD(nh,a2)/(4.f*nv);
    }
    return {value,pdf,diffuse};
}
// The same BSDF split into scalar factors, so that it can be evaluated per wavelength from reflectance spectra
// (offline renderer): for a channel (or wavelength) with diffuse reflectance d and normal-incidence Fresnel f0,
//   value = spec * (fres + (1 - fres) f0) + diff * d * (1 - f0).
// Each channel of evalBsdf is exactly this with d = diffuse.c, f0 = f0.c, so a material that is passive for every
// d, f0 in [0,1] stays passive per wavelength when d(lambda), f0(lambda) are reflectance spectra in [0,1].
struct BsdfParts { float spec, fres, diff, pdf; };
SG BsdfParts evalBsdfParts(const Bsdf& m,V wo,V wi) {
    float nv=dot3(m.ns,wo), nl=dot3(m.ns,wi), gl=dot3(m.ng,wi);
    BsdfParts r{0.f,0.f,0.f,0.f};
    const float a2=m.alpha*m.alpha;
    const float k=(28.f/(23.f*PI))*coupling(nv)*coupling(fabsf(nl));
    if((gl>0.f || m.leaf) && nl>0.f) {
        V h=unit(wo+wi);
        float nh=sat(dot3(m.ns,h)), vh=sat(dot3(wo,h));
        float D=ggxD(nh,a2);
        r.spec=D*smithVis(nl,nv,a2)*nl; r.fres=pow5(1.f-vh);
        r.diff=k*(1.f-m.translucency)*nl;
        r.pdf=m.pSpec*smithG1(nv,a2)*D/(4.f*nv)+(1.f-m.pSpec)*(1.f-m.translucency)*nl*(1.f/PI);
    } else if((gl<0.f || m.leaf) && nl<0.f && m.translucency>0.f) {
        r.diff=k*m.translucency*-nl;
        r.pdf=(1.f-m.pSpec)*m.translucency*-nl*(1.f/PI);
    }
    if(!((gl>0.f || m.leaf) && nl>0.f) && m.pSpec>0.f) {
        V h=unit(wo+wi);
        float nh=dot3(m.ns,h);
        if(nh>0.f && dot3(wo,h)>0.f) r.pdf+=m.pSpec*smithG1(nv,a2)*ggxD(nh,a2)/(4.f*nv);
    }
    return r;
}
// Returns false when the sampled direction carries no energy.
SG bool sampleBsdf(const Bsdf& m,V wo,unsigned& seed,V& wi) {
    float u=random01(seed),u1=random01(seed),u2=random01(seed);
    if(u<m.pSpec) {
        Frame f=frameOf(m.ns);
        V h=toWorld(f,sampleVisibleNormal(toLocal(f,wo),m.alpha,u1,u2));
        wi=h*(2.f*dot3(wo,h))-wo;
    } else {
        bool through=m.translucency>0.f && (u-m.pSpec)<(1.f-m.pSpec)*m.translucency;
        V n=through?-m.ns:m.ns;
        float r=sqrtf(u1),phi=2.f*PI*u2,s,c;
        sincosf(phi,&s,&c);
        Frame f=frameOf(n);
        wi=toWorld(f,vec(r*c,r*s,sqrtf(fmaxf(0.f,1.f-u1))));
    }
    return dot3(m.ng,wi)!=0.f;
}

// Hardcoded LabPBR metals 230..237 (iron, gold, aluminium, chrome, copper, lead,
// platinum, silver): linear F0 at normal incidence.
SG V labMetal(int id) {
    switch(id) {
        case 230: return vec(.531f,.512f,.496f);
        case 231: return vec(.944f,.776f,.373f);
        case 232: return vec(.912f,.914f,.920f);
        case 233: return vec(.550f,.556f,.554f);
        case 234: return vec(.926f,.721f,.504f);
        case 235: return vec(.632f,.626f,.641f);
        case 236: return vec(.679f,.642f,.588f);
        default:  return vec(.962f,.949f,.922f);
    }
}
