#pragma once
// Folded wave fronts can send several small pieces of the solar disc
// to one underwater point. Rank eight directions in air after refraction
// at a predicted height. Trace the selected path with the full geometry,
// wavelength-dependent interfaces, visibility and scattering as usual.
#ifndef SPECTRALGI_PACKET
namespace waterCandidates {
SG float level(V p) {
    const auto& grid=params.waves.surface;
    const int i=columnAt(grid,p);
    const float h=i<0?-1.f:grid.columns[i].water-p.y;
    return h>.002f && h<80.f?h:0.f;
}
SG float proximity(V p,V d,float height,const KeyLight& key,F4 n) {
    if(d.y<=.11f) return 0.f;
    V x=p+d*(height/d.y);
    if(params.waterMesh.top) {
        const float h=sunlight::surface(params.waterMesh,x,p.y+height).y-p.y;
        x=p+d*(h/d.y);
    }
    const V normal=waterNormalAt(vec(0,1,0),x,params.camera[C_TIME]);
    const float ci=dot3(normal,d);
    if(ci<=0.f) return 0.f;
    const V tangent=d-normal*ci;
    // Tangential wavevector is conserved. Testing an output direction in air
    // avoids division by a small Jacobian near a caustic.
    const float s2=dot3(tangent,tangent);
    auto disk=[&](float index) {
        const float c2=1.f-index*index*s2;
        if(c2<=0.f) return 0.f;
        const V diff=normal*sqrtf(c2)+tangent*index-key.dir;
        const float q=dot3(diff,diff)/(2.f*key.oneMinusCos);
        const float v=1.f/fmaxf(1.f,q*.77f);
        return v*v*v;
    };
    float fit=disk(n.x);
    if(n.y>0.f) fit=fmaxf(fit,fmaxf(disk(n.y),fmaxf(disk(n.z),disk(n.w))));
    return fit;
}

SG F4 indices(const Wavelengths& w,int band) {
    F4 n{spectralIndex(3u,laneWavelength(w,band)),0.f,0.f,0.f};
    if(OFF.waterDispersion && !band && !singleWavelength(w)) {
        n.y=spectralIndex(3u,w.l[1]);
        n.z=spectralIndex(3u,w.l[2]);
        n.w=spectralIndex(3u,w.l[3]);
    }
    return n;
}

SG_OPTICAL V draw(const SolarGuide& g,V p,const KeyLight& key,const Wavelengths& w,
                  int band,unsigned& seed,float& factor) {
    if(g.images || g.vertical || g.mirrors || params.camera[C_TIME]<0.f)
        return sampleSolar(g,seed);
    const float height=level(p);
    // The original, low-amplitude animation rarely needs extra
    // candidates outside a deep pool viewed under an oblique sun.
    if(!(height>0.f) || (OFF.waterGuide<17 && !params.waves.count && !(height>9.f && key.dir.y<.73f)))
        return sampleSolar(g,seed);
    const float h=OFF.waterGuide>=15?sunlight::projectedDepth(params.waves.surface,p,g.flat,height):height;
    const F4 n=indices(w,band);
    const int count=OFF.waterGuide==13?16:OFF.waterGuide==14?32:8;
    constexpr float floor=5.f/32.f;
    auto r=resampling::begin(count,floor,seed);
    const unsigned shift=randomWord(seed)>>8;
    V picked{};
    #pragma unroll 1
    for(int i=0;i<count;++i) {
        // The random rotation keeps the same marginal core / tail
        // mixture as sampleSolar. Excluded guide types return above.
        const bool core=resampling::stratum(shift,i,count)<g.blend;
        V d;
        if(core)
            d=g.core.inverse!=0.f?sunlight::sample(g.core,seed):sampleSolarLobe(g.core.center,g.narrow,seed);
        else d=sampleSolarLobe(g.flat,g.broad,seed);
        // Favour a match discovered in a sparse part of the broad
        // lobe. The constants affect selection variance only.
        const float fit=proximity(p,d,h,key,n);
        float weight=1.f;
        if(fit>1.e-6f) {
            const float a=solarMix(g,0.f,d);
            weight+=fit*fminf(800.f,160000.f/(35.f+a));
        }
        if(resampling::accept(r,weight,i,random01(seed))) picked=d;
    }
    factor=resampling::correction(r,count,floor);
    return picked;
}
} // namespace waterCandidates
#endif
