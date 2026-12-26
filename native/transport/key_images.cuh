#pragma once

// Direct images of a small key light. The choice of pixels depends on
// the lens and scene, never on random sample coordinates or visibility.
// Elsewhere the complete camera walk continues to integrate the light.
namespace keyImages {
struct Counts { int direct,water; };
// A single integer in the iteration image's unused fourth channel.
// The camera walk and the independent measurements must agree even
// at a threshold or across different compiler specializations.
SG float encode(Counts n) { return float(n.direct+(n.water<<8)); }
SG Counts decode(float code) { return {int(code)&255,int(code)>>8}; }

SG Counts samples(int x,int y) {
    if(cameraMediumOf() || (!OFF.strict && OFF.clampRadiance>0.f)) return {};
    const KeyLight k=keyLight();
    const auto& lens=OFF.lens;
    const float radius=sqrtf(2.f*k.oneMinusCos)+fmaxf(lens.radiusX,lens.radiusY)*lens.invFocus;
    const float span=params.camera[12]*fminf(1.f,params.camera[13]);
    if(!(radius<.20f*span && maximum(k.E)>0.f)) return {};
    const V view=bidir::primaryRay({},x+.5f+OFF.filmShift[0],y+.5f+OFF.filmShift[1]).direction;
    const float px=2.f*params.camera[12]*fmaxf(params.camera[13]/params.width,1.f/params.height);
    const float edge=radius+px*fmaxf(.72f,OFF.filterRadius);
    Counts count{};
    const V delta=view-k.dir;
    if(dot3(delta,delta)<=edge*edge)
        count.direct=radius<.025f*span?32:radius<.05f*span?8:radius<.10f*span?4:2;

    // A smooth surface reflects the sun into a narrow strip. The
    // along-plane spread from wave slopes is much wider at low angles
    // than the transverse spread. Limit extra tests for long lenses.
    const auto& grid=params.waves.surface;
    if(OFF.waterGuide<9 || OFF.dispDiag || !grid.columns || grid.levels==SurfaceGrid::Dry ||
       k.dir.y<=.018f || radius>=.15f*span) return count;
    const V d=shore::axis(k.dir);
    if(dot3(d,view)<=0.f) return count;
    const V b=d.y<-.999f?vec(1,0,0):unit(vec(-d.z,0.f,d.x));
    const float band=1.9f*shore::bandwidth();
    const float width=edge+band*fmaxf(.15f,k.dir.y),height=edge+band;
    const float lateral=dot3(view-d,b)/width;
    const float vertical=dot3(view-d,cross3(b,d))/height;
    if(lateral*lateral+vertical*vertical<=1.f) {
        const float area=width*height/(span*span);
        count.water=area<.025f?8:area<.08f?4:2;
    }
    return count;
}

// Only path tracing or pure vertex connections. Do not change either
// partner of an estimator which assigns caustics to photon merging.
SG bool enabled(int mode) {
    return (OFF.adaptiveImages&mode) && OFF.integrator==7 && OFF.strict &&
        (OFF.adaptiveMerging==0 || OFF.adaptiveMerging==3 || OFF.adaptiveMerging==5);
}
SG Counts choose(int x,int y,int mode) {
    if(!enabled(mode)) return {};
    auto probes=samples(x,y);
    if(OFF.adaptiveImages&4) probes.water*=2;
    if(OFF.adaptiveImages&8) probes.water*=4;
    return probes;
}

// Paths here have no scattering event in either air segment. Visibility
// still includes every occluder. A window, even a straight transmitting
// film, leaves that path in the ordinary estimator.
template<bool Water,class Tracer>
SG_OPTICAL V integrate(const Tracer& tracer,int x,int y,unsigned pixel,unsigned pass,int count,unsigned salt=0u) {
    V result{};
    const auto key=keyLight();
    const unsigned scramble=Water?0x42f569c3u:0x8a4b26d7u;
    // Each pass advances a separate power-of-two block in the sample net.
    #pragma unroll 1
    for(int i=0;i<count;++i) {
        detector::Sampler net(pixel,OFF.seed^scramble^salt,pass*count+unsigned(i));
        const auto f=bidir::pixelSample(net,x,y);
        const auto ray=bidir::primaryRay(bidir::samplePupil(net),f.x,f.y);
        V d=ray.direction,o=ray.origin;
        Wavelengths w;
        SP tr;
        if constexpr(Water) {
            const Hit h=tracer.closest(o,d,offlineFar(),true,false);
            if(h.t<0.f || kind(materialOf(h))!=3) continue;
            const Surface sf=unpack(h,o,d);
            if(!waterImage(sf,d)) continue;
            const Boundary b=boundary(Media{},sf.material,dot3(sf.ng,d)<0.f,sf.contact);
            w=pathWavelengths(net.get<detector::Wavelength>());
            InterfaceSide side;
            const Interface hero=interfaceSpectralN(d,sf.ng,sf.point,sf.material,b,w.l[0],
                                                      params.camera[C_TIME],side,sf.displaced);
            if(!inKeyCone(key,hero.reflected)) continue;
            // The reflected direction is shared. Each wavelength has its
            // own Fresnel factor when water dispersion is active.
            tr=sp(hero.fresnel);
            if(OFF.waterDispersion) {
                #pragma unroll
                for(int j=1;j<NW;++j) {
                    bool ok;
                    tr.v[j]=interfaceOnNormal(d,sf.ng,b,w.l[j],side,ok).fresnel;
                }
            }
            tr=segmentTransmittance(tr,0u,o,d,h.t,false,w);
            // The ordinary camera walk adds the foreground source once.
            // Its replacement for the disk still traverses that segment.
            tr=tr*atmosphere::foreground(d,h.t,w,false).through;
            d=hero.reflected;
            o=interfaceOrigin(sf,d);
        } else if(!inKeyCone(key,d)) continue;
        if(tracer.closest(o,d,offlineFar(),true,false).t>=0.f) continue;
        if constexpr(!Water) {
            w=pathWavelengths(net.get<detector::Wavelength>());
            tr=sp(1.f);
        }
        tr=segmentTransmittance(tr,0u,o,d,1.e30f,true,w);
        result=result+filmRgb(tr*sourceSpectrum(keyRadianceSampled(key,d,o),w,d,KeySource),w);
    }
    return result*(1.f/count);
}
} // namespace keyImages
