#pragma once
#include "../atmosphere/extent.cuh"
// An affine camera measurement: a finite source at each path wavelength,
// transmitted scene radiance, and any camera-only weather plate. The
// reverse connection uses transmission and adds no new source.
namespace atmosphere {
struct Measurement {
    V plate;
    SP light,through;
};

SG bool finiteAir() {
    return localAir() && !fogActive() && !cameraMediumOf();
}

SG int cameraSteps(float km,float vertical) {
    return params.sky.detailed?min(64,1+int(fminf(63.f,km*(2.f+7.f*fabsf(vertical))))):1;
}

// Pass the packet by value across out-of-line calls. Taking &w here
// forces NVRTC to materialize the entire enclosing path and its saved
// dielectric sibling in addressable local memory.
SG_OPTICAL Measurement cameraAir(V d,float distance,const Wavelengths w,F4 weather,bool receive=true) {
    const V s=sun();
    const float km=distance*.001f;
    const float h=cameraAltitude(),dot=clampf(dot3(d,s),-1.f,1.f);
    const auto* table=params.sky.columns;
    const Slice l=localField(table,params.sky.detailed);
    V gas[NW];
    for(int k=0;k<NW;++k) gas[k]=monochromaticGas(table,w.l[k],params.camera[C_TURBIDITY]);
    SP T=sp(1.f),L=sp(0.f);
    // Resolve a scale height in multiple cells. The common block-scale
    // segment costs one lookup. Photon and camera directions use the
    // same distances and wavelength-dependent optical depths.
    const int steps=cameraSteps(km,d.y);
    const float delta=km/steps,level=diffuseAir(s);
    const bool lunar=moonlit();
    #pragma unroll 1
    for(int i=0;i<steps;++i) {
        const float a=delta*i,b=delta*(i+1);
        const Cell p=atmosphereCell(h,d.y,s.y,dot,a,b);
        const V mid=cameraOrigin()+d*(500.f*(a+b));
        const bool scatter=receive && level>0.f && openToRain(params.waves.surface,mid);
        Location t{};
        ScatterFactors beam{},reflected{};
        if(scatter) {
            t=locate(l,p.height,p.vertical,p.solar,p.cosine);
            if(!lunar || s.y>-.153f)
                beam=collimated(table,p,directAir(mid,s)*(lunar?twilightFade(s.y):1.f));
            if(lunar) {
                Cell opposite=p;
                opposite.solar=-p.solar;
                opposite.cosine=-p.cosine;
                reflected=collimated(table,opposite,directAir(mid,-s));
            }
        }
        for(int k=0;k<NW;++k) {
            const float tau=dot3(p.mass,gas[k]),tr=expf(-tau);
            if(scatter && w.pdf[k]>0.f) {
                const float multi=multipleAt(table,l,t,w.l[k]);
                float q=monochromaticLight(p,gas[k],beam,multi);
                if(lunar) q+=monochromaticLight(p,gas[k],reflected,0.f)*lunarIncident(table,w.l[k]);
                L.v[k]+=T.v[k]*(exponentialAverage(tau,tr)*q);
            }
            T.v[k]*=tr;
        }
    }
    // A finite cloud layer masks the part of the source behind it.
    // Its plate is already premultiplied and has its own optical depth.
    const float gain=level*.5f*(1.f+weather.w);
    if(receive) for(int k=0;k<NW;++k) L.v[k]*=gain*extraterrestrial(table,w.l[k]);
    return {color3(weather),L,T*weather.w};
}

#ifndef SPECTRALGI_PACKET
// Transmission in foreground(...,false) for one reconnected lane. Its
// direction and length differ from all three siblings. Extracting only
// transfer.w lets the compiler discard cloud lighting and self shadows.
// A flash and a rainbow are additive and do not change transmission.
SG_OPTICAL float laneTransmission(V d,float distance,float nm) {
    float keep=1.f;
    if(landscape::captured() && !cameraMediumOf()) {
        keep=1.f-landscape::fade(d,distance);
        if(!(keep>0.f)) return 0.f;
    }
    const float weather=params.sky.cloud && intersects(d,distance)?
        transfer(cloudLayer(sun(),true),d,distance).w:1.f;
    float gasT=1.f;
    if(finiteAir()) {
        const float km=distance*.001f,h=cameraAltitude();
        const int steps=cameraSteps(km,d.y);
        const float delta=km/steps;
        const V gas=monochromaticGas(params.sky.columns,nm,params.camera[C_TURBIDITY]);
        const V s=sun();
        const float dot=clampf(dot3(d,s),-1.f,1.f);
        #pragma unroll 1
        for(int i=0;i<steps;++i) {
            const Cell p=atmosphereCell(h,d.y,s.y,dot,delta*i,delta*(i+1));
            gasT*=expf(-dot3(p.mass,gas));
        }
    }
    return (gasT*weather)*keep;
}

// Composite the camera edge in spectral radiance before exposure. A
// reverse light connection sees the same aperture but never contributes
// another copy of the background. In live spectrum resolve.cuh owns it.
SG_OPTICAL Measurement boundaryLight(Measurement m,V d,float fade,const Wavelengths w,bool receive) {
    const float keep=1.f-fade;
    m.plate=m.plate*keep;
    m.through=m.through*keep;
    m.light=m.light*keep;
    if(receive) {
        const SP sky=sourceSpectrum(skyRadiance(d),w,d,EnvironmentSource);
        const SP key=sourceSpectrum(keyRadiance(keyLight(),d,cameraOrigin()),w,d,KeySource);
        m.light=m.light+(sky+key)*fade;
    }
    return m;
}
#endif

SG Measurement foreground(V d,float distance,const Wavelengths& w,bool receive=true) {
    F4 weather={0.f,0.f,0.f,1.f};
#ifndef SPECTRALGI_PACKET
    CloudFactors daylight{};
    if(intersects(d,distance)) weather=segment(d,distance,&daylight);
#endif
    Measurement m=finiteAir()?cameraAir(d,distance,w,weather,receive):
                              Measurement{color3(weather),sp(0.f),sp(weather.w)};
#ifndef SPECTRALGI_PACKET
    // The daylight part of the cloud segment is spectral. Only the
    // moon, flash and other RGB effects remain on the weather plate.
    if(receive && (daylight.beam>0.f || daylight.sky>0.f || daylight.single>0.f))
        m.light=m.light+cloudSpectrum(daylight,w,d);
    if(landscape::captured() && !cameraMediumOf()) {
        const float fade=landscape::fade(d,distance);
        if(fade>0.f) return boundaryLight(m,d,fade,w,receive);
    }
#endif
    return m;
}
SG void measure(V d,float distance,const Wavelengths& w,V& color,SP& beta) {
    const Measurement f=foreground(d,distance,w);
    color=color+f.plate;
    if(!spZero(f.light)) color=color+filmRgb(f.light,w);
    beta=beta*f.through;
}
} // namespace atmosphere
