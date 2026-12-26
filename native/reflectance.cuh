#pragma once
// Shift and scale the colour so that its largest and smallest channels
// sum to one. A hue and a single radius now suffice to fit its shape.
// Mixing that bounded spectrum with black or white preserves passivity.
namespace reflectance {
constexpr int Steps=80, Rows=64, Pitch=6*Steps+1;
constexpr float Corner=.16f;
constexpr int Floats=3*(Rows+1)*Pitch;
SG V coefficients(const float* table,float hue,float radius) {
    const float x=clampf(hue*Steps,0.f,6.f*Steps),y=sqrtf(sat(radius))*Rows;
    const int i=min(int(x),6*Steps-1),j=min(int(y),Rows-1);
    const float* p=table+3*(j*Pitch+i);
    const V a=mix3(read3(p),read3(p+3),x-i);
    const V b=mix3(read3(p+3*Pitch),read3(p+3*Pitch+3),x-i);
    return mix3(a,b,y-j);
}
SG float curve(V c,float nm) {
    const float t=(nm-550.f)*(1.f/125.f);
    const float x=(c.x*t+c.y)*t+c.z;
    return .5f+.5f*x*rsqrtf(1.f+x*x);
}
} // namespace reflectance

SG SP albedoSpectrum(const float* table,V rgb,const Wavelengths& w) {
    const float r=sat(rgb.x),g=sat(rgb.y),b=sat(rgb.z);
    const float lo=fminf(r,fminf(g,b)),hi=fmaxf(r,fmaxf(g,b)),d=hi-lo;
    if(!(d>0.f)) return sp(lo);
    // Normalize the extreme channels to (u, 1-u). The residual flat
    // component is zero for the black mixture and 1-scale for white.
    const float edge=fminf(lo,1.f-hi),scale=d+2.f*edge;
    const float hue=hi==r?(g-b)/d+(g<b?6.f:0.f):hi==g?2.f+(b-r)/d:4.f+(r-g)/d;
    const float band=floorf(hue),u=hue-band;
    // The fitted coefficients change fastest near the six pure hues.
    // Use a quadratic grid near a corner and a C1 join to uniform spacing.
    constexpr float end=reflectance::Corner;
    const float v=fminf(u,1.f-u);
    const float t=(v<end?2.f*sqrtf(v*end):v+end)/(1.f+2.f*end);
    const V c=reflectance::coefficients(table,band+(u<=.5f?t:1.f-t),2.f*edge/scale);
    SP s;
    for(int i=0;i<NW;++i) s.v[i]=sat((lo-edge)+scale*reflectance::curve(c,w.l[i]));
    return s;
}
