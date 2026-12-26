#pragma once
#include "water_faces.h"
#include <vector>

// A difference of column heights alone would create a waterfall through a
// dam. Require both reservoirs and a continuous run of actual, exposed
// fluid faces between them. This also works on frozen headless captures.
namespace weather {
struct SpillEdge {
    int x,z,wall;
    float low,high;
    auto key() const { return std::tie(wall,x,z); }
    static void collect(const Quad& q,std::vector<SpillEdge>& out) {
        if((q.material&255u)!=3 || (q.v[0].x!=q.v[2].x && q.v[0].z!=q.v[2].z)) return;
        waterMesh::Face f;
        if(!waterMesh::describe(q,0,f) || !f.wall || f.shared) return;
        out.push_back({f.x,f.z,f.wall,std::max(f.y[0],f.y[1]),std::min(f.y[2],f.y[3])});
    }
};

struct Cascades {
    std::vector<SpillEdge> edges;
    std::vector<Cascade> sheets,bins;
    std::vector<unsigned> offset;
    int tiles=0;
    void clear() {
        edges.clear(); sheets.clear(); bins.clear(); offset.clear(); tiles=0;
    }
    void merge(int x,int y,int z,int side,const std::vector<SpillEdge>& walls) {
        for(auto f:walls) {
            f.x+=x; f.z+=z;
            if(f.x<(f.wall==1) || f.z<(f.wall==2) || f.x>=side || f.z>=side) continue;
            f.low+=y; f.high+=y;
            edges.push_back(f);
        }
    }
    void build(int side,const std::vector<SurfaceColumn>& terrain) {
        if(edges.empty()) return;
        std::sort(edges.begin(),edges.end(),[](const SpillEdge& a,const SpillEdge& b) {
            return a.key()!=b.key()?a.key()<b.key():a.low<b.low;
        });
        for(size_t i=0;i<edges.size();) {
            const auto edge=edges[i];
            const int at=edge.z*side+edge.x;
            const float left=terrain[at-(edge.wall==1?1:side)].water,right=terrain[at].water;
            const float pool=std::min(left,right),top=std::max(left,right);
            float y=pool;
            // The game can leave a small gap at the foot of the fall.
            // Interior gaps, missing sections and closed walls break a run.
            const float first=pool+.25f;
            do {
                const auto& f=edges[i++];
                if(f.low<=std::max(first,y+.015f)) y=std::max(y,f.high);
            } while(i<edges.size() && edges[i].key()==edge.key());
            if(pool<-1.e5f || y-pool<1.35f || std::abs(y-top)>.65f) continue;
            const int axis=left<right?-edge.wall:edge.wall;
            const float plane=float(edge.wall==1?edge.x:edge.z);
            const float u=float(edge.wall==1?edge.z:edge.x);
            sheets.push_back({plane,u,u+1,y,pool,axis});
        }
        if(sheets.empty()) return;
        std::sort(sheets.begin(),sheets.end(),[](const Cascade& a,const Cascade& b) {
            return std::tie(a.axis,a.edge,a.start)<std::tie(b.axis,b.edge,b.start);
        });
        // A single sheet per lip prevents artificial vertical seams and
        // duplicate splash sources every block along a wide waterfall.
        size_t count=0;
        for(const auto& s:sheets) {
            if(count) {
                Cascade& prev=sheets[count-1];
                if(s.edge==prev.edge && s.axis==prev.axis && s.start==prev.end &&
                   std::abs(s.crest-prev.crest)<.15f && std::abs(s.pool-prev.pool)<.15f) {
                    prev.end=s.end;
                    continue;
                }
            }
            sheets[count++]=s;
        }
        sheets.resize(count);
        tiles=(side+FALL_TILE-1)/FALL_TILE;
        auto visit=[&](const Cascade& s,auto use) {
            const bool x=std::abs(s.axis)==1;
            auto bin=[&](float v) { return std::clamp(int(v/FALL_TILE),0,tiles-1); };
            const int x0=bin((x?s.edge:s.start)-FALL_RANGE),x1=bin((x?s.edge:s.end)+FALL_RANGE);
            const int z0=bin((x?s.start:s.edge)-FALL_RANGE),z1=bin((x?s.end:s.edge)+FALL_RANGE);
            for(int j=z0;j<=z1;++j) for(int i=x0;i<=x1;++i) use(j*tiles+i);
        };
        offset.assign(tiles*tiles+1,0u);
        for(const auto& s:sheets) visit(s,[&](int k){ ++offset[k+1]; });
        for(size_t j=1;j<offset.size();++j) offset[j]+=offset[j-1];
        bins.resize(offset.back());
        auto at=offset;
        for(const auto& s:sheets) visit(s,[&](int k){ bins[at[k]++]=s; });
    }
    CascadeGrid view() const { return bins.empty()?CascadeGrid{}:CascadeGrid{offset.data(),bins.data(),tiles}; }
};
} // namespace weather
