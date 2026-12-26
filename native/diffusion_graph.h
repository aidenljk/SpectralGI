#pragma once
#include "shared.h"
#include "slab_grid.h"
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <limits>
#include <stdexcept>
#include <vector>

// Build a reciprocal surface chart for opaque, axis-aligned, rectangular
// patches. Require the same material on both sides of a full shared edge.
// A T-junction, coincident face or non-manifold meeting is a reflecting seam.
namespace diffusion {
inline bool describe(const Quad& q,unsigned index,Face& face) {
    const unsigned profile=(q.material>>8)&255u;
    if ((q.material&255u)!=MATERIAL || !profile) return false;
    if (profile>Authored && !Encoded{q.material>>8}.active()) return false;
    float lo[]={1.e9f,1.e9f,1.e9f},hi[]={-1.e9f,-1.e9f,-1.e9f};
    float p[4][3];
    for (int i=0;i<4;++i) {
        const auto& v=q.v[i];
        p[i][0]=v.x; p[i][1]=v.y; p[i][2]=v.z;
        for (int k=0;k<3;++k) {
            float f=p[i][k];
            if (!(std::abs(f)<=65536.f) || std::abs(f*256.f-std::round(f*256.f))>.0005f) return false;
            lo[k]=std::min(lo[k],f); hi[k]=std::max(hi[k],f);
        }
    }
    int axis=0;
    while (axis<3 && hi[axis]!=lo[axis]) ++axis;
    if (axis==3) return false;
    const int u=(axis+1)%3,v=(axis+2)%3;
    const float w=hi[u]-lo[u],h=hi[v]-lo[v];
    if (w<.0625f || h<.0625f || w>16.f || h>16.f) return false;
    // Consecutive corners have to alternate U and V edges.
    unsigned corners=0;
    for (int i=0;i<4;++i) {
        const int j=(i+1)&3;
        if ((p[i][u]==p[j][u])==(p[i][v]==p[j][v])) return false;
        corners|=1u<<((p[i][u]==hi[u]?1:0)+(p[i][v]==hi[v]?2:0));
    }
    if (corners!=15) return false;
    float cross=(p[1][u]-p[0][u])*(p[3][v]-p[0][v])-(p[1][v]-p[0][v])*(p[3][u]-p[0][u]);
    face={};
    face.normal=2*axis+(cross>0);
    face.profile=q.material>>8; // high bits separate unrelated authored sprites
    face.quad=index;
    std::copy(lo,lo+3,face.low);
    face.size[0]=w; face.size[1]=h;
    return true;
}

struct Edge {
    int64_t position[3];
    unsigned span;
    bool operator==(const Edge& e) const {
        return span==e.span && position[0]==e.position[0] && position[1]==e.position[1] && position[2]==e.position[2];
    }
};
struct EdgeHash {
    size_t operator()(const Edge& e) const {
        uint64_t h=uint64_t(e.span)+0x9e3779b97f4a7c15ull;
        for (auto i:e.position) {
            h=(h^uint64_t(i))*0xbf58476d1ce4e5b9ull;
            h^=h>>29;
        }
        return size_t(h);
    }
};

// A face has only four possible edges. Store a reference to the face
// and side in the table and compare the full quantized coordinates on
// a tag match. The first owner stays available even on a blocked seam.
struct EdgeGrid {
    int64_t low[3];
    unsigned size[2];
    explicit EdgeGrid(const Face& f) {
        // Same half-away rounding as llround. Positions are finite
        // floats, so multiplying by 256 is exact in double precision.
        for(unsigned a=0;a<3;a++) low[a]=int64_t(double(f.low[a])*256.+std::copysign(.5,double(f.low[a])));
        for(unsigned a=0;a<2;a++) size[a]=unsigned(double(f.size[a])*256.+.5);
    }
    Edge edge(unsigned normal,unsigned side) const {
        const unsigned a=normal/2, pair=side>>1;
        const unsigned move=(a+1+pair)%3,along=(a+2-pair)%3;
        Edge e{{low[0],low[1],low[2]},size[1-pair]*4+along};
        if(side&1) e.position[move]+=size[pair];
        return e;
    }
};

struct EdgeIndex {
    static constexpr unsigned Blocked=1u<<31;
    struct Owner {
        unsigned token,tag;
        void block() { tag|=Blocked; }
    };
    const std::vector<Face>& faces;
    std::vector<Owner> cells;
    explicit EdgeIndex(const std::vector<Face>& data)
        : faces(data), cells(std::min<size_t>(6*data.size(),std::numeric_limits<unsigned>::max())) {}

