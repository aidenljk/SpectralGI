#pragma once
#include "stroke_integral.cuh"
// Local single scattering from the same channel used for direct lighting.
// The line source is coarsened only for volumetrics. No extra shadow rays
// or random dimensions in a walk. Cloud occlusion uses the density volume.
SG bool luminousStroke() {
    return params.sky.map && params.camera[C_FLASH]>0.f && params.camera[C_STRIKE_POWER]>0.f &&
           params.camera[C_STRIKE_TOP]>=params.camera[C_STRIKE+1]+2.f;
}
SG const F4* channelLights() {
    return params.sky.map+params.sky.width*params.sky.height+1;
}
SG float channelSoftening() {
    // Coarsen only the volume source. Far below the cloud
    // ceiling the softening also suppresses quadrature banding on the core.
    const float step=fminf(384.f,params.camera[C_STRIKE_TOP]-params.camera[C_STRIKE+1])/STROKE_SAMPLES;
    return .5f+.28f*step;
}
SG_OPTICAL V airFlash(V d,float limit) {
    // Integral of 1 / (b^2 + (s-t)^2), s in [0,limit]. The two-argument
    // arctangent avoids subtracting close values for a distant bolt.
    const F4* points=channelLights();
    const float soft=channelSoftening();
    float sum=0.f;
    for(int i=0;i<STROKE_SAMPLES;i++) {
        const F4 q=points[i];
        const V p=color3(q);
        const float t=dot3(p,d);
        const V perp=p-d*t;
        const float b=sqrtf(dot3(perp,perp)+soft*soft);
        sum+=q.w*strokeIntegral(t,b,limit,params.sky.pulsePhase,params.sky.pulseLoss);
    }
    // Only the transient source term. Extinction is part of the
    // atmosphere/fog independently of whether a discharge is present.
    return vec(.63f,.76f,1.f)*(flash()*params.sky.pulseScatter*sum);
}
SG_OPTICAL V cloudFlash(const Layer& c,V p,V d) {
    const F4* points=channelLights();
    const float soft=channelSoftening();
    float energy=0.f,weight=0.f;
    V center=gray(0.f);
    // Estimate optical depth towards the irradiance-weighted part of the
    // channel, biased towards samples in the same part of the cloud.
    for(int i=0;i<STROKE_SAMPLES;i++) {
        const F4 q=points[i];
        const V delta=color3(q)-p;
        const float inv=1.f/(dot3(delta,delta)+soft*soft);
        const float e=inv*q.w;
        energy+=e;
        center=center+delta*(e*inv);
        weight+=e*inv;
    }
    if(energy<1.e-6f) return gray(0.f);
    center=center*(1.f/fmaxf(weight,1.e-20f));
    const float dist=sqrtf(dot3(center,center));
    const int steps=params.sky.detailed?8:3;
    float optical=0.f;
    for(int i=0;i<steps;i++) optical+=density<true>(c,p+center*((i+.5f)/steps));
    const float tau=optical*(dist/steps)*c.extinction;
    // Use the viewing direction for the first order. Higher orders lose
    // directionality. q.w already incorporates the isotropic 1/(4 pi).
    const float mu=clampf(dot3(d,center)/fmaxf(dist,1.e-6f),-1.f,1.f);
    const float directional=4.f*PI*(.77f*phase(.68f,mu)+.23f*phase(-.22f,mu));
    const float attenuation=.74f*directional*expf(-tau)+.26f*expf(-.22f*tau);
    return vec(.68f,.79f,1.f)*(energy*attenuation*flash());
}
