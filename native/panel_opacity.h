#pragma once
// Conservative classification for shared cutout geometry. A boundary texel,
// overlapping primitives of different alpha, or uncertain UVs always stay
// with the ordinary any-hit program. No filtered or averaged alpha.
#include "shared.h"
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <limits>
#include <vector>

namespace panelOpacity {
struct Rect {
    int x0=std::numeric_limits<int>::max(),y0=std::numeric_limits<int>::max(),x1=0,y1=0;
    bool overlaps(int x,int y,int w,int h) const { return x<x1 && y<y1 && x+w>x0 && y+h>y0; }
    void add(const Rect& other) {
        x0=std::min(x0,other.x0); y0=std::min(y0,other.y0);
        x1=std::max(x1,other.x1); y1=std::max(y1,other.y1);
    }
};
enum State : unsigned { Clear=0, Solid=1, Unknown=3 };
struct Atlas {
    const unsigned char* rgba;
    int w,h,rows;
};
struct Uv { float u,v; };
struct Triangle {
    Uv a,b,c;
    bool valid;
    Triangle(const Quad& q,unsigned tri,const Atlas& atlas) {
        const auto uv=[&](unsigned i) { return Uv{q.v[i].u*atlas.w,q.v[i].v*atlas.rows}; };
        a=uv(0); b=uv(1+tri); c=uv(2+tri);
        valid=true;
        for (auto t:{a,b,c})
            if (!(t.u>=0 && t.u<=atlas.w && t.v>=0 && t.v<=atlas.h)) valid=false;
    }
    Uv at(float x,float y) const {
        return {a.u+x*(b.u-a.u)+y*(c.u-a.u),a.v+x*(b.v-a.v)+y*(c.v-a.v)};
    }
};
// Include a full texel beyond floating-point interpolation on either side.
// Conservative bounds can only reduce acceleration near a silhouette.
inline Rect bounds(const Atlas& atlas,Uv a,Uv b,Uv c) {
    auto lo=[](float x,int n){ return std::clamp(int(std::floor(x))-1,0,n-1); };
    auto hi=[](float x,int n){ return std::clamp(int(std::floor(x))+2,1,n); };
    return {lo(std::min({a.u,b.u,c.u}),atlas.w),lo(std::min({a.v,b.v,c.v}),atlas.h),
            hi(std::max({a.u,b.u,c.u}),atlas.w),hi(std::max({a.v,b.v,c.v}),atlas.h)};
}
inline State classify(const Atlas& atlas,const Rect& r,size_t& budget) {
    size_t cost=size_t(r.x1-r.x0)*(r.y1-r.y0);
    if (!cost || cost>budget) return Unknown;
    budget-=cost;
    bool mask=atlas.rgba[4*(size_t(r.y0)*atlas.w+r.x0)+3]>=96;
    for (int y=r.y0;y<r.y1;++y) {
        auto p=atlas.rgba+4*(size_t(y)*atlas.w+r.x0)+3;
        for (int x=r.x0;x<r.x1;++x,p+=4) if ((*p>=96)!=mask) return Unknown;
    }
    return mask?Solid:Clear;
}

// Many differently rotated cards have the same texture triangle. The
// microtriangle ordering, conservative bounds and two-bit decisions are
// functions of that UV triangle alone. Keep at most 64 x 1 KiB per
// renderer. A patch invalidates entries even between section unloads.
class Cache {
    struct Entry {
        Uv a,b,c;
        Rect area,classified;
        unsigned known;
        std::vector<unsigned char> bits;
    };
    std::vector<Entry> entries;
    unsigned next{};
    static bool equal(Uv a,Uv b) { return a.u==b.u && a.v==b.v; }
public:
    void invalidate(int x,int y,int w,int h) {
        for(auto& e:entries) if(e.area.overlaps(x,y,w,h)) e.bits.clear();
    }
    // The visitor obtains the three barycentrics from the OptiX SDK.
    // Only a fully visited triangle enters the cache. A budget exhausted
    // half way through another model must not change later coverage.
    template<class Visit>
    unsigned bake(const Atlas& image,const Triangle& uv,unsigned micro,unsigned char* out,
                  Rect& coverage,size_t& budget,Visit visit) {
        const unsigned bytes=micro/4;
        for(const auto& e:entries)
            if(e.bits.size()==bytes && equal(e.a,uv.a) && equal(e.b,uv.b) && equal(e.c,uv.c)) {
                std::copy(e.bits.begin(),e.bits.end(),out);
                if(e.known) coverage.add(e.classified);
                return e.known;
            }
        std::fill_n(out,bytes,0u);
        unsigned known=0;
        Rect area,classified;
        bool complete=true;
        for(unsigned i=0;i<micro;++i) {
            const Rect r=visit(i);
            const auto cost=size_t(r.x1-r.x0)*(r.y1-r.y0);
            if(cost>budget) complete=false;
            const auto state=classify(image,r,budget);
            area.add(r);
            if(state!=Unknown) { ++known; classified.add(r); }
            out[i/4]|=unsigned(state)<<(2*(i%4));
        }
        if(known) coverage.add(classified);
        if(complete && bytes && bytes<=1024) {
            if(entries.size()<64) entries.emplace_back();
            auto& e=entries[next];
            e.a=uv.a; e.b=uv.b; e.c=uv.c;
            e.area=area;
            e.classified=classified;
            e.known=known;
            e.bits.assign(out,out+bytes);
            next=(next+1)%64;
        }
        return known;
    }
};

// Indices are per primitive, the canonical patterns are independent of
// the mesh, UV layout, atlas identity and primitive order. A table can
// be shared across assets only after a byte comparison at the same
// subdivision level. Bounding rectangles stay with the individual asset.
struct Indexed {
    std::vector<unsigned char> patterns;
    std::vector<uint16_t> indices;
    void pack(const std::vector<unsigned char>& bits,unsigned stride) {
        patterns.clear();
        indices.clear();
        if (!stride || bits.empty() || bits.size()%stride || bits.size()/stride>32768) return;
        const unsigned n=unsigned(bits.size()/stride);
        std::vector<uint16_t> order(n);
        for (unsigned i=0;i<n;++i) order[i]=uint16_t(i);
        auto row=[&](unsigned i) { return bits.data()+size_t(i)*stride; };
        std::sort(order.begin(),order.end(),[&](unsigned a,unsigned b) {
            return std::memcmp(row(a),row(b),stride)<0;
        });
        indices.resize(n);
        unsigned columns=0;
        const unsigned char* last=nullptr;
        for (unsigned i:order) {
            const auto* p=row(i);
            if (!last || std::memcmp(last,p,stride)) {
                patterns.insert(patterns.end(),p,p+stride);
                last=p;
                ++columns;
            }
            indices[i]=uint16_t(columns-1);
        }
    }
};
} // namespace panelOpacity
