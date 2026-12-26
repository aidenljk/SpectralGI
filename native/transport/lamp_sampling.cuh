#pragma once
// Two estimators share a light choice. The camera can select a volume
// vertex and a light point jointly. A regular scattering vertex already
// has a position. In either case only the winner traces a shadow ray.
namespace lamps {
struct Draw {
    int index;
    V target,normal;
    EmitterCoord coord;
    float probability;
    float t,pe,correction;
};

template<bool Rotated=false> SG Draw point(int cell,unsigned word,unsigned& seed) {
    const float share=cellHasLights(cell)?localShare():0.f;
    const bool local=share>0.f && random01(seed)<share;
    // A common cyclic shift covers every stratum. The local cut
    // uses its leading 24 bits. The global CDF uses all 32.
    if constexpr (!Rotated) word=randomWord(seed);
    Draw a{};
    a.correction=1.f;
    if(local) {
        float pdf;
        const LightSlot* slots=params.lightCells+cell*LIGHT_SLOTS;
        a.index=sampleLocalLight(slots,float(word>>8)*(1.f/16777216.f),seed,pdf);
        if(a.index<0) return a;
        a.probability=share*pdf+(1.f-share)*globalEmitterProbability(a.index);
    } else {
        a.index=globalEmitter(word);
        a.probability=emitterChoice(cell,a.index);
    }
    const float x=random01(seed),y=random01(seed),z=random01(seed);
    a.coord=emitterPoint(params.emitters[a.index],x,y,z,a.target,a.normal);
    return a;
}

SG void distance(Draw& a,V o,V d,float lo,float hi,unsigned& seed) {
    const Equi eq=equiSetup(o,d,a.target,lo,hi);
    a.t=clampf(equiSample(eq,random01(seed)),lo,hi);
    a.pe=equiPdf(eq,a.t);
}

#ifndef SPECTRALGI_PACKET
// The score approximates the projected incident flux, using lamp
// power per face. It does not replace the actual emission texture,
// phase function, scattering evaluation or spectral MIS probabilities.
template<bool Beam,int Count>
SG_OPTICAL Draw choose(V p,V axis,int cell,bool volume,float g,float lo,float hi,unsigned& seed) {
    constexpr float floor=.0625f;
    static_assert(Count>=2 && !(Count&(Count-1)),"strata divide the draw grid");
    auto r=resampling::begin(Count,floor,seed);
    const unsigned shift=randomWord(seed);
    Draw winner{};
    #pragma unroll 1
    for(int i=0;i<Count;++i) {
        constexpr unsigned stride=unsigned((1ull<<32)/Count);
        Draw a=point<true>(cell,shift+unsigned(i)*stride,seed);
        V x=p;
        if constexpr(Beam) {
            distance(a,p,axis,lo,hi,seed);
            x=p+axis*a.t;
        }
        const V delta=a.target-x;
        const float d2=dot3(delta,delta);
        float score=0.f;
        if(a.index>=0 && d2>1.e-10f && (!Beam || a.pe>0.f)) {
            const V wi=delta*rsqrtf(d2);
            const float source=fmaxf(0.f,-dot3(wi,a.normal));
            const float c=dot3(axis,wi);
            // Preserve a small ranking weight on the opposite side
            // of a thin transmissive surface. The independent uniform
            // branch also protects directions with zero score.
            const float response=volume?henyeyGreenstein(c,g):fmaxf(c,-.08f*c);
            const float mass=a.probability*(Beam?a.pe:1.f);
            score=params.emitters[a.index].info.w*source*response/fmaxf(d2*mass,1.e-14f);
        }
        if(resampling::accept(r,score,i,random01(seed))) winner=a;
    }
    winner.correction=resampling::correction(r,Count,floor);
    return winner;
}
#endif

SG Draw along(V o,V d,float lo,float hi,int cell,float g,const LightPick& lights,unsigned& seed) {
#ifndef SPECTRALGI_PACKET
    if(params.lightPower && vertexLights(lights,cell).pEmitters>.30f)
        return choose<true,8>(o,d,cell,true,g,lo,hi,seed);
#endif
    Draw a=point(cell,0u,seed);
    distance(a,o,d,lo,hi,seed);
    return a;
}
SG Draw atVertex(V p,V normal,const Scatter& v,int cell,bool multiple,unsigned& seed) {
#ifndef SPECTRALGI_PACKET
    if(params.lightPower && multiple) {
        const float g=v.medium?(v.aquatic?.83f:v.g):0.f;
        return choose<false,8>(p,v.medium?-v.wo:normal,cell,v.medium,g,0.f,0.f,seed);
    }
#endif
    return point(cell,0u,seed);
}
} // namespace lamps
