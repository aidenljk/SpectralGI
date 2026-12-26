#pragma once
// Evaluate the SPD at the light, before any estimator, pdf or visibility
// factors. A lamp seen on the camera ray, sampled by next-event estimation
// and reached by a photon must return precisely the same radiance.
#include "light_source.h"
#include "../rainbow.cuh"

#include "../atmosphere/illuminant.cuh"

// dir always points towards the source, including when a light path is
// walked in reverse. A reconnected camera can reach one surface point from
// four different directions. Those are stored in vertex convention (wo).
SG SP sourceSpectrum(V rgb,const Wavelengths& w,V dir,SpectralSource source,
                     EmitterSite lamp={},const V* wo=nullptr) {
    SP s;
    if (!(maximum(rgb)>0.f)) return sp(0.f);
    if (source==LampSource || !params.sky.map) s=unboundedSpectrum(OFF.rgbTable,rgb,w);
    else if (source==KeySource) s=atmosphere::directSpectrum(rgb,w);
    else s=atmosphere::skySpectrum(rgb,w,dir);
    if(!graphics::active(params.shaders,graphics::Illuminant)) return s;
    rgb=vec(fmaxf(0.f,rgb.x),fmaxf(0.f,rgb.y),fmaxf(0.f,rgb.z));
    const float power=luminance(rgb);
    if(!(power>1.e-20f)) return sp(0.f);
    graphics::Inputs in{};
    in.source=vec(source==KeySource?1.f:0.f,source==EnvironmentSource?1.f:0.f,source==LampSource?1.f:0.f);
    in.albedo=rgb/maximum(rgb);
    // Use the unoffset point on the emitting triangle. The endpoints
    // of a visibility segment are displaced to avoid self-intersections.
    // Neither those offsets nor the receiving surface belong to the lamp.
    if(source==LampSource) {
        in.position=graphics::materialPosition(lamp.point);
        in.normal=lamp.normal;
    }
    // Units of the shader result: spectral radiance per unit of incident
    // linear RGB luminance. A white light has value = 1 at every wavelength.
    for(int i=0;i<NW;i++) {
        in.wavelength=w.l[i];
        in.dir=wo?-wo[i]:dir;
        in.value=gray(s.v[i]/power);
        const float f=graphics::evaluate(params.shaders,graphics::Illuminant,in).x;
        s.v[i]=power*clampf(f,0.f,1.e4f);
    }
    return s;
}

SG SP emitterSpectrum(const Surface& s,const Wavelengths& w,V dir) {
    return sourceSpectrum(s.emission,w,dir,LampSource,{s.point,s.ng});
}

// The sensor sees the completed path exactly once. In particular the
// emitter, material spectra and wavelength proposal are independent of
// the detector. Reconnection uses this same observer one lane at a time.
SG V observerXYZ(float lambda) {
    const V xyz=cieXYZ(lambda);
    if(!graphics::active(params.shaders,graphics::Sensor)) return xyz;
    graphics::Inputs in{};
    in.value=xyz;
    in.wavelength=lambda;
    return graphics::bound(graphics::evaluate(params.shaders,graphics::Sensor,in),0.f,16.f);
}
SG V filmRgb(const SP& s,const Wavelengths& w) {
    if(!graphics::active(params.shaders,graphics::Sensor)) return spectrumToRgb(s,w);
    V xyz=gray(0.f);
    for(int i=0;i<NW;++i) if(w.pdf[i]>0.f && s.v[i]!=0.f)
        xyz=xyz+observerXYZ(w.l[i])*(s.v[i]/w.pdf[i]);
    return xyzToRgbE(xyz*(1.f/(NW*CIE_Y_INTEGRAL)));
}
