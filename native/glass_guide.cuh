#pragma once
// The exit of a parallel, smooth dielectric restores the direction in
// air, at every wavelength. It does not restore the position. Sample a
// direction on the disc, then let the ordinary walk discover the path.
// A tilted or rough face can miss it entirely. The BSDF keeps support.
namespace windowSun {
SG V axis(V sun,int image) {
    return vec(image==MirrorX?-sun.x:sun.x,image==MirrorY?-sun.y:sun.y,image==MirrorZ?-sun.z:sun.z);
}
SG_OPTICAL unsigned images(V p,V sun,V ng) {
    const auto& a=params.offline->windows;
    unsigned active=0;
    #pragma unroll
    for(int i=0;i<Count;i++) {
        const V l=axis(sun,i);
        if((a.air&(1u<<i)) && dot3(l,ng)>-.006f &&
           contains(a.image[i],p.x,p.y,p.z,l.x,l.y,l.z)) active|=1u<<i;
    }
    return active;
}
using shore::Pool;
SG SolarGuide inAir(V p,KeyLight key,const Scatter& v,bool distantMist=false) {
    SolarGuide g{};
    if(!params.offline->windows.air &&
       (!params.waves.surface.columns || params.waves.surface.levels==SurfaceGrid::Dry)) return g;
    const V ng=v.medium || v.bsdf.leaf || v.bsdf.layer.transmission()>0.f?gray(0.f):v.bsdf.ng;
    if(params.offline->windows.air) g.images=static_cast<unsigned char>(images(p,key.dir,ng));
    g.flat=key.dir;
    g.broad=key.oneMinusCos;
    if(OFF.waterGuide && ng.y<.97f) shore::add(g,p,ng,distantMist && v.medium,OFF.shoreFootprint);
    if(!g.images) return g;
    g.fraction=g.images&(1u<<Through)?.30f:
               g.images==Pool && v.medium?.255f:
               g.images==Pool && OFF.waterGuide>=4?.16f:.10f;
#ifndef SPECTRALGI_PACKET
    if(distantMist && OFF.waterGuide>=11 && (g.images&Pool))
        g.fraction=fmaxf(g.fraction,v.medium?.255f:.16f);
#endif
    // The full projection pays for long integrations. In reconstructed
    // play it cost more than its benefit after the temporal filter.
#ifdef SPECTRALGI_PACKET
    const bool project=(params.flags&REFERENCE) || OFF.waterGuide>=4;
#else
    constexpr bool project=true;
#endif
    if(project && g.images==Pool && v.medium) {
        const float a=.20f*shore::glint(g.core,g,p);
        g.fraction+=a*(1.f-g.fraction);
        g.glint=static_cast<unsigned char>(256.f*a/g.fraction);
    }
    return g;
}
// Uniform core in q = (1 - cos(theta)) / om and a continuous tail
// proportional to (1 + (q-1)/e)^-2 beyond the rim. The CDF stops at
// q=2/om. Rounding a direction at the rim must not turn its own proposal
// density into zero, especially after a Snell inverse near critical angle.
constexpr float transition=.05f;
SG float massOfCap(float om) {
    const float e=transition;
    return 1.f+e-e*e*om/(2.f-(1.f-e)*om);
}
SG V cap(V d,float om,unsigned& seed) {
    const float u=random01(seed)*massOfCap(om);
    const float q=u<=1.f?u:1.f+transition*(u-1.f)/fmaxf(1.e-9f,1.f+transition-u);
    const float a=fminf(2.f,om*q), r=sqrtf(a*(2.f-a));
    float s,c;
    sincosf(2.f*PI*random01(seed),&s,&c);
    return unit(toWorld(frameOf(d),vec(r*c,r*s,1.f-a)));
}
SG float capWeight(float dist2,float om) {
    const float e=transition*2.f*om;
    const float tail=e/(e+fmaxf(0.f,dist2-2.f*om));
    return tail*tail;
}
// A diffuse contact, e.g. the frame of a sealed window, can live on
// the *inside* of a solid. Sample the directions of the transmitted
// solar disc there. A radiance path still crosses the real boundary.
constexpr unsigned char Inside=128;
// For a one-sided receiver, fold one sign into the illuminated
// hemisphere. A dominant axis is only a proposal. The ordinary
// BSDF still covers all directions, including those on a bevel.
SG unsigned char sideOf(const Scatter& v) {
    if(v.medium || v.bsdf.leaf || v.bsdf.layer.transmission()>0.f) return 0;
    const V n=v.bsdf.ng;
    if(fabsf(n.x)>.999f) return n.x>0.f?1:9;
    if(fabsf(n.y)>.999f) return n.y>0.f?2:10;
    if(fabsf(n.z)>.999f) return n.z>0.f?4:12;
    return 0;
}
SG SolarGuide inSolid(unsigned material,KeyLight key,const Wavelengths& w,int band,const Scatter& v) {
    SolarGuide g{};
    const unsigned type=kind(material);
    if(!params.offline->windows.air || (type!=1 && type!=2 && type!=6)) return g;
    g.images=Inside;
    // For an interior guide the mirrors byte stores an axis bit
    // (X=1, Y=2, Z=4), a negative hemisphere flag (8) and, in
    // bits 4..6, the other axes with potential reflected images.
    const unsigned mask=params.offline->windows.air;
    const int walls=((mask>>MirrorX)&1u) | (((mask>>MirrorY)&1u)<<1) | (((mask>>MirrorZ)&1u)<<2);
    const int side=sideOf(v);
    g.mirrors=static_cast<unsigned char>(side|((walls&~side)<<4));
    g.flat=key.dir;
    g.narrow=spectralIndex(material,laneWavelength(w,band));
    g.broad=key.oneMinusCos;
    // Most paths have already split at a dispersive entry. For the
    // remaining packets cover a wider neighbourhood of the hero.
    if(OFF.dispersion && !band && !singleWavelength(w))
        g.broad+=.00025f;
    g.fraction=.32f;
    return g;
}

SG_OPTICAL V sampleInside(V axis,float om,float n,unsigned& seed) {
    const V s=cap(axis,om,seed);
    const float x=s.x*s.x, y=s.y*s.y, z=s.z*s.z;
    const float u=random01(seed)*(x+y+z);
    const V a=u<x?vec(1,0,0):u<x+y?vec(0,1,0):vec(0,0,1);
    const float c=dot3(s,a);
    const float q=copysignf(sqrtf(fmaxf(0.f,n*n-1.f+c*c)),c);
    return (s+a*(q-c))*(1.f/n);
}
// In a block or pane, internal reflection in an axis-aligned side
// changes one sign of the direction. The number of reflections can be
// unbounded. Their image directions have only eight possible parities.
// Keep half the proposal on the ordinary image and mix the other half
// over all available signs, including the original. Use squared component
// differences to retain precision at the rim of the solar disc.
SG int fold(int side,V wi) {
    if(!(side&7)) return 0;
    const int k=side&7;
    const float z=k==1?wi.x:k==2?wi.y:wi.z;
    return ((side&8)?z>0.f:z<0.f)?k:0;
}
SG V flip(V w,int bits) { return vec(bits&1?-w.x:w.x,bits&2?-w.y:w.y,bits&4?-w.z:w.z); }
SG V unfold(V w,unsigned& seed,int side) {
    const int bits=int(random01(seed)*16.f);
    const V wi=bits<8?w:flip(w,bits&(side>>4));
    return flip(wi,fold(side,wi));
}
SG float imageWeight(V w,V axis,float om,int side) {
    const int k=side&7,mask=side>>4;
    // Folded pairs have identical densities on the chosen side.
    // Sum both preimages. Flipping a sign has unit Jacobian.
    const float share=.5f*((mask&1)?.5f:1.f)*((mask&2)?.5f:1.f)*((mask&4)?.5f:1.f);
    V a=w-axis,b=w+axis;
    a=a*a; b=b*b;
    float weight=0.f;
    #pragma unroll
    for(int j=0;j<8;++j) {
        const float r=(j&1?b.x:a.x)+(j&2?b.y:a.y)+(j&4?b.z:a.z);
        const float p=(j&~(mask|k))?0.f:share;
        weight+=(p+((!j || j==k)?.5f:0.f))*capWeight(r,om);
    }
    return weight;
}
// For exit i the forward map is s_air -> wi, with
// dOmega_i / dOmega_air = |s_i| / (n^2 |wi_i|). Choose an axis
// with probability s_i^2 (the sum is one). One cosine cancels the
// Jacobian and the other de-emphasises grazing transmission, where
// Fresnel tends to one and the representable span collapses. The
// resulting density vanishes continuously at each critical circle.
// Every valid preimage contributes, even when the images overlap.
template<bool folded=false>
SG_OPTICAL float insidePdf(V axis,float om,float n,V wi,int side=0) {
    if(folded && fold(side,wi)) return 0.f;
    const V t=wi*n;
    float sum=0.f;
    #pragma unroll
    for(int i=0;i<3;++i) {
        const V a=i==0?vec(1,0,0):i==1?vec(0,1,0):vec(0,0,1);
        const float c=dot3(t,a);
        const V tangent=t-a*c;
        const float d=1.f-dot3(tangent,tangent);
        if(d<0.f) continue;
        const V external=tangent+a*copysignf(sqrtf(d),c);
        const V diff=external-axis;
        const float weight=folded?imageWeight(external,axis,om,side):capWeight(dot3(diff,diff),om);
        sum+=weight*fabsf(c)*sqrtf(d);
    }
    return n*sum/(2.f*PI*om*massOfCap(om));
}
SG float mass(unsigned mask,int image) {
    return mask&(1u<<image)?(image==Through?8.f:1.f):0.f;
}
SG float poolMass(unsigned mask) {
    return mask&Pool?(OFF.waterGuide==12 && mask!=Pool?5.f:1.5f):0.f;
}
SG float total(unsigned mask) {
    return mass(mask,Through)+mass(mask,MirrorX)+mass(mask,MirrorZ)+mass(mask,MirrorY)+poolMass(mask);
}
SG int imageIndex(unsigned mask,unsigned& seed) {
    const float x=random01(seed)*total(mask);
    const float a=mass(mask,Through);
    const float b=a+mass(mask,MirrorX),c=b+mass(mask,MirrorZ);
    if((mask&Pool) && x>=c+mass(mask,MirrorY)) return Count;
    return x<a?Through:x<b?MirrorX:x<c?MirrorZ:MirrorY;
}
SG bool useMirror(const SolarGuide& g,unsigned& seed) {
    return g.glint && random01(seed)<g.glint*(1.f/256.f);
}
#ifndef SPECTRALGI_PACKET
// Resample candidates from the broad component only. The returned
// correction is one on the projected disk. Both use the full mixture.
SG V resample(const SolarGuide& g,V p,unsigned& seed,float& weight) {
    // A window and the ocean can both project onto a point in haze.
    // Keep the original image probabilities. Only the wide water
    // component is drawn by RIS, so it alone takes that correction.
    weight=1.f;
    if(g.images!=Pool) {
        const int i=imageIndex(g.images,seed);
        if(i!=Count) return cap(axis(g.flat,i),g.broad,seed);
    }
    if(!useMirror(g,seed)) return shore::resample(g,p,seed,weight);
    return -sunlight::sample(g.core,seed);
}
#endif
SG V sample(const SolarGuide& g,unsigned& seed) {
    if(g.images==Inside) {
        const V w=sampleInside(g.flat,g.broad,g.narrow,seed);
        return unfold(w,seed,g.mirrors);
    }
    // Each nonempty image gets its own probability. The transmitted
    // image normally carries most of the incident power.
    const int choice=imageIndex(g.images,seed);
    if(choice==Count) {
        if(g.narrow==g.broad) return cap(axis(g.flat,MirrorY),g.broad,seed);
        if(useMirror(g,seed)) return -sunlight::sample(g.core,seed);
        const float u=random01(seed),v=random01(seed);
        return shore::sample(shore::image(g),u,v);
    }
    return cap(axis(g.flat,choice),g.broad,seed);
}
SG float density(const SolarGuide& g,V wi) {
    if(g.images==Inside) return insidePdf<true>(g.flat,g.broad,g.narrow,wi,g.mirrors);
    // Add every overlapping image. A sum of cap densities is also valid
    // in the limit of a source exactly parallel to a wall.
    float weight=0.f;
    #pragma unroll
    for(int i=0;i<Count;i++) {
        const V d=wi-axis(g.flat,i);
        weight+=mass(g.images,i)*capWeight(dot3(d,d),g.broad);
    }
    weight/=g.broad*massOfCap(g.broad);
    weight/=2.f*PI;
    if(g.images&Pool) {
        const V d=wi-axis(g.flat,MirrorY);
        const float flat=capWeight(dot3(d,d),g.broad)/(2.f*PI*g.broad*massOfCap(g.broad));
        const float wide=g.narrow==g.broad?flat:shore::density(shore::image(g),wi);
        const float r=g.glint*(1.f/256.f);
        weight+=poolMass(g.images)*(g.glint?(1.f-r)*wide+r*sunlight::density(g.core,-wi):wide);
    }
    return weight/total(g.images);
}
} // namespace windowSun
