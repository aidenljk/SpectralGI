#pragma once
// One deterministic refracted connection, balanced against the existing
// full-support continuation. Additional images of the sun (folds), sloped
// triangles and failed inverses stay with the ordinary path tracer.
SG bool waterTop(Hit h,V o,V d) {
    if(h.t<0.f || kind(materialOf(h))!=3) return false;
    const Surface s=unpack(h,o,d);
    return !s.contact && !s.displaced && waterSun::horizontal(s.ng);
}

template<class T>
SG bool mneePlane(const T& tracer,V origin,const KeyLight& key,float n,float& level) {
    if(!key.sun || key.dir.y<.05f) return false;
    const V up=vec(0.f,1.f,0.f);
    const V axis=-solveInterface(-key.dir,up,1.f,n).refracted;
    Hit h=tracer.closest(origin,axis,offlineFar());
    if(waterTop(h,origin,axis)) level=origin.y+axis.y*h.t;
    else {
        h=tracer.closest(origin,up,offlineFar());
        if(!waterTop(h,origin,up)) return false;
        level=origin.y+h.t;
    }
    return level>origin.y;
}

SG float mneeContinuation(const waterSun::Path& path,V toSun,float lambda) {
    waterSun::Root r;
    if(!waterSun::solve(path.origin,toSun,path.level,spectralIndex(3u,lambda),params.camera[C_TIME],params.waves,r)
       || !waterSun::sameRoot(r,path.wx,path.wz)) return 1.f;
    return waterSun::weight(r.jacobian,path.score,false);
}

template<class T>
SG SP mneeSun(const T& tracer,V origin,const Scatter& vertex,const Wavelengths& w,int band,
              const KeyLight& key,unsigned& seed,unsigned waterMedium,float level,
              float scoreScale,bool chooseLane,bool guide) {
    const V toSun=sampleKeyCone(key,seed);
    const int lane=chooseLane?min(NW-1,int(random01(seed)*NW)):max(0,band-1);
    const float n=spectralIndex(3u,w.l[lane]);
    waterSun::Root r;
    if(!waterSun::solve(origin,toSun,level,n,params.camera[C_TIME],params.waves,r)) return sp(0.f);
    if(!vertex.medium && dot3(vertex.bsdf.ng,r.wi)<=0.f) return sp(0.f);
    const SpecEval e=evalScatterSpectral(vertex,r.wi,w);
    if(spMax(e.value)<=0.f) return sp(0.f);
    // The continuation chooses its guide on the incident side of
    // the wall, at the origin used by the manifold inverse as well.
    const SolarGuide solar=guide && OFF.waterGuide?solarAtVertex(origin,key,w,band,vertex):SolarGuide{};
    const float score=scoreScale*solarMix(solar,guideMix(e.pdf,vertex,r.wi,true),r.wi);
    const float mis=waterSun::weight(r.jacobian,score,true);
    const float factor=n*n*r.transmission*(mis/r.jacobian);
    const Hit h=tracer.closest(origin,r.wi,r.distance*1.001f+1.e-3f);
    if(h.t<0.f || kind(materialOf(h))!=3) return sp(0.f);
    const Surface sf=unpack(h,origin,r.wi);
    if(sf.contact || sf.displaced || !waterSun::horizontal(sf.ng) ||
       !waterSun::sameLevel(level,sf.point.y)) return sp(0.f);

    const V outside=interfaceOrigin(sf,toSun);
    const SP air=shadowSpectral(tracer,outside,toSun,RAY_INFINITE,Media{0u,0u},w,seed);
    if(spZero(air)) return sp(0.f);
    const SP tr=segmentTransmittance(sp(1.f),waterMedium,origin,r.wi,h.t,false,w);
    const SP power=sourceSpectrum(key.E*keyProfile(toSun),w,toSun,KeySource)*cloudT(outside,toSun);
    const SP c=e.value*power*tr*air*(factor*(1.f-sf.coverage));
    // Select a lane only on a still-intact dispersive packet. A split
    // branch already has its own wavelength and a masked throughput.
    return chooseLane?bandOnly(c,lane)*float(NW):c;
}
