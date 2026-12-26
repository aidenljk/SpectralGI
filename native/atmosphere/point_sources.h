#pragma once
#include "catalogue.h"
#include "../dome.cuh"
#include "stars.cuh"

// Sparse pinhole model for denoising. This has no effect on a path's
// radiance or the EXR beauty pass. Coordinates refer to lower-left film
// edges, including the actual filter shift of a cinema frame.
namespace stellar {
struct Guide {
    std::vector<float> data;
    std::vector<F4> rays;

    void attenuate() {
        for(size_t j=0;j<rays.size();j++)
            for(int k=0;k<3;++k) data[1+8*j+5+k]*=rays[j].w;
    }
};

// Differential of the unit viewing direction on the tangent plane.
// The quadratic form is squared angular distance in units of sigma.
// It naturally includes the radial stretch near wide-angle film edges.
inline Guide project(const Catalog& sources,const SkyDome& sky,const float* camera,
                     int width,int height,float radius,const float shift[2]) {
    Guide out;
    const auto& field=sky.stars;
    const V f=read3(camera+3),r=read3(camera+6),u=read3(camera+9);
    const float px=2.f*camera[12]*camera[13]/width,py=2.f*camera[12]/height;
    if(!(px>0.f && py>0.f)) return out;
    out.data.push_back(radius>.5f?radius:.5f);
    const auto h0=color3(field.hour0),h6=color3(field.hour6),pole=color3(field.north);
    for(const auto& star:sources.unique) {
        const V q=color3(star.direction);
        const V d=unit(h0*q.x+h6*q.y+pole*q.z);
        const float z=dot3(d,f);
        if(!(z>.01f && d.y>0.f) || lunar::occulted(sky.moon,d)) continue;
        const float x=dot3(d,r),y=dot3(d,u);
        const float sx=.5f*width+x/(px*z)-shift[0],sy=.5f*height+y/(py*z)-shift[1];
        const float extent=4.f*STAR_SIGMA/(std::min(px,py)*z*z)+radius;
        if(sx+extent<0.f || sy+extent<0.f || sx-extent>=width || sy-extent>=height) continue;
        // A resolved stellar disc no longer looks like a hot pixel.
        if(extent>24.f) continue;
        const float gain=field.intensity*extinction(d)/(2.f*PI*STAR_SIGMA*STAR_SIGMA*.999664537f);
        const V peak=color3(star.radiance)*gain;
        if(!(maximum(peak)>0.f)) continue;
        const float a=px*z/STAR_SIGMA,b=py*z/STAR_SIGMA;
        out.data.insert(out.data.end(),{sx,sy,a*a*(1.f-x*x),-a*b*x*y,b*b*(1.f-y*y),
                                       peak.x,peak.y,peak.z});
        out.rays.push_back(four(d,1.f));
    }
    if(out.rays.empty()) out.data.clear();
    return out;
}
} // namespace stellar
