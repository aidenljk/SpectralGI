#pragma once
// Shared by the integrators and full-resolution display of unobstructed primary rays.
#include "cloud_shadow.cuh"

// Key light cones (0.27 / 0.26 degree angular radius), kept as 1 - cos: in float, cos itself has only ~180 ulps
// across the sun's cone, so cone tests on dot products and cones sampled from cos lost ~1.3% of the sun on the GPU
// (fast-math rounding put sampled directions just outside the tested cone; review 4).
constexpr float SUN_1MC=1.105e-5f, MOON_1MC=1.03e-5f;
constexpr float SUN_COS=1.f-SUN_1MC, MOON_COS=1.f-MOON_1MC;

#include "atmosphere/lunar.cuh"

struct LatLong {
    int a,b,c,d;
    float x,y;
    int patch=0; // offset in sky.map or 0 for the spherical grid
};
SG LatLong latLongUV(V d,int w,int h,float turn) {
    float u=atan2f(d.z,d.x)*(.5f/PI)+turn*(.5f/PI);
    u-=floorf(u);
    float v=acosf(clampf(d.y,-1.f,1.f))*(1.f/PI);
    float x=u*w-.5f,y=fminf(fmaxf(v*h-.5f,0.f),h-1.f);
    int x0=__float2int_rd(x),y0=min(h-1,__float2int_rd(y)),y1=min(h-1,y0+1);
    float fx=x-x0,fy=y-y0;
    int xa=(x0%w+w)%w,xb=(xa+1)%w;
    return {y0*w+xa,y0*w+xb,y1*w+xa,y1*w+xb,fx,fy};
}
// The frame occupies [-.8, .8]^2. The outer tenth blends back into
// the sphere in the bake so indirect rays see no rectangular seam.
SG int patchStart(const SkyDome& sky) { return sky.width*sky.height+1+STROKE_SAMPLES; }
SG V patchRay(const SkyPatch& p,float x,float y) {
    return unit(color3(p.forward)+color3(p.right)*(p.right.w*x)+color3(p.up)*(p.up.w*y));
}
SG float patchBorder(const SkyPatch& p,float x,float y) {
    const float r=fmaxf(fabsf(x),fabsf(y));
    return smooth01((r-.9f)/(.1f-1.f/min(p.width,p.height)));
}
SG float latLongScalar(LatLong uv,float a,float b,float c,float d) {
    const float p=a+(b-a)*uv.x,q=c+(d-c)*uv.x;
    return p+(q-p)*uv.y;
}
// A single distance to the visible opacity centroid determines the
// angular correction for all three components of the residual motion.
SG V cloudDirection(const SkyDome& sky,V d) {
    const F4 motion=sky.cloudMotion;
    if(motion.w>=3.f) {
        const auto uv=latLongUV(d,sky.width,sky.height,0.f);
        const auto t=sky.cloudParallax;
        const float inv=latLongScalar(uv,t[uv.a],t[uv.b],t[uv.c],t[uv.d]);
        return inv>0.f?unit(d+color3(motion)*inv):d;
    }
    if(motion.w==2.f) return unit(d+color3(motion)*(.36f+1.4f*fabsf(d.y)));
    return d.y*motion.w>0.f?unit(d+color3(motion)*d.y):d;
}
SG LatLong skyUV(const SkyDome& sky,V d) {
    d=cloudDirection(sky,d);
    const auto& p=sky.patch;
    if(p.width) {
        const float z=dot3(d,color3(p.forward));
        const float x=dot3(d,color3(p.right)),y=dot3(d,color3(p.up));
        if(fabsf(x)<z*p.right.w && fabsf(y)<z*p.up.w) {
            const float u=clampf((.5f+.5f*x/(z*p.right.w))*p.width-.5f,0.f,float(p.width-1));
            const float v=clampf((.5f+.5f*y/(z*p.up.w))*p.height-.5f,0.f,float(p.height-1));
            const int i=min(int(u),p.width-2),j=min(int(v),p.height-2);
            const int offset=patchStart(sky),a=offset+j*p.width+i;
            return {a,a+1,a+p.width,a+p.width+1,u-i,v-j,offset};
        }
    }
    return latLongUV(d,sky.width,sky.height,0.f);
}
SG LatLong rebase(LatLong p,int start) {
    const int shift=start-p.patch;
    return {p.a+shift,p.b+shift,p.c+shift,p.d+shift,p.x,p.y,0};
}
SG float latLongWeight(LatLong uv,const F4* t) {
    return latLongScalar(uv,t[uv.a].w,t[uv.b].w,t[uv.c].w,t[uv.d].w);
}
SG V latLongColour(LatLong p,const F4* t) {
    V top=mix3(color3(t[p.a]),color3(t[p.b]),p.x);
    V bottom=mix3(color3(t[p.c]),color3(t[p.d]),p.x);
    return mix3(top,bottom,p.y);
}
template<bool Alpha>
SG F4 latLongSample(V d,const F4* t,int w,int h,float turn) {
    const auto p=latLongUV(d,w,h,turn);
    return four(latLongColour(p,t),Alpha?latLongWeight(p,t):0.f);
}
SG V latLongLookup(V d,const F4* t,int w,int h,float turn) {
    return color3(latLongSample<false>(d,t,w,h,turn));
}

#include "atmosphere/droplets.cuh"

SG V rayDirectionSized(const float* cam,float px,float py,int width,int height) {
    float x=(2.f*px/width-1.f)*cam[12]*cam[13],y=(2.f*py/height-1.f)*cam[12];
    return unit(read3(cam+3)+read3(cam+6)*x+read3(cam+9)*y);
}

// The reconstruction kernels need a bounded input. Limit the magnitude of each
// colour once, since clipping the three components independently changes hue.
// This is a display bound. History and the independent reference film stay linear.
SG V reconstructionInput(V d,float limit) {
    const float peak=maximum(d);
    return peak>limit?d*(limit/peak):d;
}
