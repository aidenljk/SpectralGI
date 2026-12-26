#pragma once
#include "../shared.h"
#include "../water_mask.h"
#include <algorithm>
#include <cmath>

namespace reconSupport {
// A root packet can reconnect only at an unbent primary ray's first
// air-to-water crossing. Exclude a whole job only if even the conservative
// sensor cone misses every water box. No pilot radiance enters this test.
struct Sensor {
    struct Vec {
        double x,y,z;
        Vec operator*(double b) const { return {x*b,y*b,z*b}; }
        Vec operator+(Vec b) const { return {x+b.x,y+b.y,z+b.z}; }
        double dot(Vec b) const { return x*b.x+y*b.y+z*b.z; }
        Vec cross(Vec b) const { return {y*b.z-z*b.y,z*b.x-x*b.z,x*b.y-y*b.x}; }
        double length1() const { return std::abs(x)+std::abs(y)+std::abs(z); }
    };
    struct Plane { Vec n; double margin; };
    Vec eye{};
    Plane planes[5]{};
    bool valid=false;

    Sensor(const float* c,int w,int h,const OfflineParams& o) {
        auto get=[](const float* p)->Vec { return {p[0],p[1],p[2]}; };
        eye=get(c);
        const Vec f=get(c+3),x=get(c+6),y=get(c+9);
        const double det=f.dot(x.cross(y));
        // Invert the actual camera basis. A degenerate imported camera
        // keeps full support. Either handedness is legal.
        if(!(w>0 && h>0 && std::abs(det)>.5 && f.length1()<3. && x.length1()<3. && y.length1()<3.)) return;
        const Vec z=x.cross(y)*(1./det),right=y.cross(f)*(1./det),up=f.cross(x)*(1./det);
        // primaryRay: at depth z the pupil term is a*(1-z/focus).
        // Bound both pupil coordinates independently, also for polygonal
        // apertures. Widen by the reconstruction kernel and cinema shift.
        const double ax=std::abs(o.lens.radiusX),ay=std::abs(o.lens.radiusY);
        const double inv=std::abs(o.lens.invFocus);
        const double margin=std::max(.5,double(o.filterRadius))+.5;
        const double sx=std::abs(double(c[12])*c[13])*(1.+2.*(margin+std::abs(o.filmShift[0]))/w)+ax*inv;
        const double sy=std::abs(c[12])*(1.+2.*(margin+std::abs(o.filmShift[1]))/h)+ay*inv;
        if(!(sx<64. && sy<64. && ax<128. && ay<128.)) return;
        planes[0]={z,0.};
        planes[1]={z*sx+right,ax}; planes[2]={z*sx+right*(-1.),ax};
        planes[3]={z*sy+up,ay};    planes[4]={z*sy+up*(-1.),ay};
        valid=true;
    }

    bool possible(const waterMask::Bounds& box,float dx,float dy,float dz) const {
        if(box.lo[0]>box.hi[0]) return false;
        if(!valid) return true;
        const Vec lo{double(box.lo[0])+dx-eye.x,double(box.lo[1])+dy-eye.y,double(box.lo[2])+dz-eye.z};
        const Vec hi{double(box.hi[0])+dx-eye.x,double(box.hi[1])+dy-eye.y,double(box.hi[2])+dz-eye.z};
        // Cover rounding in the float instance transform, vertex data,
        // pupil map and GPU ray normalization. A touching box stays in.
        const double guard=.002+2.e-5*(eye.length1()+lo.length1()+hi.length1()+Vec{dx,dy,dz}.length1());
        for(const auto& plane:planes) {
            const auto n=plane.n;
            const Vec extreme{n.x>0?hi.x:lo.x,n.y>0?hi.y:lo.y,n.z>0?hi.z:lo.z};
            if(n.dot(extreme)+plane.margin < -guard*(1.+n.length1())) return false;
        }
        return true;
    }
};
} // namespace reconSupport
