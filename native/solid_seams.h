#pragma once
// Vanilla can leave both caps of two stacked panes in the mesh. A
// crossing between identical volumes changes neither direction nor
// medium. Keep the input quads and primitive ids intact, removing only
// the zero-thickness partition from the acceleration structures.
#include "shared.h"
#include <algorithm>
#include <cmath>
#include <memory>
#include <tuple>
#include <utility>
#include <vector>

namespace solidSeams {
using Cell = unsigned long long;
struct Face {
    unsigned id,material;
    int axis,plane;
    float u0,u1,v0,v1;
    bool positive;
    auto key() const { return std::tie(axis,plane,material,u0,u1,v0,v1); }
    bool operator<(const Face& b) const { return key()<b.key(); }
    bool border() const { return plane==0 || plane==16; }
    unsigned bit() const { return 1u<<(axis*2+int(positive)); }
    Cell owner() const {
        const unsigned a=unsigned(plane-int(positive)),u=unsigned(u0),v=unsigned(v0);
        return (Cell(material)<<12)|(a<<(4*axis))|(u<<(4*((axis+1)%3)))|(v<<(4*((axis+2)%3)));
    }
};
struct Layout {
    struct Edge { Face face; bool joined; };
    std::vector<unsigned> interior;
    std::vector<Edge> edges;

    bool contains(Face opposite) const {
        opposite.plane=16-opposite.plane;
        auto at=std::lower_bound(edges.begin(),edges.end(),opposite,
                                 [](const Edge& a,const Face& b){ return a.face<b; });
        return at!=edges.end() && at->face.key()==opposite.key() && at->face.positive!=opposite.positive;
    }
    // Look up each adjacent section only once. An unloaded neighbour
    // immediately exposes the cap on the remaining volume.
    template<class Lookup> bool refresh(Lookup lookup) {
        int last=-1;
        const Layout* other=nullptr;
        bool changed=false;
        for(auto& e:edges) {
            const int side=e.face.axis*2+int(e.face.positive);
            if(side!=last) { other=lookup(side); last=side; }
            const bool hide=other && other->contains(e.face);
            changed|=e.joined!=hide;
            e.joined=hide;
        }
        return changed;
    }
    template<class Hide> void suppress(Hide hide) const {
        for(unsigned id:interior) hide(id);
        for(const auto& e:edges) if(e.joined) hide(e.face.id);
    }
};

class Builder {
    struct Support {
        Cell cell;
        unsigned mask;
        bool operator<(const Support& b) const { return cell<b.cell; }
    };
    std::vector<Face> faces;
    std::vector<Support> cells;

    // An isolated two-sided sheet is ambiguous. Require another face
    // direction of this medium in the owning voxel on *each* side.
    bool supported(const Face& f) const {
        const Support owner{f.owner(),0};
        auto at=std::lower_bound(cells.begin(),cells.end(),owner);
        return at!=cells.end() && at->cell==owner.cell && (at->mask&~f.bit());
    }

public:
    void add(const Quad& q,unsigned id) {
        const unsigned k=q.material&255u;
        if(k!=1 && k!=2 && k!=6) return;
        const unsigned contact=q.v[0].rgba>>24;
        if(contact==1 || contact==2 || contact==3 || contact==6) return;
        // Restrict this repair to exact rectangular block faces. Never
        // pair by bounding boxes alone, or snap nearby optical surfaces.
        float p[4][3],lo[3]={16,16,16},hi[3]={};
        for(int i=0;i<4;++i) {
            const Vertex& v=q.v[i];
            p[i][0]=v.x; p[i][1]=v.y; p[i][2]=v.z;
            for(int j=0;j<3;++j) {
                const float a=p[i][j];
                if(!(a>=0 && a<=16)) return;
                lo[j]=std::min(lo[j],a);
                hi[j]=std::max(hi[j],a);
            }
        }
        int axis=-1;
        for(int j=0;j<3;++j) {
            if(lo[j]==hi[j]) axis=j;
            else if(hi[j]>std::floor(lo[j])+1.f) return;
        }
        if(axis<0) return;
        const int u=(axis+1)%3,v=(axis+2)%3;
        if(!(hi[u]>lo[u] && hi[v]>lo[v])) return;
        for(int i=0;i<4;++i)
            if(std::abs(p[i][u]-p[i^2][u])!=hi[u]-lo[u] ||
               std::abs(p[i][v]-p[i^2][v])!=hi[v]-lo[v]) return;
        const float area=(p[1][u]-p[0][u])*(p[2][v]-p[0][v])-(p[1][v]-p[0][v])*(p[2][u]-p[0][u]);
        if(!area) return;
        const bool positive=area>0;
        const float plane=lo[axis];
        const int voxel=int(std::floor(plane))-(positive && plane==std::floor(plane));
        if(voxel<0 || voxel>=16) return;
        Face f{id,k==2?q.material:k,axis,voxel+int(positive),lo[u],hi[u],lo[v],hi[v],positive};
        cells.push_back({f.owner(),f.bit()});
        if(plane==std::floor(plane)) faces.push_back(f);
    }

    std::unique_ptr<Layout> finish() {
        if(faces.empty()) return {};
        std::sort(cells.begin(),cells.end());
        size_t n=0;
        for(auto c:cells) {
            if(n && cells[n-1].cell==c.cell) cells[n-1].mask|=c.mask;
            else cells[n++]=c;
        }
        cells.resize(n);
        std::sort(faces.begin(),faces.end());
        Layout layout;
        for(size_t i=0,j;i<faces.size();i=j) {
            const auto& f=faces[i];
            j=i+1;
            while(j<faces.size() && faces[j].key()==f.key()) ++j;
            if(f.border()) {
                if(j==i+1 && supported(f)) layout.edges.push_back({f,false});
            } else if(j==i+2 && f.positive!=faces[i+1].positive && supported(f) && supported(faces[i+1])) {
                layout.interior.push_back(f.id);
                layout.interior.push_back(faces[i+1].id);
            }
        }
        if(layout.interior.empty() && layout.edges.empty()) return {};
        return std::make_unique<Layout>(std::move(layout));
    }
};
} // namespace solidSeams