    // At most four insertions per face. Target a 2/3 load even for
    // isolated faces. Map the low hash word into the table by multiply-high.
    Owner* insert(const Edge& edge,unsigned token) {
        const uint64_t h=EdgeHash{}(edge);
        const unsigned tag=unsigned(h>>32)&~Blocked;
        size_t k=(uint64_t(unsigned(h))*cells.size())>>32;
        for(;;) {
            Owner& entry=cells[k];
            if(!entry.token) {entry={token,tag}; return nullptr;}
            if((entry.tag&~Blocked)==tag) {
                const auto& f=faces[(entry.token>>2)-1];
                if(EdgeGrid(f).edge(f.normal,entry.token&3)==edge)
                    return (entry.tag&Blocked)?nullptr:&entry;
            }
            if(++k==cells.size()) k=0;
        }
    }
};

struct Graph {
    std::vector<Face> faces;
    std::vector<unsigned> slots;
    unsigned links=0;
    void add(Face f,unsigned instance,float x,float y,float z) {
        f.instance=instance;
        f.low[0]+=x; f.low[1]+=y; f.low[2]+=z;
        faces.push_back(f);
    }
    // A closed shell one block thick can have many coplanar quads
    // (including different terrain sections). Verify a reflection of
    // the full surface chart. Side walls span the thickness and pair the
    // perimeter. Matching flat neighbours then cover the interior.
    void pairAxis(const std::vector<unsigned>& shell,unsigned axis,std::vector<unsigned>& paired) {
        paired.clear();
        unsigned caps=0;
        float low=0,high=0;
        const unsigned u=(axis+1)%3,v=(axis+2)%3;
        auto pair=[&](unsigned i,unsigned j) {
            auto& a=faces[i-1];
            auto& b=faces[j-1];
            if(a.normal!=2*axis || b.normal!=2*axis+1) return false;
            if(a.opposite || b.opposite) return a.opposite==j && b.opposite==i;
            if(paired.empty()) {
                low=a.low[axis];
                high=b.low[axis];
                if(!(high-low>=.0625f && high-low<=1.f)) return false;
            }
            if(a.low[axis]!=low || b.low[axis]!=high || a.low[u]!=b.low[u] || a.low[v]!=b.low[v] ||
                a.size[0]!=b.size[0] || a.size[1]!=b.size[1]) return false;
            a.opposite=j; b.opposite=i;
            paired.push_back(i);
            return true;
        };
        auto complete=[&]() {
            for(unsigned id:shell) {
                const auto& wall=faces[id-1];
                if(wall.normal/2==axis) { ++caps; continue; }
                // Entry edge on each cap must border this outward wall.
                const unsigned edge=wall.normal/2==u?2:0;
                const unsigned a=wall.neighbour[edge],b=wall.neighbour[edge+1];
                const unsigned side=(2-edge)+(wall.normal&1);
                if((a&3)!=side || (b&3)!=side || !pair(a>>2,b>>2)) return false;
            }
            for(size_t k=0;k<paired.size();k++) {
                const auto& a=faces[paired[k]-1];
                const auto& b=faces[a.opposite-1];
                for(unsigned side=0;side<4;side++) {
                    const unsigned x=a.neighbour[side],y=b.neighbour[side];
                    if((x>>2)==(y>>2)) continue; // shared wall
                    if((x&3)!=(side^1) || (y&3)!=(side^1) || !pair(x>>2,y>>2)) return false;
                }
            }
            return caps==2*paired.size();
        };
        if(!complete()) {
            // No partial pairing. A missing tile on the back would break
            // reciprocity even at a distant point of the same shell.
            for(unsigned i:paired) {
                Face& a=faces[i-1];
                faces[a.opposite-1].opposite=0;
                a.opposite=0;
            }
        } else if(!paired.empty()) {
            // A tangent walk can fold onto a side wall. Its reverse must
            // see exactly the same marginal density, even on an unpaired
            // side. Use the thinnest verified dimension on the entire shell.
            const auto medium=faces[paired[0]-1].profile&255u;
            if(medium==Ice || medium==Packed) {
                const float row=ice_grid::row(medium==Packed,high-low);
                for(unsigned i:shell) {
                    auto& current=faces[i-1].radiusRow;
                    if(current==0 || current>row) current=row;
                }
            }
        }
    }
    void pairSlabs() {
        std::vector<unsigned char> seen(faces.size());
        std::vector<unsigned> shell,paired;
        for(unsigned i=0;i<faces.size();i++) {
            const unsigned medium=faces[i].profile&255u;
            if(seen[i] || medium<Snow || medium>Ice) continue;
            shell.clear();
            shell.push_back(i+1);
            seen[i]=1;
            bool closed=true;
            for(size_t k=0;k<shell.size();k++) {
                const auto& f=faces[shell[k]-1];
                for(unsigned edge:f.neighbour) {
                    if(!edge) { closed=false; continue; }
                    const unsigned to=edge>>2;
                    if(!seen[to-1]) {
                        shell.push_back(to);
                        seen[to-1]=1;
                    }
                }
            }
            if(closed) for(unsigned axis=0;axis<3;axis++) pairAxis(shell,axis,paired);
        }
    }
    // A camera rebase or an unrelated entity insertion can change
    // positions or instance IDs without changing the surface chart.
    // Reuse links only in the same face order and under one exact
    // translation on the edge grid. Rebuild the lookup slots separately.
    bool canReuse(const Graph& old) const {
        if(old.slots.empty() || old.faces.size()!=faces.size() || faces.empty()) return false;
        double shift[3];
        for(int k=0;k<3;k++) shift[k]=double(faces[0].low[k])-old.faces[0].low[k];
        for(size_t i=0;i<faces.size();i++) {
            const auto& a=old.faces[i];
            const auto& b=faces[i];
            if(a.normal!=b.normal || a.profile!=b.profile || a.size[0]!=b.size[0] || a.size[1]!=b.size[1])
                return false;
            for(int k=0;k<3;k++) {
                if(double(b.low[k])-a.low[k]!=shift[k]) return false;
                if(shift[k]!=0.) {
                    // Rounding half-grid coordinates on opposite sides
                    // of zero need not preserve an edge. Require exact ticks.
                    const double p=double(a.low[k])*256.,q=double(b.low[k])*256.;
                    if(p!=double(int64_t(p)) || q!=double(int64_t(q))) return false;
                }
            }
        }
        return true;
    }
    void build(const Graph* old=nullptr) {
        slots.clear(); links=0;
        if (faces.empty()) return;
        if(faces.size()>std::numeric_limits<unsigned>::max()/4)
            throw std::length_error("Diffusion face index exceeds the edge token range");
        size_t capacity=4;
        while (capacity<faces.size()*2) capacity*=2;
        slots.assign(capacity,0);
        for (unsigned i=0;i<faces.size();++i) {
            const Face& f=faces[i];
            size_t k=hash(f.instance,f.quad)&(capacity-1);
            while (slots[k]) k=(k+1)&(capacity-1);
            slots[k]=i+1;
        }
        if(old && old!=this && canReuse(*old)) {
            for(size_t i=0;i<faces.size();i++) {
                const Face& a=old->faces[i];
                std::copy(a.neighbour,a.neighbour+4,faces[i].neighbour);
                faces[i].opposite=a.opposite;
                faces[i].radiusRow=a.radiusRow;
            }
            links=old->links;
            return;
        }
        connectEdges();
        pairSlabs();
    }
    void connectEdges() {
        EdgeIndex edges(faces);
        for(unsigned i=0;i<faces.size();++i) {
            Face& f=faces[i];
            f.opposite=0;
            f.radiusRow=0;
            std::fill(f.neighbour,f.neighbour+4,0u);
            const EdgeGrid grid(f);
            for (unsigned side=0;side<4;++side) {
                const unsigned token=4*(i+1)+side;
                auto entry=edges.insert(grid.edge(f.normal,side),token);
                if(!entry) continue;
                // Count all participants before accepting a manifold pair.
                // The third face removes a previously accepted pair.
                const unsigned first=entry->token;
                Face& g=faces[(first>>2)-1];
                unsigned& link=g.neighbour[first&3];
                if (link) {
                    faces[(link>>2)-1].neighbour[link&3]=0;
                    --links; link=0; entry->block(); continue;
                }
                const bool flat=f.normal/2==g.normal/2;
                const bool aligned=flat ? (f.normal==g.normal && ((side^first)&1))
                                        : !((f.normal^g.normal^side^first)&1);
                if (f.profile!=g.profile || !aligned) { entry->block(); continue; }
                link=token;
                f.neighbour[side]=first;
                ++links;
            }
        }
    }
    Atlas view() const {
        if (faces.empty()) return {};
        return {faces.data(),slots.data(),unsigned(slots.size()-1)};
    }
};
} // namespace diffusion
