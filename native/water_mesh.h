#pragma once
// Identify double surfaces and extract complete horizontal cells. The input
// remains immutable. Missing or ambiguous faces stay in the terrain GAS.
#include "water_faces.h"
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <tuple>
#include <unordered_set>
#include <vector>

namespace waterMesh {
struct Cell {
    int x,z;
    float y;
    unsigned material;
};
struct Sheet {
    std::vector<Cell> cells;
    std::vector<unsigned> original,twins;

    // Minecraft reuses the top tint on its reverse face. A terrain codec
    // undoing the usual 0.5 downward shade can therefore double it. Accept
    // exactly that conversion, including saturation and integer rounding.
    static bool reverseTint(unsigned top,unsigned back) {
        if (top==back) return true;
        for(int k=8;k<=24;k+=8) {
            const int a=(top>>k)&255u,b=(back>>k)&255u;
            if(std::abs(std::min(255,2*a)-b)>1) return false;
        }
        return true;
    }

    void collect(const Quad* quads,unsigned count) {
        cells.clear(); original.clear(); twins.clear();
        std::vector<Face> faces;
        for(unsigned id=0;id<count;++id) {
            Face f;
            if(describe(quads[id],id,f)) faces.push_back(f);
        }
        std::sort(faces.begin(),faces.end(),[](const Face& a,const Face& b) {return a.key()<b.key();});
        for(size_t i=0;i<faces.size();) {
            const auto& first=faces[i];
            unsigned top=first.id,back=first.id;
            size_t j=i;
            bool valid=!first.wall || first.plane!=std::round(first.plane);
            int up=0;
            while(j<faces.size() && first.key()==faces[j].key()) {
                const auto& f=faces[j++];
                up+=f.front;
                if(f.front) top=f.id; else back=f.id;
                if(f.shared) valid=false;
            }
            // Vanilla and Sodium can emit a reversed twin at the same
            // location. Collapse both, since traced triangles are two-sided.
            const unsigned m=quads[top].material;
            if(valid && up==1 && j-i<=2 && (j-i==1 || reverseTint(m,quads[back].material))) {
                if(j-i==2) twins.push_back(back);
                // Collapse twins on sloping water and inset walls as well,
                // but only replace horizontal faces with the wave mesh.
                if(!first.level()) { i=j; continue; }
                cells.push_back({first.x,first.z,first.y[0],m});
                for(size_t k=i;k<j;k++) original.push_back(faces[k].id);
            }
            i=j;
        }
    }
};

struct Window {
    int x,y,z,quality;
    static Window around(double x,double y,double z,int quality) {
        auto snap=[](double v) { return int(std::floor(v/4.+.5))*4; };
        return {snap(x),snap(y),snap(z),quality};
    }
    bool operator==(const Window& other) const {
        return x==other.x && y==other.y && z==other.z && quality==other.quality;
    }
    unsigned rate() const { return quality>1?16u:8u; }
    float radius() const { return quality>1?24.f:16.f; }
    float support() const { return radius()+5.f; }
    bool covers(int sx,int sy,int sz) const {
        const auto gap=[](int section,int center) {
            return float(std::max(0.,std::abs(section*16.+8.-center)-8.));
        };
        const float a=gap(sx,x),b=gap(sy,y),c=gap(sz,z);
        return a*a+b*b+c*c<=support()*support();
    }
};
struct Layout {
    Window window;
    std::vector<WaterPatch> cells;
    unsigned fine{};
    explicit Layout(Window w) : window(w) {}
    void append(const Sheet& sheet,int sx,int sy,int sz) {
        for(const auto& c:sheet.cells)
            cells.push_back({float(sx*16.+c.x-window.x),float(sy*16.)+c.y,float(sz*16.+c.z-window.z),c.material,0u});
    }
    unsigned quads() const { return unsigned(cells.size())+fine*(window.rate()*window.rate()-1); }
    unsigned samples() const { return fine*(window.rate()+1)*(window.rate()+1); }
    std::vector<WaterTop> lookup() const {
        std::vector<WaterTop> result(WATER_LOOKUP*WATER_LOOKUP);
        for(unsigned i=0;i<fine;++i) {
            const auto& p=cells[i];
            const int x=int(p.x)+WATER_LOOKUP/2, z=int(p.z)+WATER_LOOKUP/2;
            if(unsigned(x)>=WATER_LOOKUP || unsigned(z)>=WATER_LOOKUP) continue;
            auto& q=result[z*WATER_LOOKUP+x];
            if(!q.tile || p.y>q.level) q={p.y,i+1};
        }
        return result;
    }
    void finish() {
        auto dist=[&](const WaterPatch& c) {
            float x=c.x+.5f,y=c.y-window.y,z=c.z+.5f;
            return x*x+y*y+z*z;
        };
        // In stacked, player-built pools the number of layers is unbounded.
        // Keep all surfaces, refining the closest ones within a fixed budget.
        std::sort(cells.begin(),cells.end(),[&](const WaterPatch& a,const WaterPatch& b) {
            const float r=dist(a),s=dist(b);
            if(r!=s) return r<s;
            return std::tie(a.y,a.z,a.x)<std::tie(b.y,b.z,b.x);
        });
        const unsigned cap=window.quality>1?3072u:1536u;
        fine=0;
        while(fine<cells.size() && fine<cap && dist(cells[fine])<=window.support()*window.support()) ++fine;
        // Patch coordinates are local to a window (< 64 blocks on either
        // side). Distinct water heights do not share vertices.
        auto key=[](int x,float y,int z) {
            uint32_t level;
            std::memcpy(&level,&y,sizeof(level));
            return (uint64_t(level)<<32)|(uint64_t(uint16_t(z))<<16)|uint16_t(x);
        };
        std::unordered_set<uint64_t> wet;
        wet.reserve(fine*2);
        for(unsigned i=0;i<fine;i++) {
            const auto& c=cells[i];
            wet.insert(key(int(c.x),c.y,int(c.z)));
        }
        // Pin both endpoints of a coarse/fine or wet/dry edge. A corner
        // can move only when all four adjacent cells agree on the level.
        for(unsigned i=0;i<fine;i++) {
            auto& c=cells[i];
            c.open=0;
            for(int k=0;k<4;k++) {
                const int x=int(c.x)+(k&1),z=int(c.z)+(k>>1);
                if(wet.count(key(x,c.y,z)) && wet.count(key(x-1,c.y,z)) &&
                   wet.count(key(x,c.y,z-1)) && wet.count(key(x-1,c.y,z-1))) c.open|=1u<<k;
            }
        }
    }
};
} // namespace waterMesh
