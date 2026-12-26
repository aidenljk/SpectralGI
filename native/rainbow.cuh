#pragma once
// Angular coordinate measured from the antisolar point. The same
// convolved profile drives the RGB dome and the spectral light sampler.
namespace rainbow {
struct Angle { int i; float t; };
SG Angle angle(float degrees) {
    const float x=clampf((degrees-12.f)*10.f,0.f,float(RAIN_ANGLES-1));
    const int i=min(int(x),RAIN_ANGLES-2);
    return {i,x-i};
}
SG float lerp(float a,float b,float t) { return a+(b-a)*t; }
SG V rgb(const RainOptics& rain,Angle a) {
    const F4* p=rain.table[rain.lower].rgb+a.i;
    const F4* q=rain.table[rain.lower+1].rgb+a.i;
    return mix3(mix3(color3(p[0]),color3(p[1]),a.t),mix3(color3(q[0]),color3(q[1]),a.t),rain.blend);
}
SG float value(const RainProfile& p,Angle a,int l,float t) {
    const float* x=p.phase[l]+a.i;
    const float* y=p.phase[l+1]+a.i;
    return lerp(lerp(x[0],x[1],a.t),lerp(y[0],y[1],a.t),t);
}
SG float phase(const RainOptics& rain,Angle a,float nm) {
    const float x=clampf((nm-360.f)*.2f,0.f,float(RAIN_WAVELENGTHS-1));
    const int i=min(int(x),RAIN_WAVELENGTHS-2);
    return lerp(value(rain.table[rain.lower],a,i,x-i),value(rain.table[rain.lower+1],a,i,x-i),rain.blend);
}
// Integrated single-scatter weight in a homogeneous column below cloud
// base. Both the camera path and the path to the sun attenuate. For a
// clear beam the integrand is exponential, even close to the horizon.
SG float exponentialMean(float a,float b) {
    const float x=fabsf(a-b);
    // Avoid subtracting two near-unit transmittances for thin subsegments.
    const float avg=x<.08f?1.f+x*(-.5f+x*(1.f/6.f+x*(-1.f/24.f+x/120.f))):(1.f-expf(-x))/x;
    return expf(-fminf(a,b))*avg;
}
} // namespace rainbow
