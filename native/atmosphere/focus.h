#pragma once
// Host policy for the high-angular-resolution region. The extra chart
// never reduces the base map and covers 12.5% beyond each frame edge.
#include "../optics.cuh"
#include <algorithm>
#include <cmath>

namespace atmosphere {
// Approximate only the motion *within* a live cache cell. Intersect
// the current ray with a representative horizontal layer, then look
// back at the intersection from the camera used to integrate the sky.
// The phase is periodic. Adjacent views here share the same quantized
// key, so a wrap always triggers a new bake before this calculation.
inline F4 cloudMotion(const SkyDome& sky,float y,const float* origin,int mode=3) {
    const float dx=(sky.u-origin[0])/sky.scale;
    const float dy=y-origin[1];
    const float dz=(sky.v-origin[2])/sky.scale;
    if(dx==0.f && dy==0.f && dz==0.f) return {};
    if(sky.cloudParallax) return {dx,dy,dz,3.f};
    const float base=sky.shadow.base-y;
    const float depth=1.f/sky.shadow.invHeight;
    if(base<0.f && base+depth>0.f) {
        const float gain=1.f/std::max(depth,16.f);
        if(mode==1) return {};
        return {dx*gain,dy*gain,dz*gain,2.f};
    }
    const float height=base>=0.f?base+.22f*depth:base+.66f*depth;
    if(std::abs(height)<2.f) return {};
    return {dx/height,dy/height,dz/height,base>=0.f?1.f:-1.f};
}

inline SkyPatch focus(const float* camera,int w,int h,int rows,bool detailed) {
    const float slope=camera[12],aspect=camera[13];
    if(w<128 || h<96 || !(slope>=.0001f && slope<1.f && aspect>=.125f && aspect<=8.f))
        return {};
    // The height swept by a central vertical geodesic, in base texels.
    const float coarse=2.f*std::atan(slope)*(rows/PI);
    const float limit=detailed?2304.f:896.f;
    const float scale=std::min({1.25f,limit/std::max(w,h),(.8f*limit)/std::sqrt(float(w)*h)});
    if(scale*h<(detailed?1.80f:2.25f)*coarse) return {};
    const V f=read3(camera+3),x=read3(camera+6),y=read3(camera+9);
    // An extension can supply a skewed projection. Retain the ordinary
    // sphere unless taking dot products recovers the camera coordinates.
    for(V a:{f,x,y}) if(!(std::abs(dot3(a,a)-1.f)<.0001f)) return {};
    if(std::max({std::abs(dot3(x,y)),std::abs(dot3(f,x)),std::abs(dot3(f,y))})>.00005f)
        return {};
    const int width=(int(std::ceil(w*scale))+7)&~7;
    const int height=(int(std::ceil(h*scale))+7)&~7;
    if(width<32 || height<32) return {};
    return {four(f,0.f),four(x,1.25f*slope*aspect),four(y,1.25f*slope),width,height};
}
} // namespace atmosphere
