#pragma once
#include "../spectrum.cuh"

// A zero-expectation correction to a detector estimate. In a balanced
// packet each of the four cyclic rotations is equally likely. Conditional
// on the unordered packet, the response of a unit spectrum at the hero
// (including termination compensation) averages to the packet response.
// No transport, wavelength PDF or path selection is replaced by the fit.
namespace heroControl {
SG V residual(Wavelengths w) {
    const SP unitSource=sp(1.f);
    const V full=spectrumToRgb(unitSource,w);
    terminateSecondary(w);
    return spectrumToRgb(unitSource,w)-full;
}

// This predictor can be inexact. Its independence of the current sample
// matters. Read only earlier, complete image estimates from the same pixel,
// never neighbouring pixels or another sample in the current iteration.
// An unusually bright observation can safely be bounded in a coefficient.
SG V predict(V sum,float n,V second,int mode) {
    if(!(n>0.f)) return gray(0.f);
    V m=vec(fmaxf(sum.x,0.f),fmaxf(sum.y,0.f),fmaxf(sum.z,0.f))*(1.f/(n+4.f));
    if(mode>=2) m=m*.75f+gray(.25f*luminance(m));
    if(mode==3) m=vec(fminf(m.x,1.f),fminf(m.y,1.f),fminf(m.z,1.f));
    if(mode==4) {
        const V ss=sum*sum;
        const V d=ss+second*2.f;
        m=m*vec(ss.x/fmaxf(d.x,1.e-16f),ss.y/fmaxf(d.y,1.e-16f),ss.z/fmaxf(d.z,1.e-16f));
    }
    return m;
}

// Fit the slope of the measured RGB contribution against the unit
// hero residual. A pixel may be almost entirely a reflection (full
// packet). Its brightness is then a poor predictor of hero noise.
// Moments below are for the balanced proposal under the default
// observer. They affect only the speed of learning.
SG V coefficient(V cross,float count,V mean) {
    const V inverse=vec(1.f/4.428f,1.f/2.488f,1.f/2.973f);
    const V slope=(cross*inverse)*(1.f/(count+4.f));
    const V a=slope*.75f+gray(.25f*luminance(slope));
    return vec(fmaxf(0.f,fminf(a.x,fminf(1.f,mean.x))),
               fmaxf(0.f,fminf(a.y,fminf(1.f,mean.y))),
               fmaxf(0.f,fminf(a.z,fminf(1.f,mean.z))));
}

SG V learn(V cross,V signal,V value,V mean,bool trim) {
    V d=value-mean;
    // Limit only the influence on the *next* fit. In particular keep
    // the full signed detector value of a narrow reflected sun.
    if(trim) d=vec(clampf(d.x,-2.f,2.f),clampf(d.y,-2.f,2.f),clampf(d.z,-2.f,2.f));
    return cross+d*signal;
}
} // namespace heroControl
