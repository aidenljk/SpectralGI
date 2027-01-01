#pragma once
// A spatial ordering of the light table. One array of faces, one power
// CDF, and disjoint contiguous ranges in every cut of this binary tree.
// All geometry, MIS keys and per-texel data travel with their face.
#include "shared.h"
#include <algorithm>
#include <cmath>
#include <cstring>
#include <vector>

namespace sgi {
// Append a 64 KiB directory once per uploaded tree. Endpoints remain
// inclusive. The first face of the next bucket is a safe upper bound
// even when a bright face covers thousands of consecutive buckets.
inline void indexLightDistribution(std::vector<unsigned>& cdf) {
    const auto n=cdf.size();
    if(n<LIGHT_INDEX_MIN) return;
    cdf.resize(n+LIGHT_BUCKETS+1);
    unsigned i=0;
    for(unsigned j=0;j<LIGHT_BUCKETS;++j) {
        while(cdf[i]<(j<<LIGHT_INDEX_SHIFT)) ++i;
        cdf[n+j]=i;
    }
    cdf.back()=unsigned(n)-1;
}

// Sample the whole 32-bit generator. Each inclusive upper endpoint is
// chosen on that same grid. A non-empty float interval alone need not
// contain a value returned by random01, particularly for a dim emitter
// in the lower half of a long cumulative distribution.
inline std::vector<unsigned> emitterDistribution(const std::vector<Emitter>& lights,float* power=nullptr) {
    constexpr auto draws=1ull<<32;
    const auto n=lights.size();
    std::vector<unsigned> cdf(n);
    double total=0;
    for(const auto& e:lights) total+=std::max(0.f,e.info.w);
    if(power) *power=float(total);
    double sum=0;
    unsigned long long edge=0;
    for(size_t i=0;i<n;++i) {
        // 95% by radiant power and 5% uniform for custom spectra and
        // textures. Leave at least one possible draw for every face.
        sum+=total>0 ? .95*std::max(0.f,lights[i].info.w)/total+.05/n : 1./n;
        const auto upper=draws-(n-i-1);
        const auto nearest=static_cast<unsigned long long>(sum*draws+.5);
        edge=i+1==n?draws:std::clamp(nearest,edge+1,upper);
        cdf[i]=unsigned(edge-1);
    }
    return cdf;
}

class LightTree {
    std::vector<Emitter>& lights;
    struct Center { float p[3]; };
    static Center center(const Emitter& e) {
        return {{e.corner.x+.25f*(e.diag.x+e.edgeU.x+e.edgeV.x),
                 e.corner.y+.25f*(e.diag.y+e.edgeU.y+e.edgeV.y),
                 e.corner.z+.25f*(e.diag.z+e.edgeU.z+e.edgeV.z)}};
    }
    static unsigned bits(float x) {
        unsigned u;
        std::memcpy(&u,&x,sizeof(u));
        return u;
    }
    void partition(unsigned at,unsigned first,unsigned end) {
        auto lo=center(lights[first]), hi=lo;
        for(unsigned i=first+1;i<end;i++) {
            const auto c=center(lights[i]);
            for(int j=0;j<3;j++) {
                lo.p[j]=std::min(lo.p[j],c.p[j]);
                hi.p[j]=std::max(hi.p[j],c.p[j]);
            }
        }
        int wide=0;
        for(int j=1;j<3;j++)
            if(hi.p[j]-lo.p[j]>hi.p[wide]-lo.p[wide]) wide=j;
        auto& node=nodes[at];
        node.first=first;
        node.extent=0;
        if(end-first==1) {
            node.center={lo.p[0],lo.p[1],lo.p[2],0};
            return;
        }
        auto less=[wide](const Emitter& a,const Emitter& b) {
            const float x=center(a).p[wide],y=center(b).p[wide];
            if(x!=y) return x<y;
            if(bits(a.ident.x)!=bits(b.ident.x)) return bits(a.ident.x)<bits(b.ident.x);
            return bits(a.ident.y)<bits(b.ident.y);
        };
        // A dense lava bed should not share a range with a lone lantern
        // just because their face counts differ. Prefer a spatial split.
        // Fall back to the median if either side has less than 1/16 of
        // the faces, including the case of coincident centres.
        const float pivot=.5f*(lo.p[wide]+hi.p[wide]);
        auto begin=lights.begin();
        const auto split=std::partition(begin+first,begin+end,[&](const Emitter& e) {
            return center(e).p[wide]<pivot;
        });
        unsigned mid=unsigned(split-begin);
        const unsigned margin=1+(end-first-1)/16;
        if(mid-first<margin || end-mid<margin) {
            mid=first+(end-first)/2;
            std::nth_element(begin+first,begin+mid,begin+end,less);
        }
        const auto radius=[](float a,float b) { return .25f*(a-b)*(a-b); };
        node.center={.5f*(lo.p[0]+hi.p[0]),.5f*(lo.p[1]+hi.p[1]),.5f*(lo.p[2]+hi.p[2]),
                radius(lo.p[0],hi.p[0])+radius(lo.p[1],hi.p[1])+radius(lo.p[2],hi.p[2])};
        // Three 10-bit half-widths, relative to the radius that is
        // already stored for the cluster. Round up for the distance
        // estimate. Only the choice of a cut uses the quantized box.
        if(node.center.w>0.f) {
            const double scale=1023./std::sqrt(double(node.center.w));
            for(int axis=0;axis<3;++axis) {
                const double half=.5*(double(hi.p[axis])-lo.p[axis]);
                const auto code=unsigned(std::min(1023.,std::ceil(half*scale)));
                node.extent|=code<<(10*axis);
            }
        }
        node.child=next;
        next+=2;
        partition(node.child,first,mid);
        partition(node.child+1,mid,end);
    }
    void subtreeMass(const std::vector<unsigned>& cdf,float scale,unsigned i,unsigned end) {
        auto& node=nodes[i];
        const auto from=node.first?cdf[node.first-1]+1u:0u;
        const auto edge=cdf[end-1]+1ull;
        node.power=(float(edge-from)*(1.f/4294967296.f))*scale;
        if(node.child) {
            // The two children are consecutive, as are their ranges.
            subtreeMass(cdf,scale,node.child,nodes[node.child+1].first);
            subtreeMass(cdf,scale,node.child+1,end);
        }
    }
    unsigned next=1;
public:
    std::vector<LightNode> nodes;
    explicit LightTree(std::vector<Emitter>& list,bool grouped) : lights(list) {
        if(grouped && !list.empty()) {
            nodes.resize(2*list.size()-1);
            partition(0,0,unsigned(list.size()));
        }
    }

    // Absolute power is needed only for the live estimate of the light
    // reaching a cell. All conditional probabilities come from the CDF.
    void setMass(const std::vector<unsigned>& cdf,float scale=1.f) {
        if(!nodes.empty()) subtreeMass(cdf,scale,0,unsigned(cdf.size()));
    }
};
} // namespace sgi
