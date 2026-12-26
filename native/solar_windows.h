#pragma once
// Receiver-space masks for the transmitted sun and its three planar
// images. These only choose a sampling distribution. Every incoming ray
// still sees the real interfaces, texture, refraction and blockers.
namespace windowSun {
enum Image { MirrorX, MirrorZ, Through, MirrorY, Count };
struct Projection {
    F4 rect;         // projected minimum, then reciprocal bin sizes
    float ceiling;   // highest edge, in coordinates where light travels down
    unsigned short row[16];
};
struct Atlas {
    Projection image[Count];
    unsigned air;    // nonempty projections enabled for the air-side strategy
};
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
__host__ __device__
#endif
inline bool contains(const Projection& p,float x,float y,float z,float lx,float ly,float lz) {
    if(ly<0.f) { y=-y; ly=-ly; }
    if(!(p.rect.z>0.f && y<p.ceiling)) return false;
    const float u=(ly*x-lx*y-p.rect.x)*p.rect.z;
    const float v=(ly*z-lz*y-p.rect.y)*p.rect.w;
    if(!(u>=0.f && u<16.f && v>=0.f && v<16.f)) return false;
    return (p.row[int(v)]&(1u<<int(u)))!=0;
}
}

#if !defined(__CUDACC__) && !defined(__CUDACC_RTC__)
#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <vector>

namespace windowSun {
inline bool enabled() {
    static const bool active=[] {
        const char* flag=std::getenv("SPECTRALGI_GLASS_GUIDE");
        return !flag || flag[0]!='0';
    }();
    return active;
}
inline bool relevant(unsigned kind) {
    return kind==1 || kind==2 || kind==6 || kind==7;
}

// Interactive sections can discard the original quads. Retain just the
// pane bounds in section coordinates, independent of time and camera.
struct Pane {
    float x0,y0,z0,x1,y1,z1;
    bool film;
    explicit Pane(const Quad& q) : x0(q.v[0].x),y0(q.v[0].y),z0(q.v[0].z),
            x1(x0),y1(y0),z1(z0),film((q.material&255u)==7) {
        for(const auto& v:q.v) {
            x0=std::min(x0,v.x); y0=std::min(y0,v.y); z0=std::min(z0,v.z);
            x1=std::max(x1,v.x); y1=std::max(y1,v.y); z1=std::max(z1,v.z);
        }
    }
};
struct Builder {
    std::vector<F4> faces[Count];
    float dx=0,dy=0,dz=0,top[Count]{};
    bool air;
    explicit Builder(const float* dir,bool air=enabled()) : air(air) {
        for(auto& h:top) h=-1.e20f;
        const float d=std::sqrt(dir[0]*dir[0]+dir[1]*dir[1]+dir[2]*dir[2]);
        if(!(d>0.f)) return;
        const float s=dir[1]>=0.f?1.f/d:-1.f/d;
        dx=dir[0]*s; dy=dir[1]*s; dz=dir[2]*s;
    }
    void add(const Quad& q,const double* offset) {
        if(relevant(q.material&255u)) add(Pane(q),offset);
    }
    void add(const Pane& f,const double* offset) {
        if(dy<.004f) return;
        // A parallel plate deflects the ray laterally but restores the
        // incoming direction. A thin colour filter is already handled
        // by the straight shadow connection.
        if(air && !f.film) project(Through,f,offset);
        if(f.x1-f.x0<1.e-5f && std::abs(dx)>.015f) project(MirrorX,f,offset);
        if(f.z1-f.z0<1.e-5f && std::abs(dz)>.015f) project(MirrorZ,f,offset);
        if(air && f.y1-f.y0<1.e-5f) project(MirrorY,f,offset);
    }
    void project(Image image,const Pane& f,const double* offset) {
        const float lx=image==MirrorX?-dx:dx,lz=image==MirrorZ?-dz:dz;
        const float y0=image==MirrorY?-float(offset[1]+f.y1):float(offset[1]+f.y0);
        const float y1=image==MirrorY?-float(offset[1]+f.y0):float(offset[1]+f.y1);
        top[image]=std::max(top[image],y1);
        // Conservative in projection for arbitrary quads. Include the
        // finite disc and the estimated displacement through one block.
        constexpr float padding=.65f;
        const float ax=lx*y0,bx=lx*y1,az=lz*y0,bz=lz*y1;
        const float u0=dy*float(offset[0]+f.x0)-std::max(ax,bx);
        const float u1=dy*float(offset[0]+f.x1)-std::min(ax,bx);
        const float v0=dy*float(offset[2]+f.z0)-std::max(az,bz);
        const float v1=dy*float(offset[2]+f.z1)-std::min(az,bz);
        faces[image].push_back({u0-padding,v0-padding,u1+padding,v1+padding});
    }

    void finish(Atlas& atlas) const {
        atlas={};
        for(int a=0;a<Count;++a) {
            auto& p=atlas.image[a];
            if(faces[a].empty()) continue;
            if(air) atlas.air|=1u<<a;
            F4 r=faces[a][0];
            for(const auto& f:faces[a]) {
                r.x=std::min(r.x,f.x); r.y=std::min(r.y,f.y);
                r.z=std::max(r.z,f.z); r.w=std::max(r.w,f.w);
            }
            p.rect={r.x,r.y,16.f/(r.z-r.x),16.f/(r.w-r.y)};
            p.ceiling=top[a];
            for(const auto& f:faces[a]) {
                auto x=[&](float u){return std::clamp(int((u-r.x)*p.rect.z),0,15);};
                auto z=[&](float v){return std::clamp(int((v-r.y)*p.rect.w),0,15);};
                const unsigned span=(2u<<x(f.z))-(1u<<x(f.x));
                for(int i=z(f.y);i<=z(f.w);i++) p.row[i]|=static_cast<unsigned short>(span);
            }
        }
    }
};
}
#endif
