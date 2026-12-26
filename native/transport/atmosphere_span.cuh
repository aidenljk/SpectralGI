#pragma once
#include "height_fog.cuh"
// Spatial support shared by camera, shadow and light transport in both
// wavelength and RGB modes. A secondary ray can start outside the sphere.
constexpr float HAZE_RANGE=96.f, FOG_RANGE=512.f;
SG bool sphereSpan(V o,V d,V c,float r,float& t0,float& t1) {
    const V oc=o-c; const float b=dot3(oc,d), q=dot3(oc,oc)-r*r, disc=b*b-q;
    if(disc<=0.f) return false;
    const float h=sqrtf(disc); t0=-b-h; t1=-b+h;
    return t1>0.f;
}

SG bool layerInterval(heightFog::Column column,V p,V d,float limit,float& a,float& b) {
    float t0,t1;
    if(!sphereSpan(p,d,cameraOrigin(),FOG_RANGE,t0,t1)) return false;
    a=fmaxf(t0,0.f); b=fminf(t1,limit);
    return heightFog::clipTop(column,a,b);
}
