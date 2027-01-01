#pragma once
// Host proposal for textured area lights. No change to scene geometry,
// shadow any-hits, ray-query area, or the way a hit evaluates emission.
#include "shared.h"
#include "material_pages.h"
#include "lamp_mask.h"
#include "torch_profile.h"
#include "srgb.h"
#include <algorithm>
#include <array>
#include <cmath>
#include <cstring>
#include <vector>

namespace sgi::lightProfile {

struct Bounds {
    float u0,v0,u1,v1;
    bool operator==(const Bounds& b) const {
        return u0==b.u0 && u1==b.u1 && v0==b.v0 && v1==b.v1;
    }
};
struct Pixels { int x0,y0,x1,y1; };  // half-open

// A clipped proposal assumes the excluded texels stay dark. Remember
// animated regions until the next full texture upload. One invalidation
// changes those sprites back to whole-face sampling, so a fire animation
// does not invalidate every reservoir every tick. Coarse tiles only ever
// make the optimisation more conservative.
class Patches {
    static constexpr int side=8;
    static constexpr unsigned char Watched=1, Animated=2;
    int stride{};
    std::vector<unsigned char> tiles;
    template<class Op> bool visit(Pixels rect,Op op) {
        bool found=false;
        for(int y=rect.y0/side;y<=(rect.y1-1)/side;++y)
            for(int x=rect.x0/side;x<=(rect.x1-1)/side;++x)
                found|=op(tiles[size_t(y)*stride+x]);
        return found;
    }
public:
    void reset(int w,int h) {
        stride=(w+side-1)/side;
        tiles.assign(size_t(stride)*((h+side-1)/side),0);
    }
    bool watch(Pixels rect) {
        if(visit(rect,[](unsigned char t){return t==Animated;})) return false;
        visit(rect,[](unsigned char& t){t=Watched;return false;});
        return true;
    }
    bool update(Pixels rect) {
        return visit(rect,[](unsigned char& t){
            const bool changed=t==Watched;
            t=Animated;
            return changed;
        });
    }
};

struct Atlas {
    int width,height,rows;
    const unsigned char* texels;
    const unsigned char* alpha;
    const materialPage::Plane* spec{};
};
struct Profile {
    float mean{};          // base luminance per unit area of the ORIGINAL face
    Bounds light{};        // atlas UV bounds, including a round-off guard
    Pixels pixels{};
    bool exact{};
};

inline float luma(float r,float g,float b) { return .2126f*r+.7152f*g+.0722f*b; }
inline float linear(unsigned x) {
    static const auto table=[] {
        std::array<float,256> result{};
        for(unsigned i=0;i<256;++i) result[i]=srgbToLinear(i*(1.f/255.f));
        return result;
    }();
    return table[x&255u];
}
inline float tintLuma(unsigned t) { return luma(linear(t),linear(t>>8),linear(t>>16)); }

inline Profile measure(const Atlas& atlas,Bounds b,unsigned mode,unsigned tint) {
    const int w=atlas.width,h=atlas.height,rows=atlas.rows;
    if(w<=0 || h<=0 || rows<=0 || !atlas.texels) return {};
    const bool white=(tint&0xffffffu)==0xffffffu;
    const float tr=(tint&255u)*(1.f/255.f),tg=((tint>>8)&255u)*(1.f/255.f),tb=((tint>>16)&255u)*(1.f/255.f);
    auto evaluate=[&](int x,int y,bool& support) {
        const size_t i=size_t(y)*w+x;
        const auto* p=atlas.texels+4*i;
        if((mode&lamp::Cutout) && p[3]<96) return 0.f;
        const unsigned a=atlas.spec ? atlas.spec->at(unsigned(i))>>24 : atlas.alpha ? atlas.alpha[i] : 0u;
        const float r=p[0]*(1.f/255.f)*tr,g=p[1]*(1.f/255.f)*tg,z=p[2]*(1.f/255.f)*tb;
        const float peak=std::max({r,g,z});
        const float weight=lamp::mask(peak,mode,a);
        // Camera hits interpolate the tint. Never exclude a texel whose
        // rounded value on the device could be on the other side of a knee.
        support=weight>0.f || (!(mode&lamp::Authored) && peak>=lamp::threshold(mode)-1.e-6f);
        if(!(weight>0.f)) return 0.f;
        return weight*(white?luma(linear(p[0]),linear(p[1]),linear(p[2])):
                             luma(srgbToLinear(r),srgbToLinear(g),srgbToLinear(z)));
    };
    Profile out{};
    const float x0=b.u0*w,y0=b.v0*rows,x1=b.u1*w,y1=b.v1*rows;
    const float dx=x1-x0,dy=y1-y0;
    if(!std::isfinite(dx) || !std::isfinite(dy)) return out;
    if(!(x0>=0 && y0>=0 && x1<=w && y1<=h && dx>0 && dy>0 && dx<=64 && dy<=64)) {
        // Degenerate UVs, edge clamping and large resource-pack sprites:
        // bounded-cost power estimate, never used to restrict support.
        constexpr int n=6;
        for(int j=0;j<n;++j) for(int i=0;i<n;++i) {
            const float u=x0+(i+.5f)/n*dx,v=y0+(j+.5f)/n*dy;
            bool unused=false;
            out.mean+=evaluate(int(std::clamp(u,0.f,float(w-1))),int(std::clamp(v,0.f,float(h-1))),unused);
        }
        out.mean*=1.f/(n*n);
        return out;
    }
    out.exact=true;
    out.pixels={int(x0),int(y0),int(std::ceil(x1)),int(std::ceil(y1))};
    int loX=w,loY=h,hiX=0,hiY=0;
    double sum=0;
    for(int y=out.pixels.y0;y<out.pixels.y1;++y) {
        const float sy=std::min(y1,float(y+1))-std::max(y0,float(y));
        for(int x=out.pixels.x0;x<out.pixels.x1;++x) {
            bool support=false;
            const float value=evaluate(x,y,support);
            if(!support) continue;
            loX=std::min(loX,x); loY=std::min(loY,y);
            hiX=std::max(hiX,x+1); hiY=std::max(hiY,y+1);
            const float sx=std::min(x1,float(x+1))-std::max(x0,float(x));
            sum+=double(value)*sx*sy;
        }
    }
    out.mean=float(sum/(double(dx)*dy));
    if(loX<hiX) {
        // UV arithmetic and the sum of two UNORM16 barycentrics can
        // each move a camera hit over a texel edge. Cover both errors,
        // also for tiny standalone atlases used by the ray API.
        const float px=1.e-6f*w+dx/65535.f,py=1.e-6f*rows+dy/65535.f;
        out.light={std::max(b.u0,(loX-px)/w),std::max(b.v0,(loY-py)/rows),
                   std::min(b.u1,(hiX+px)/w),std::min(b.v1,(hiY+py)/rows)};
    }
    return out;
}

// Repeated blocks in one rebuild generally share a few sprite rectangles.
// Direct mapping bounds memory even with an entire recorded world loaded.
class Cache {
    struct Entry {
        Bounds box{};
        unsigned mode{},tint{};
        Profile data{};
        bool valid{};
    };
    std::array<Entry,256> entries{};
public:
    const Profile& get(const Atlas& atlas,const Bounds& box,unsigned mode,unsigned tint) {
        tint&=0xffffffu;
        unsigned h=tint^mode;
        for(float x:{box.u0,box.v0,box.u1,box.v1}) {
            unsigned u;
            std::memcpy(&u,&x,sizeof(u));
            h=(h^u)*0x9e3779b9u;
        }
        auto& e=entries[h>>24];
        if(!e.valid || e.mode!=mode || !(e.box==box) || e.tint!=tint)
            e={box,mode,tint,measure(atlas,box,mode,tint),true};
        return e.data;
    }
};

// Accept only affine, axis-aligned UVs on a true parallelogram.
// Skew, bent lava and independently mapped triangles retain both real
// triangles. Rotated/flipped sprite coordinates need no special winding.
inline bool compact(Emitter& e,const Bounds& light) {
    const auto a=e.edgeU,b=e.edgeV,t=e.uv;
    if(!((t.x!=0 && t.y==0 && t.z==0 && t.w!=0) || (t.x==0 && t.y!=0 && t.z!=0 && t.w==0)) ||
       t.x+t.z!=e.uv2.x || t.y+t.w!=e.uv2.y ||
       a.x+b.x!=e.diag.x || a.y+b.y!=e.diag.y || a.z+b.z!=e.diag.z) return false;
    auto domain=[&](float du,float dv) {
        const float s=du!=0?(light.u0-a.w)/du:(light.v0-b.w)/dv;
        const float t=du!=0?(light.u1-a.w)/du:(light.v1-b.w)/dv;
        return std::array<float,2>{std::max(0.f,std::min(s,t)),std::min(1.f,std::max(s,t))};
    };
    const auto su=domain(t.x,t.y),sv=domain(t.z,t.w);
    const float x=su[0],y=sv[0],u=su[1]-x,v=sv[1]-y;
    if(!(u>0 && v>0 && u*v<.99f && e.corner.w*u*v>1.e-10f)) return false;
    auto& c=e.corner;
    c={c.x+x*a.x+y*b.x,c.y+x*a.y+y*b.y,c.z+x*a.z+y*b.z,c.w*u*v};
    e.edgeU={a.x*u,a.y*u,a.z*u,a.w+x*t.x+y*t.z};
    e.edgeV={b.x*v,b.y*v,b.z*v,b.w+x*t.y+y*t.w};
    e.diag={a.x*u+b.x*v,a.y*u+b.y*v,a.z*u+b.z*v,.5f};
    e.uv={t.x*u,t.y*u,t.z*v,t.w*v};
    e.uv2={t.x*u+t.z*v,t.y*u+t.w*v,1.f,0.f};
    return true;
}
// A rotated wall fixture may miss compact() by a few position ulps.
// Never relax the true triangle test for forward and reverse MIS.
// Instead, after the static atlas check, certify a tight camera-only
// rectangle in the unused uv2.w. Device evaluation still verifies the
// complete stock head, so a custom model cannot lose visible samples.
inline void cameraHead(Emitter& e,const Atlas& atlas,const Bounds& box,const Bounds& light) {
    const float w=float(atlas.width),h=float(atlas.rows);
    if(!wick::candidate(unsigned(e.info.y),e.info.x) ||
       (box.u1-box.u0)*w!=16.f || (box.v1-box.v0)*h!=16.f) return;
    const float x=(box.u0+box.u1)*(.5f*w),y=(box.v0+box.v1)*(.5f*h)-1.f;
    if(std::abs(light.u0*w-(x-1.f))<.125f && std::abs(light.u1*w-(x+1.f))<.125f &&
       std::abs(light.v0*h-(y-1.f))<.125f && std::abs(light.v1*h-(y+1.f))<.125f)
        e.uv2.w=wick::cameraOnly;
}
} // namespace sgi::lightProfile
